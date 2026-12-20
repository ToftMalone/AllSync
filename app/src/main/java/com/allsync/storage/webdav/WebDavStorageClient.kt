package com.allsync.storage.webdav

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.storage.ConnectionInfo
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import com.allsync.storage.StorageSecret
import com.allsync.storage.tls.NetErrors
import com.allsync.storage.tls.PinningTrustManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Client WebDAV (dont Nextcloud / ownCloud), sur OkHttp (docs/spec/etape2.md §4.4).
 *
 * - URL = `http(s)://host:port` + [Storage.share] (chemin de base) + chemin, segments encodés.
 * - Listage : PROPFIND Depth 1 (le moteur descend dossier par dossier) ; stat : PROPFIND Depth 0.
 * - Lecture : GET (+ `Range` pour reprendre) ; envoi : PUT en flux ; MKCOL ; DELETE (refusé sur un dossier non vide,
 *   car DELETE WebDAV est récursif) ; MOVE avec `Overwrite: F`, ou `T` pour remplacer un fichier (jamais un dossier).
 * - Dates : `getlastmodified` (à la seconde). [setModified] : PROPPATCH `lastmodified` (Nextcloud / ownCloud) puis
 *   `getlastmodified` (wsgidav), vérifié par une relecture ; faux si le serveur ne l'a pas appliqué. La propriété qui
 *   marche (ou le fait qu'aucune ne marche) est retenue pour les fichiers suivants, sans nouvelle relecture : le moteur
 *   relit de toute façon le fichier ensuite.
 * - Espace : `quota-available-bytes` / `quota-used-bytes` (RFC 4331).
 * - Auth Basic ou Digest ([DavAuth]) ; TLS : confiance système, sinon empreinte épinglée ([PinningTrustManager]).
 *
 * @param storage stockage à joindre (hôte, port, utilisateur, chemin de base, HTTPS, empreinte épinglée).
 * @param secret mot de passe, null si [Storage.auth] vaut None.
 */
class WebDavStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : StorageClient {

    private val nextcloud = WebDavUrl.isNextcloud(storage.share)

    override val capabilities = StorageCapabilities(
        mtimeToleranceMs = if (nextcloud) 1_000 else 2_000,
        setModified = true, // tenté puis vérifié ; renvoie faux si le serveur ne le permet pas
        atomicReplace = true,
        resumeRead = true,
        resumeWrite = false,
        caseInsensitive = false,
        maxNameBytes = 255,
        forbiddenNameChars = "/",
    )

    private val password: CharArray? = (secret as? StorageSecret.Password)?.value
    private val auth = DavAuth(storage.username.orEmpty(), password)
    private val trust: PinningTrustManager? = if (storage.secure) PinningTrustManager(storage.pinnedFingerprint) else null

    private val http: OkHttpClient by lazy {
        shared.newBuilder()
            .addInterceptor(auth.interceptor)
            .authenticator(auth.authenticator)
            .apply {
                if (trust != null) {
                    sslSocketFactory(trust.socketFactory(), trust)
                    hostnameVerifier(trust.hostnameVerifier(shared.hostnameVerifier))
                }
            }
            .build()
    }

    private val base: HttpUrl by lazy {
        val host = storage.host?.trim().orEmpty()
        if (host.isEmpty()) throw StorageException(StorageError.Unreachable("Adresse vide"))
        val builder = HttpUrl.Builder().scheme(if (storage.secure) "https" else "http")
        try {
            builder.host(host)
        } catch (e: IllegalArgumentException) {
            throw StorageException(StorageError.Unreachable("Adresse invalide : $host"), e)
        }
        builder.port(storage.port ?: if (storage.secure) 443 else 80)
        segments(storage.share).forEach { builder.addPathSegment(it) }
        builder.build()
    }

    private val baseSegments: List<String> by lazy { segments(storage.share) }

    @Volatile
    private var closed = false

    /** Propriété de date que ce serveur a appliquée (vérifié une fois), ou null si pas encore connue. */
    @Volatile
    private var mtimeProp: String? = null

    /** Le serveur a refusé ou ignoré les deux propriétés de date : inutile de redemander pour chaque fichier. */
    @Volatile
    private var mtimeUnsupported = false

    /**
     * Fichiers envoyés par ce client et pas encore déplacés ni supprimés : [rename] sait que ce sont des fichiers (pour
     * l'URL sans `/` final) sans les relire. Un fichier remplacé entre-temps par un dossier fait échouer le MOVE.
     */
    private val uploadedFiles: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    // ---------------------------------------------------------------------------------------------------------------

    override suspend fun testConnection(): ConnectionInfo = op("testConnection", "/") {
        val res = propfind(url("/", dir = true), 0, DavXml.PROPFIND_QUOTA)
        res.use { r ->
            when {
                r.code == 207 -> {
                    val self = DavXml.parseMultiStatus(r.body.byteStream()).firstOrNull()
                    if (self != null && !self.isCollection && self.contentLength != null) {
                        throw StorageException(StorageError.ShareNotFound(storage.share))
                    }
                    ConnectionInfo(
                        space = self?.let(::spaceOf),
                        fingerprint = trust?.presented,
                        serverInfo = r.header("Server"),
                    )
                }
                r.code == 404 || r.code == 405 || r.code == 200 -> throw StorageException(StorageError.ShareNotFound(storage.share))
                else -> throw httpError(r.code, "/", "PROPFIND")
            }
        }
    }

    override suspend fun stat(path: String): RemoteEntry? = op("stat", path) { statBlocking(path) }

    override suspend fun list(path: String): List<RemoteEntry> = op("list", path) {
        val p = StoragePaths.normalize(path)
        val res = propfind(url(p, dir = true), 1, DavXml.PROPFIND_ENTRIES)
        res.use { r ->
            when (r.code) {
                207 -> {}
                400, 404, 409 -> {
                    val e = statBlocking(p)
                    throw StorageException(if (e != null && !e.isDirectory) StorageError.NotADirectory(p) else StorageError.NotFound(p))
                }
                else -> throw httpError(r.code, p, "PROPFIND")
            }
            val all = DavXml.parseMultiStatus(r.body.byteStream())
            val entries = all.mapNotNull { res -> toEntry(r.request.url, res)?.let { it to res } }
            val self = entries.firstOrNull { it.first.path == p }
            if (self != null && !self.first.isDirectory) throw StorageException(StorageError.NotADirectory(p))
            entries.map { it.first }.filter { it.path != p && StoragePaths.parent(it.path) == p }.distinctBy { it.path }
        }
    }

    override suspend fun openRead(path: String, offset: Long): InputStream = op("openRead", path) {
        val p = StoragePaths.normalize(path)
        val req = Request.Builder().url(url(p)).get().apply { if (offset > 0) header("Range", "bytes=$offset-") }.build()
        val r = execute(req)
        when (r.code) {
            206 -> MappedInputStream(r.body.byteStream(), p, r)
            200 -> {
                val s = MappedInputStream(r.body.byteStream(), p, r)
                if (offset > 0) skipFully(s, offset) // le serveur ignore Range : on saute nous-mêmes
                s
            }
            416 -> {
                r.close(); java.io.ByteArrayInputStream(ByteArray(0)) // décalage = taille : rien à lire
            }
            else -> {
                r.close()
                if (r.code == 405 || r.code == 501) throw StorageException(StorageError.IsADirectory(p))
                throw httpError(r.code, p, "GET")
            }
        }
    }

    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) =
        op("upload", path) {
            val p = StoragePaths.normalize(path)
            if (append) throw StorageException(StorageError.Unsupported("WebDAV : reprise d'un envoi"))
            // Le PUT en flux ne peut pas être rejoué : on fait d'abord connaître le schéma d'authentification.
            if (password != null && !auth.established) propfind(url(StoragePaths.parent(p), dir = true), 0, DavXml.PROPFIND_ENTRIES).close()
            val body = StreamBody(source, length, onProgress)
            val req = Request.Builder().url(url(p)).put(body).build()
            val r = try {
                execute(req)
            } catch (e: IOException) {
                throw body.sourceError ?: e
            }
            r.use {
                if (it.code !in 200..299) {
                    // Un serveur qui répond avant d'avoir lu tout le corps laisse des octets sur la connexion :
                    // on ne la réutilise pas.
                    it.close()
                    http.connectionPool.evictAll()
                }
                when (it.code) {
                    200, 201, 204 -> {
                        uploadedFiles += p
                        onProgress(body.written)
                    }
                    409 -> throw StorageException(StorageError.NotFound(StoragePaths.parent(p)))
                    405 -> throw StorageException(StorageError.IsADirectory(p))
                    else -> throw httpError(it.code, p, "PUT")
                }
            }
        }

    override suspend fun mkdirs(path: String) = op("mkdirs", path) {
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) return@op
        // Du plus profond vers la racine : un dossier qui existe coûte une requête, et un nouveau dossier ne relit que
        // les niveaux manquants plus le premier qui existe (au lieu de chaque niveau depuis la racine).
        val missing = ArrayDeque<String>()
        var current = p
        while (current != StoragePaths.ROOT) {
            val e = try {
                statBlocking(current)
            } catch (_: StorageException) {
                // Certains serveurs répondent 400 sous un fichier : on regarde dossier par dossier depuis la racine.
                return@op mkdirsFromRoot(p)
            }
            if (e != null) {
                if (!e.isDirectory) throw StorageException(StorageError.NotADirectory(current))
                break
            }
            missing.addFirst(current)
            current = StoragePaths.parent(current)
        }
        for (dir in missing) mkcol(dir)
    }

    private suspend fun mkdirsFromRoot(p: String) {
        var current = StoragePaths.ROOT
        var creating = false
        for (seg in segments(p)) {
            current = StoragePaths.join(current, seg)
            if (!creating) {
                val e = statBlocking(current)
                if (e != null) {
                    if (!e.isDirectory) throw StorageException(StorageError.NotADirectory(current))
                    continue
                }
                creating = true
            }
            mkcol(current)
        }
    }

    private suspend fun mkcol(dir: String) {
        val r = execute(Request.Builder().url(url(dir, dir = true)).method("MKCOL", null).build())
        r.close()
        when (r.code) {
            200, 201, 204 -> {}
            405, 403, 409, 301, 302 -> {
                val e = statBlocking(dir) // créé entre-temps par un autre ?
                when {
                    e == null -> throw httpError(r.code, dir, "MKCOL")
                    !e.isDirectory -> throw StorageException(StorageError.NotADirectory(dir))
                }
            }
            else -> throw httpError(r.code, dir, "MKCOL")
        }
    }

    override suspend fun delete(path: String) = op("delete", path) {
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        forgetUploaded(p)
        val e = statBlocking(p) ?: return@op
        if (e.isDirectory) {
            // DELETE sur une collection est récursif en WebDAV : on vérifie d'abord qu'elle est vide.
            val children = listBlocking(p)
            if (children.isNotEmpty()) throw StorageException(StorageError.DirectoryNotEmpty(p))
        }
        val r = execute(Request.Builder().url(url(p, dir = e.isDirectory)).delete().build())
        r.close()
        when (r.code) {
            200, 202, 204, 404 -> {}
            207 -> throw StorageException(StorageError.Protocol("DELETE partiel : $p"))
            else -> throw httpError(r.code, p, "DELETE")
        }
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) = op("rename", from) {
        val f = StoragePaths.normalize(from)
        val t = StoragePaths.normalize(to)
        if (f == t) return@op
        // Un fichier que ce client vient d'envoyer n'a pas à être relu : un MOVE sur un chemin absent répond 404.
        val srcIsDir = if (f in uploadedFiles) false else (statBlocking(f) ?: throw StorageException(StorageError.NotFound(f))).isDirectory
        if (replace) {
            val dst = statBlocking(t)
            // Overwrite: T sur un dossier le supprimerait avec tout son contenu : jamais.
            if (dst != null && (dst.isDirectory || srcIsDir)) throw StorageException(StorageError.AlreadyExists(t))
        }
        forgetUploaded(f)
        forgetUploaded(t)
        val req = Request.Builder().url(url(f, dir = srcIsDir)).method("MOVE", null)
            .header("Destination", url(t, dir = srcIsDir).toString())
            .header("Overwrite", if (replace) "T" else "F")
            .build()
        val r = execute(req)
        r.close()
        when (r.code) {
            201, 204 -> {}
            412 -> throw StorageException(StorageError.AlreadyExists(t))
            409 -> throw StorageException(StorageError.NotFound(StoragePaths.parent(t)))
            404 -> throw StorageException(StorageError.NotFound(f))
            else -> throw httpError(r.code, f, "MOVE")
        }
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = op("setModified", path) {
        val p = StoragePaths.normalize(path)
        if (mtimeUnsupported) return@op false
        mtimeProp?.let { known ->
            // Déjà vérifiée sur ce serveur : une seule requête. Un refus imprévu repasse par l'essai complet.
            if (propPatch(p, known, modifiedAt) == PatchResult.Accepted) return@op true
        }
        var refusedByAll = true
        for (prop in MTIME_PROPS) {
            when (propPatch(p, prop, modifiedAt)) {
                PatchResult.Accepted -> {
                    val now = statBlocking(p)?.modifiedAt ?: throw StorageException(StorageError.NotFound(p))
                    if (kotlin.math.abs(now - modifiedAt) < 2_000) {
                        mtimeProp = prop
                        return@op true
                    }
                }
                PatchResult.Refused -> {}
                PatchResult.Failed -> refusedByAll = false
            }
        }
        // Les deux propriétés refusées (ou acceptées sans effet) par le serveur lui-même, pas par un incident : c'est
        // sa règle, elle vaudra pour les fichiers suivants.
        if (refusedByAll) mtimeUnsupported = true
        false
    }

    private enum class PatchResult { Accepted, Refused, Failed }

    /** PROPPATCH de [prop] : accepté, refusé par le serveur (propriété protégée), ou échec ponctuel (verrou, erreur…). */
    private suspend fun propPatch(p: String, prop: String, modifiedAt: Long): PatchResult {
        val value = if (prop == "lastmodified") (modifiedAt / 1000).toString() else DavXml.formatHttpDate(modifiedAt)
        val body = DavXml.propPatch(prop, value).toRequestBody(XML)
        val r = execute(Request.Builder().url(url(p)).method("PROPPATCH", body).build())
        return r.use {
            when (it.code) {
                207 -> {
                    val status = DavXml.parseMultiStatus(it.body.byteStream()).firstOrNull()?.propStatus?.get(prop)
                    when (status) {
                        in 200..299 -> PatchResult.Accepted
                        403, 409 -> PatchResult.Refused
                        else -> PatchResult.Failed
                    }
                }
                200, 204 -> PatchResult.Accepted
                404 -> throw StorageException(StorageError.NotFound(p))
                401 -> throw StorageException(StorageError.AuthFailed)
                else -> PatchResult.Failed
            }
        }
    }

    override suspend fun space(path: String): SpaceInfo? = op("space", path) {
        val p = StoragePaths.normalize(path)
        propfind(url(p, dir = true), 0, DavXml.PROPFIND_QUOTA).use { r ->
            if (r.code != 207) return@op null
            DavXml.parseMultiStatus(r.body.byteStream()).firstOrNull()?.let(::spaceOf)
        }
    }

    override fun close() {
        closed = true
    }

    // ---------------------------------------------------------------------------------------------------------------

    private suspend fun statBlocking(path: String): RemoteEntry? {
        val p = StoragePaths.normalize(path)
        propfind(url(p, dir = p == StoragePaths.ROOT), 0, DavXml.PROPFIND_ENTRIES).use { r ->
            return when (r.code) {
                207 -> {
                    val res = DavXml.parseMultiStatus(r.body.byteStream()).firstOrNull() ?: return null
                    if (res.status != null && res.status !in 200..299) return null
                    toEntry(r.request.url, res)?.copy(path = p) ?: RemoteEntry(
                        p, res.isCollection, if (res.isCollection) 0 else res.contentLength ?: 0, res.lastModified, res.etag,
                    )
                }
                404, 410 -> null
                else -> throw httpError(r.code, p, "PROPFIND")
            }
        }
    }

    /** [p] et ce qu'il contenait ne sont plus des fichiers envoyés connus. */
    private fun forgetUploaded(p: String) {
        uploadedFiles.remove(p)
        if (p == StoragePaths.ROOT) uploadedFiles.clear() else uploadedFiles.removeIf { it.startsWith("$p/") }
    }

    private suspend fun listBlocking(path: String): List<RemoteEntry> {
        propfind(url(path, dir = true), 1, DavXml.PROPFIND_ENTRIES).use { r ->
            if (r.code != 207) throw httpError(r.code, path, "PROPFIND")
            return DavXml.parseMultiStatus(r.body.byteStream()).mapNotNull { toEntry(r.request.url, it) }
                .filter { it.path != path && StoragePaths.parent(it.path) == path }
        }
    }

    private suspend fun propfind(url: HttpUrl, depth: Int, body: String): Response = execute(
        Request.Builder().url(url).method("PROPFIND", body.toRequestBody(XML)).header("Depth", depth.toString()).build(),
    )

    /** Chemin du stockage d'un `<d:href>` (absolu ou relatif à [requestUrl]), null s'il est hors du chemin de base. */
    private fun toEntry(requestUrl: HttpUrl, res: DavResource): RemoteEntry? {
        if (res.status != null && res.status !in 200..299) return null
        val url = requestUrl.resolve(res.href) ?: return null
        val segs = url.pathSegments.filter { it.isNotEmpty() }
        if (segs.size < baseSegments.size || segs.subList(0, baseSegments.size) != baseSegments) return null
        val rel = segs.drop(baseSegments.size)
        if (rel.any { it == "." || it == ".." || '/' in it }) return null
        val path = if (rel.isEmpty()) StoragePaths.ROOT else rel.joinToString("/", prefix = "/")
        return RemoteEntry(
            path = path,
            isDirectory = res.isCollection,
            size = if (res.isCollection) 0 else res.contentLength ?: 0,
            modifiedAt = res.lastModified,
            etag = res.etag,
        )
    }

    private fun spaceOf(res: DavResource): SpaceInfo? {
        val free = res.quotaAvailable?.takeIf { it >= 0 } ?: return null // Nextcloud : -1/-2/-3 = inconnu / illimité
        val used = res.quotaUsed?.takeIf { it >= 0 }
        return SpaceInfo(free, used?.let { it + free })
    }

    internal fun url(path: String, dir: Boolean = false): HttpUrl {
        val b = base.newBuilder()
        segments(path).forEach { b.addPathSegment(it) }
        if (dir) b.addPathSegment("")
        return b.build()
    }

    /** Envoie [request] ; annuler la coroutine annule l'appel. Un 401 restant (auth refusée) → [StorageError.AuthFailed]. */
    private suspend fun execute(request: Request): Response {
        if (closed) throw StorageException(StorageError.Io("Client fermé"))
        val call = http.newCall(request)
        val r = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) {
                    cont.resume(response) { _, res, _ -> res.close() }
                }
            })
        }
        if (r.code == 401) {
            r.close()
            throw StorageException(StorageError.AuthFailed)
        }
        return r
    }

    /** Exécute [block] sur IO, erreurs traduites en [StorageException]. */
    private suspend fun <T> op(name: String, path: String, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (storage.auth != StorageAuth.None && password == null) throw StorageException(StorageError.SecretMissing)
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            throw e
        } catch (e: IOException) {
            throw StorageException(NetErrors.connectionError(e) ?: NetErrors.io(e), e)
        } catch (e: org.xml.sax.SAXException) {
            throw StorageException(StorageError.Protocol("XML illisible ($name) : ${e.message}"), e)
        }
    }

    private fun httpError(code: Int, path: String, method: String): StorageException = StorageException(
        when (code) {
            401 -> StorageError.AuthFailed
            403 -> StorageError.AccessDenied(path)
            404, 410 -> StorageError.NotFound(path)
            405, 501 -> StorageError.Unsupported("$method ($code)")
            400, 414 -> StorageError.NameNotAllowed(path)
            412 -> StorageError.AlreadyExists(path)
            423 -> StorageError.Busy(path)
            507 -> StorageError.NoSpace
            502, 503, 504 -> StorageError.Unreachable("HTTP $code")
            else -> StorageError.Protocol("$method $path : HTTP $code")
        },
    )

    /** Corps de PUT lu en flux depuis l'`InputStream` du moteur ; rejouable seulement s'il n'a encore rien lu. */
    private class StreamBody(
        private val source: InputStream,
        private val length: Long,
        private val onProgress: (Long) -> Unit,
    ) : RequestBody() {
        @Volatile var written = 0L
        @Volatile var sourceError: IOException? = null

        override fun contentType() = OCTET
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            if (written > 0) throw IOException("Envoi interrompu, impossible de le rejouer")
            val buf = ByteArray(64 * 1024)
            var lastReport = 0L
            while (true) {
                val n = try {
                    source.read(buf)
                } catch (e: IOException) {
                    sourceError = e; throw e
                }
                if (n < 0) break
                sink.write(buf, 0, n)
                written += n
                if (written - lastReport >= 256 * 1024) {
                    lastReport = written; onProgress(written)
                }
            }
        }
    }

    /** Flux de lecture dont les erreurs sortent en [StorageException] ; sa fermeture libère la réponse. */
    private class MappedInputStream(input: InputStream, private val path: String, private val response: Response) :
        FilterInputStream(input) {
        private fun <T> map(block: () -> T): T = try {
            block()
        } catch (e: StorageException) {
            throw e
        } catch (e: IOException) {
            throw StorageException(NetErrors.connectionError(e) ?: StorageError.Io("$path : ${e.message}"), e)
        }

        override fun read(): Int = map { super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = map { super.read(b, off, len) }
        override fun skip(n: Long): Long = map { super.skip(n) }
        override fun close() {
            try {
                super.close()
            } catch (_: IOException) {
            }
            response.close()
        }
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()

        /** `lastmodified` (Nextcloud / ownCloud : secondes epoch), puis `getlastmodified` (wsgidav, date HTTP). */
        private val MTIME_PROPS = listOf("lastmodified", "getlastmodified")

        /** Client de base partagé (connexions, fils) ; chaque stockage en dérive sa config TLS et son auth. */
        private val shared: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(30, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(60, TimeUnit.SECONDS)
                .followRedirects(true)
                .followSslRedirects(false)
                .build()
        }

        private fun segments(path: String?): List<String> =
            path?.replace('\\', '/')?.split('/')?.filter { it.isNotEmpty() && it != "." }?.also { s ->
                if (s.any { it == ".." }) throw StorageException(StorageError.NameNotAllowed(path))
            } ?: emptyList()

        private fun skipFully(s: InputStream, n: Long) {
            var left = n
            val buf = ByteArray(64 * 1024)
            while (left > 0) {
                val r = s.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (r < 0) throw StorageException(StorageError.Io("Fichier plus court que le décalage demandé"))
                left -= r
            }
        }
    }
}
