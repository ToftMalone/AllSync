package com.allsync.storage.ftp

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
import com.allsync.storage.tls.TlsDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.apache.commons.net.ftp.FTP
import org.apache.commons.net.ftp.FTPClient
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.FTPConnectionClosedException
import org.apache.commons.net.ftp.FTPFile
import org.apache.commons.net.ftp.FTPReply
import org.apache.commons.net.ftp.FTPSClient
import org.apache.commons.net.io.CopyStreamException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketException
import java.net.SocketTimeoutException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException

/**
 * Client FTP / FTPS, sur Apache commons-net (docs/spec/etape2.md §4.4).
 *
 * - [Storage.secure] faux → FTP en clair ; vrai → FTPS explicite (`AUTH TLS`) ou implicite ([Storage.implicitTls],
 *   port 990), `PBSZ 0` + `PROT P` (données chiffrées). TLS : confiance système, sinon empreinte épinglée.
 * - Mode passif par défaut ([Storage.passiveMode]), binaire, UTF-8 (`OPTS UTF8 ON` si annoncé).
 * - `MLSD` / `MLST` si le serveur les annonce (dates UTC à la seconde), sinon `LIST` (heure locale à la minute :
 *   tolérance 60 s). `MFMT` pour [setModified], `REST` pour reprendre une lecture, `APPE` pour reprendre un envoi.
 *   Sans `MLST`, le stat d'un fichier passe par `SIZE` + `MDTM` (canal de commande seul) quand le serveur les a, au
 *   lieu de lister tout le dossier parent pour chaque fichier.
 * - Tampons de 256 Kio pour les données (8 Kio par défaut dans commons-net : en FTPS, un enregistrement TLS de 8 Kio
 *   par écriture).
 * - **Un seul canal** : pendant qu'un flux de [openRead] est ouvert, toute autre opération lance
 *   [StorageError.Busy] ; sa fermeture termine le transfert (`completePendingCommand`).
 * - `/` = dossier de connexion (celui donné par `PWD` après l'identification).
 *
 * Les [capabilities] sont exactes après la première opération (connexion et `FEAT`) ; avant, ce sont les plus prudentes
 * (tolérance 60 s, pas de MFMT).
 */
class FtpStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : StorageClient {

    @Volatile
    private var caps = StorageCapabilities(
        mtimeToleranceMs = 60_000,
        setModified = false,
        atomicReplace = false,
        resumeRead = true,
        resumeWrite = true,
        caseInsensitive = false,
        maxNameBytes = 255,
        // Retour chariot, saut de ligne et NUL couperaient la commande en deux sur le canal de contrôle.
        forbiddenNameChars = "/\r\n\u0000",
    )
    override val capabilities: StorageCapabilities get() = caps

    private val password: CharArray? = (secret as? StorageSecret.Password)?.value
    private val trust: PinningTrustManager? = if (storage.secure) PinningTrustManager(storage.pinnedFingerprint) else null
    private val lock = Mutex()

    private var ftp: FTPClient? = null
    private var home = "/"
    private var mlst = false
    private var mfmt = false
    private var avbl = false
    private var mdtm = false
    private var size = false

    /** Dossier courant du serveur (chemin serveur) tel que nos CWD l'ont laissé, null si inconnu. */
    private var cwd: String? = null

    /** MLSD montre-t-il les fichiers cachés ? null tant qu'on ne sait pas. */
    private var mlsdShowsDotfiles: Boolean? = null
    private var serverInfo: String? = null

    @Volatile
    private var streamOpen = false

    @Volatile
    private var closed = false

    /** Tests : ignorer MLSD/MLST même s'ils sont annoncés (pour éprouver le repli sur LIST). */
    internal var forceList = false

    // ---------------------------------------------------------------------------------------------------------------

    override suspend fun testConnection(): ConnectionInfo = withFtp("testConnection", "/", retry = false, fresh = true) { c ->
        // FTPS : une connexion de données dès le test, pour signaler tout de suite un serveur qui exige la
        // réutilisation de session TLS (sinon seule la première synchro échouerait).
        if (trust != null) listRaw(c, StoragePaths.ROOT)
        ConnectionInfo(space = spaceWith(c, "/"), fingerprint = trust?.presented, serverInfo = serverInfo)
    }

    override suspend fun stat(path: String): RemoteEntry? = withFtp("stat", path) { c -> statWith(c, StoragePaths.normalize(path)) }

    override suspend fun list(path: String): List<RemoteEntry> = withFtp("list", path) { c -> listWith(c, StoragePaths.normalize(path)) }

    override suspend fun openRead(path: String, offset: Long): InputStream = withFtp("openRead", path) { c ->
        val p = StoragePaths.normalize(path)
        if (offset > 0) c.restartOffset = offset
        val s = c.retrieveFileStream(abs(p))
        if (s == null) {
            val code = c.replyCode
            c.restartOffset = 0
            val e = statWith(c, p)
            throw StorageException(
                when {
                    e == null -> StorageError.NotFound(p)
                    e.isDirectory -> StorageError.IsADirectory(p)
                    else -> replyError(code, p, "RETR", c.replyString)
                },
            )
        }
        streamOpen = true
        TransferStream(s, c, p)
    }

    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) =
        withFtp("upload", path, retry = false) { c ->
            val p = StoragePaths.normalize(path)
            val counting = CountingStream(source, onProgress)
            val ok = try {
                if (append) c.appendFile(abs(p), counting) else c.storeFile(abs(p), counting)
            } catch (e: IOException) {
                drop() // la réponse du serveur n'a pas été lue : le canal de commande n'est plus fiable
                throw NetErrors.causes(e).filterIsInstance<StorageException>().firstOrNull() ?: e
            }
            if (!ok) {
                val code = c.replyCode
                val reply = c.replyString
                val parent = StoragePaths.parent(p)
                val parentEntry = if (parent == StoragePaths.ROOT) RemoteEntry(parent, true) else statWith(c, parent)
                throw StorageException(
                    when {
                        parentEntry == null -> StorageError.NotFound(parent)
                        statWith(c, p)?.isDirectory == true -> StorageError.IsADirectory(p)
                        code == 550 -> StorageError.AccessDenied(p)
                        else -> replyError(code, p, "STOR", reply)
                    },
                )
            }
            onProgress(counting.count)
        }

    override suspend fun mkdirs(path: String) = withFtp("mkdirs", path) { c ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) return@withFtp
        // Du plus profond vers la racine : seuls les niveaux manquants et le premier qui existe sont revus.
        val missing = ArrayDeque<String>()
        var current = p
        while (current != StoragePaths.ROOT) {
            val e = statWith(c, current)
            if (e != null) {
                if (!e.isDirectory) throw StorageException(StorageError.NotADirectory(current))
                break
            }
            missing.addFirst(current)
            current = StoragePaths.parent(current)
        }
        for (dir in missing) {
            if (c.makeDirectory(abs(dir))) continue
            val code = c.replyCode
            val reply = c.replyString
            val e = statWith(c, dir) // créé entre-temps par un autre ?
            when {
                e == null -> throw StorageException(if (code == 550) StorageError.AccessDenied(dir) else replyError(code, dir, "MKD", reply))
                !e.isDirectory -> throw StorageException(StorageError.NotADirectory(dir))
            }
        }
    }

    override suspend fun delete(path: String) = withFtp("delete", path) { c ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        val e = statWith(c, p) ?: return@withFtp
        if (e.isDirectory) {
            goHome(c) // un serveur refuse de supprimer son dossier courant (laissé là par LIST)
            if (c.removeDirectory(abs(p))) return@withFtp
            val code = c.replyCode
            val reply = c.replyString
            if (statWith(c, p) == null) return@withFtp
            if (listRaw(c, p).isNotEmpty()) throw StorageException(StorageError.DirectoryNotEmpty(p))
            throw StorageException(if (code == 550) StorageError.AccessDenied(p) else replyError(code, p, "RMD", reply))
        } else {
            if (c.deleteFile(abs(p))) return@withFtp
            val code = c.replyCode
            val reply = c.replyString
            if (statWith(c, p) == null) return@withFtp
            throw StorageException(if (code == 550) StorageError.AccessDenied(p) else replyError(code, p, "DELE", reply))
        }
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) = withFtp("rename", from) { c ->
        val f = StoragePaths.normalize(from)
        val t = StoragePaths.normalize(to)
        checkName(t)
        if (f == t) return@withFtp
        // RNTO écrase la cible sur la plupart des serveurs : on vérifie avant, et on ne remplace jamais.
        if (statWith(c, t) != null) {
            // Source absente : l'erreur la plus juste, comme avant. Sinon la source n'est revue qu'en cas d'échec (RNFR
            // la refuse si elle n'existe pas).
            statWith(c, f) ?: throw StorageException(StorageError.NotFound(f))
            throw StorageException(if (replace) StorageError.Unsupported("FTP : remplacement atomique") else StorageError.AlreadyExists(t))
        }
        goHome(c) // ne pas renommer le dossier courant du serveur
        if (c.rename(abs(f), abs(t))) return@withFtp
        val code = c.replyCode
        val reply = c.replyString
        val parent = StoragePaths.parent(t)
        throw StorageException(
            when {
                statWith(c, f) == null -> StorageError.NotFound(f)
                parent != StoragePaths.ROOT && statWith(c, parent)?.isDirectory != true -> StorageError.NotFound(parent)
                code == 553 -> StorageError.NameNotAllowed(t)
                code == 550 -> StorageError.AccessDenied(t)
                else -> replyError(code, t, "RNTO", reply)
            },
        )
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = withFtp("setModified", path) { c ->
        val p = StoragePaths.normalize(path)
        if (!mfmt) return@withFtp false
        val time = MFMT_FORMAT.format(Instant.ofEpochMilli(modifiedAt))
        if (c.setModificationTime(abs(p), time)) return@withFtp true
        if (statWith(c, p) == null) throw StorageException(StorageError.NotFound(p))
        false
    }

    override suspend fun space(path: String): SpaceInfo? = withFtp("space", path) { c -> spaceWith(c, StoragePaths.normalize(path)) }

    override fun close() {
        closed = true
        drop()
    }

    // ---------------------------------------------------------------------------------------------------------------

    private fun abs(path: String): String {
        val p = StoragePaths.normalize(path)
        checkName(p)
        return if (home == "/") p else if (p == "/") home else home + p
    }

    private fun statWith(c: FTPClient, p: String): RemoteEntry? {
        if (p == StoragePaths.ROOT) return RemoteEntry(p, true)
        if (mlst) {
            val f = c.mlistFile(abs(p))
            if (f == null) {
                val code = c.replyCode
                if (code == 550 || code == 501 || code == 553) return null
                throw StorageException(replyError(code, p, "MLST", c.replyString))
            }
            if (f.isSymbolicLink) return resolveLink(c, p)
            return RemoteEntry(p, f.isDirectory, if (f.isDirectory) 0 else f.size.coerceAtLeast(0), f.timestamp?.timeInMillis)
        }
        fileBySizeAndTime(c, p)?.let { return it }
        val parent = StoragePaths.parent(p)
        val name = StoragePaths.name(p)
        val siblings = listByList(c, parent) ?: return null
        val f = siblings.firstOrNull { it.name == name } ?: return null
        if (f.isSymbolicLink) return resolveLink(c, p)
        if (f.isDirectory) return RemoteEntry(p, true, 0, f.timestamp?.timeInMillis)
        return RemoteEntry(p, false, f.size.coerceAtLeast(0), fileTime(c, p, f))
    }

    /**
     * Sans MLST : un fichier par `SIZE` + `MDTM`, sur le canal de commande, au lieu d'un LIST de tout le dossier parent
     * (une connexion de données, et en FTPS une poignée de main TLS) à chaque stat. `CWD` d'abord : s'il réussit, c'est
     * un dossier (certains serveurs donnent une taille aux dossiers). Null dès que la réponse n'est pas nette (dossier,
     * absent, lien cassé, commande refusée) : l'appelant reprend alors par LIST, comme avant.
     */
    private fun fileBySizeAndTime(c: FTPClient, p: String): RemoteEntry? {
        if (!size || !mdtm) return null
        val a = abs(p)
        if (c.changeWorkingDirectory(a)) {
            cwd = a
            return null
        }
        val length = c.getSize(a)?.trim()?.toLongOrNull()?.takeIf { it >= 0 } ?: return null
        val mtime = c.getModificationTime(a)?.let(::parseMdtm) ?: return null
        return RemoteEntry(p, false, length, mtime)
    }

    /** Remet le serveur dans le dossier de connexion, si un CWD l'en a sorti. */
    private fun goHome(c: FTPClient) {
        if (cwd == home) return
        cwd = if (c.changeWorkingDirectory(home)) home else null
    }

    /** Un lien symbolique : son fichier cible (taille, date par SIZE/MDTM), ou null si c'est un dossier ou illisible. */
    private fun resolveLink(c: FTPClient, p: String): RemoteEntry? {
        val a = abs(p)
        val before = cwd ?: c.printWorkingDirectory()
        if (c.changeWorkingDirectory(a)) {
            cwd = a
            if (before != null && c.changeWorkingDirectory(before)) cwd = before
            return null
        }
        val size = c.getSize(a)?.trim()?.toLongOrNull()
        if (size == null) {
            // 550 : lien cassé (cible absente), laissé de côté ; toute autre réponse fait échouer le listage.
            if (c.replyCode == 550) return null
            throw StorageException(replyError(c.replyCode, p, "SIZE", c.replyString))
        }
        val mtime = c.getModificationTime(a)?.let(::parseMdtm)
        return RemoteEntry(p, false, size, mtime)
    }

    private fun listRaw(c: FTPClient, p: String): List<FTPFile> {
        if (!mlst) return listByList(c, p) ?: throw dirError(c, p, c.replyCode)
        val listed = c.mlistDir(abs(p))
        if (!FTPReply.isPositiveCompletion(c.replyCode)) throw dirError(c, p, c.replyCode)
        val files = checkedEntries(listed, "MLSD", p).filter(::isChild)
        if (files.size <= 1 && p != StoragePaths.ROOT) {
            // Certains serveurs répondent 226 sans rien à un MLSD sur un dossier absent, ou listent le fichier lui-même.
            val self = statWith(c, p) ?: throw StorageException(StorageError.NotFound(p))
            if (!self.isDirectory) throw StorageException(StorageError.NotADirectory(p))
        }
        if (mlsdShowsDotfiles == true) return files
        // MLSD de certains serveurs (pure-ftpd, Apache FtpServer) masque les fichiers cachés : on les retrouve par LIST -a.
        val known = files.mapTo(HashSet()) { it.name }
        val hidden = (listByList(c, p) ?: emptyList()).filter { it.name.startsWith(".") && it.name !in known }
        if (hidden.isNotEmpty()) {
            mlsdShowsDotfiles = false
            return files + hidden.map { h ->
                val child = StoragePaths.join(p, h.name)
                c.mlistFile(abs(child))?.also { it.name = h.name }
                    ?: throw StorageException(replyError(c.replyCode, child, "MLST", c.replyString))
            }
        }
        if (files.any { it.name.startsWith(".") }) mlsdShowsDotfiles = true
        return files
    }

    /** LIST -a dans le dossier (CWD d'abord : certains serveurs comprennent mal un chemin avec espaces), null si refusé. */
    private fun listByList(c: FTPClient, p: String): List<FTPFile>? {
        if (!c.changeWorkingDirectory(abs(p))) return null
        cwd = abs(p)
        val files = c.listFiles()
        if (isTlsReuseRequired(c.replyCode, c.replyString) && trust != null) throw StorageException(replyError(c.replyCode, p, "LIST", c.replyString))
        if (!FTPReply.isPositiveCompletion(c.replyCode)) return null
        return checkedEntries(files, "LIST", p).filter(::isChild)
    }

    private fun isChild(f: FTPFile): Boolean {
        val n = f.name ?: return false
        return n.isNotEmpty() && n != "." && n != ".." && '/' !in n
    }

    private fun listWith(c: FTPClient, p: String): List<RemoteEntry> = listRaw(c, p).mapNotNull { f ->
        val child = StoragePaths.join(p, f.name)
        when {
            f.isSymbolicLink -> resolveLink(c, child) // suivi pour un fichier, ignoré pour un dossier
            f.isDirectory -> RemoteEntry(child, true, 0, f.timestamp?.timeInMillis)
            else -> RemoteEntry(child, false, f.size.coerceAtLeast(0), fileTime(c, child, f))
        }
    }.distinctBy { it.path }

    /** Date d'un fichier : MLSD/MLST (UTC, seconde) ; sinon MDTM si le serveur l'a (LIST n'est qu'à la minute ou au jour). */
    private fun fileTime(c: FTPClient, p: String, f: FTPFile): Long? {
        if (mlst || !mdtm) return f.timestamp?.timeInMillis
        return c.getModificationTime(abs(p))?.let(::parseMdtm) ?: f.timestamp?.timeInMillis
    }

    /** Erreur d'un listage refusé : absent, fichier, ou autre. */
    private fun dirError(c: FTPClient, p: String, code: Int): StorageException {
        val reply = c.replyString
        if (code == 550 || code == 501 || code == 450 || code == 553 || !mlst) {
            if (p == StoragePaths.ROOT) return StorageException(StorageError.AccessDenied(p))
            val e = statWith(c, p)
            return StorageException(
                when {
                    e == null -> StorageError.NotFound(p)
                    !e.isDirectory -> StorageError.NotADirectory(p)
                    else -> StorageError.AccessDenied(p)
                },
            )
        }
        return StorageException(replyError(code, p, "LIST", reply))
    }

    private fun spaceWith(c: FTPClient, p: String): SpaceInfo? {
        if (!avbl) return null
        val code = c.sendCommand("AVBL", abs(p))
        if (code != 213) return null
        val free = c.replyString.trim().removePrefix("213").trim().split(' ').firstOrNull()?.toLongOrNull() ?: return null
        return SpaceInfo(free, null)
    }

    // --- Connexion -------------------------------------------------------------------------------------------------

    private suspend fun <T> withFtp(
        name: String,
        path: String,
        retry: Boolean = true,
        fresh: Boolean = false,
        block: (FTPClient) -> T,
    ): T = withContext(Dispatchers.IO) {
        lock.withLock {
            if (closed) throw StorageException(StorageError.Io("Client fermé"))
            checkName(path)
            if (streamOpen) throw StorageException(StorageError.Busy(path))
            if (storage.auth != StorageAuth.None && password == null) throw StorageException(StorageError.SecretMissing)
            try {
                if (fresh) drop()
                val reused = ftp != null
                val c = ftp ?: connect()
                try {
                    block(c)
                } catch (e: IOException) {
                    if (e is StorageException && !(e.error is StorageError.Unreachable)) throw e
                    if (!isConnectionLoss(e)) throw e
                    drop()
                    if (!reused || !retry) throw e
                    block(connect()) // connexion perdue (délai d'inactivité du serveur) : rétablie une fois
                }
            } catch (e: CancellationException) {
                drop()
                throw e
            } catch (e: StorageException) {
                throw e
            } catch (e: IOException) {
                if (isConnectionLoss(e)) drop()
                throw StorageException(NetErrors.connectionError(e) ?: StorageError.Io("$name : ${e.message}"), e)
            } catch (e: IllegalArgumentException) {
                throw StorageException(StorageError.NameNotAllowed(path), e) // chemin refusé (« .. »)
            } catch (e: RuntimeException) {
                // commons-net (ParserInitializationException, réponse inattendue…) : le canal n'est plus sûr.
                drop()
                throw StorageException(StorageError.Protocol("$name : ${e.message ?: e::class.simpleName}"), e)
            }
        }
    }

    private fun isConnectionLoss(e: Throwable): Boolean =
        e is FTPConnectionClosedException || e is SocketException || e is SocketTimeoutException ||
            (e is StorageException && e.error is StorageError.Unreachable) || e is CopyStreamException

    private fun connect(): FTPClient {
        val host = storage.host?.trim().orEmpty()
        if (host.isEmpty()) throw StorageException(StorageError.Unreachable("Adresse vide"))
        val c: FTPClient = if (trust != null) {
            FTPSClient("TLS", storage.implicitTls).apply {
                setTrustManager(trust)
                setHostnameVerifier(trust.hostnameVerifier(TlsDefaults.hostnameVerifier))
                isEndpointCheckingEnabled = false // le nom d'hôte est vérifié par le vérificateur ci-dessus
            }
        } else {
            FTPClient()
        }
        // Garder les lignes de LIST/MLSD illisibles (au lieu de les faire disparaître) pour pouvoir les refuser.
        c.configure(FTPClientConfig("").apply { unparseableEntries = true })
        c.controlEncoding = "UTF-8"
        c.connectTimeout = 30_000
        c.defaultTimeout = 60_000
        c.setDataTimeout(Duration.ofSeconds(60))
        c.isRemoteVerificationEnabled = true
        try {
            c.connect(host, storage.port ?: if (storage.secure && storage.implicitTls) 990 else 21)
            if (!FTPReply.isPositiveCompletion(c.replyCode)) {
                throw StorageException(StorageError.Unreachable("Refusé par le serveur : ${c.replyString?.trim()}"))
            }
            serverInfo = c.replyString?.lineSequence()?.firstOrNull()?.trim()?.removePrefix("220")?.trim()?.trimStart('-')?.trim()
            c.soTimeout = 60_000
            val user = if (storage.auth == StorageAuth.None) "anonymous" else storage.username.orEmpty()
            val pass = if (storage.auth == StorageAuth.None) "anonymous@" else String(password ?: CharArray(0))
            if (!c.login(user, pass)) {
                val code = c.replyCode
                throw StorageException(if (code == 530 || code == 532 || code == 331 || code == 332) StorageError.AuthFailed else replyError(code, "/", "LOGIN", c.replyString))
            }
            if (c is FTPSClient) {
                c.execPBSZ(0)
                c.execPROT("P")
            }
            if (!c.setFileType(FTP.BINARY_FILE_TYPE)) throw StorageException(replyError(c.replyCode, "/", "TYPE I", c.replyString))
            // Copie et envoi par blocs de 256 Kio (8 Kio par défaut), tampons des sockets de données à l'avenant.
            c.bufferSize = DATA_BUFFER
            c.sendDataSocketBufferSize = DATA_BUFFER
            c.setReceieveDataSocketBufferSize(DATA_BUFFER) // (sic : faute dans commons-net)
            if (storage.passiveMode) c.enterLocalPassiveMode() else c.enterLocalActiveMode()
            c.setListHiddenFiles(true) // les fichiers temporaires du moteur commencent par un point
            if (c.features()) {
                mlst = c.hasFeature("MLST") && !forceList
                mfmt = c.hasFeature("MFMT")
                avbl = c.hasFeature("AVBL")
                mdtm = c.hasFeature("MDTM")
                size = c.hasFeature("SIZE")
                if (c.hasFeature("UTF8")) c.sendCommand("OPTS UTF8 ON")
            } else {
                mlst = false; mfmt = false; avbl = false; mdtm = false; size = false
            }
            home = c.printWorkingDirectory()?.let { StoragePaths.normalize(it) } ?: "/"
            cwd = home
            caps = caps.copy(mtimeToleranceMs = if (mlst || mdtm) 2_000 else 60_000, setModified = mfmt)
            ftp = c
            return c
        } catch (e: Exception) {
            try {
                if (c.isConnected) c.disconnect()
            } catch (_: IOException) {
            }
            throw e
        }
    }

    /** Coupe la connexion (sans attendre la réponse du serveur). */
    private fun drop() {
        val c = ftp ?: return
        ftp = null
        streamOpen = false
        try {
            c.disconnect()
        } catch (_: IOException) {
        }
    }

    private fun replyError(code: Int, path: String, op: String, reply: String?): StorageError = when {
        trust != null && isTlsReuseRequired(code, reply) -> StorageError.TlsError(StorageError.TlsError.SESSION_REUSE)
        else -> replyCodeError(code, path, op, reply)
    }

    private fun replyCodeError(code: Int, path: String, op: String, reply: String?): StorageError = when (code) {
        421 -> StorageError.Unreachable("Service indisponible (421)")
        425, 426 -> StorageError.Unreachable("Connexion de données impossible ($code)")
        450 -> StorageError.Busy(path)
        452, 552 -> StorageError.NoSpace
        530, 532 -> StorageError.AuthFailed
        553 -> StorageError.NameNotAllowed(path)
        550 -> StorageError.AccessDenied(path)
        500, 501, 502, 504 -> StorageError.Unsupported("$op ($code)")
        else -> StorageError.Protocol("$op $path : ${reply?.trim() ?: code}")
    }

    /** Flux de RETR : à la fermeture, lit la réponse finale (ou coupe la connexion si le transfert est abandonné). */
    private inner class TransferStream(input: InputStream, private val c: FTPClient, private val path: String) :
        FilterInputStream(input) {
        private var eof = false
        private var done = false

        private fun <T> map(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw StorageException(NetErrors.connectionError(e) ?: StorageError.Io("$path : ${e.message}"), e)
        }

        override fun read(): Int = if (eof) -1 else map { super.read() }.also { if (it < 0) atEnd() }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            if (eof) -1 else map { super.read(b, off, len) }.also { if (it < 0) atEnd() }

        /**
         * Fin des données : la réponse finale du serveur dit si le transfert est complet. Un 426/451 (connexion de
         * données coupée, erreur de lecture) est une erreur de lecture, pas un fichier plus court.
         */
        private fun atEnd() {
            if (eof) return
            eof = true
            done = true
            val ok = try {
                super.close()
                c.completePendingCommand()
            } catch (e: IOException) {
                drop()
                throw StorageException(NetErrors.connectionError(e) ?: StorageError.Io("$path : ${e.message}"), e)
            } finally {
                streamOpen = false
            }
            if (!ok) throw StorageException(replyError(c.replyCode, path, "RETR", c.replyString))
        }

        override fun close() {
            if (done) return
            done = true
            try {
                super.close()
                if (eof) {
                    streamOpen = false
                } else {
                    synchronized(this@FtpStorageClient) { drop() } // abandon : la réponse du serveur n'est pas fiable
                }
            } catch (_: IOException) {
                drop()
            } finally {
                streamOpen = false
            }
        }
    }

    private class CountingStream(input: InputStream, private val onProgress: (Long) -> Unit) : FilterInputStream(input) {
        var count = 0L
        private var last = 0L
        override fun read(): Int = super.read().also { if (it >= 0) add(1) }
        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) add(it.toLong()) }
        private fun add(n: Long) {
            count += n
            if (count - last >= 256 * 1024) {
                last = count; onProgress(count)
            }
        }
    }

    companion object {
        private const val DATA_BUFFER = 256 * 1024

        /** Refuse avant tout envoi un chemin qui injecterait une commande (`\r`, `\n`, NUL) sur le canal de contrôle. */
        internal fun checkName(path: String) {
            if (path.any { it == '\r' || it == '\n' || it == '\u0000' }) throw StorageException(StorageError.NameNotAllowed(path))
        }

        /**
         * Les entrées d'un listage, sans en perdre une seule en silence : une ligne que commons-net n'a pas su lire
         * (date dans une autre langue, format inconnu) fait échouer le listage, plutôt que d'en faire disparaître un
         * fichier ou un dossier entier (que le Miroir supprimerait ensuite en face).
         */
        internal fun checkedEntries(files: Array<FTPFile?>?, op: String, path: String): List<FTPFile> {
            val all = files?.filterNotNull().orEmpty()
            val bad = all.firstOrNull { !it.isValid && !it.rawListing.isNullOrBlank() && !TOTAL_LINE.matches(it.rawListing.trim()) }
            if (bad != null) throw StorageException(StorageError.Protocol("$op $path : ligne illisible « ${bad.rawListing.trim()} »"))
            return all.filter { it.isValid }
        }

        private val TOTAL_LINE = Regex("""total\s+\d+""", RegexOption.IGNORE_CASE)

        /** Code 522 / « session reuse » : le serveur FTPS exige la réutilisation de session TLS (vsftpd `require_ssl_reuse`). */
        internal fun isTlsReuseRequired(code: Int, reply: String?): Boolean =
            code == 522 || reply != null && TLS_REUSE.containsMatchIn(reply)

        private val TLS_REUSE = Regex("session.*(reuse|resum)", RegexOption.IGNORE_CASE)

        private val MFMT_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(ZoneOffset.UTC)

        /** « 20261220143005 » ou « 20261220143005.123 » (UTC) → ms epoch. */
        internal fun parseMdtm(s: String): Long? {
            val t = s.trim().substringAfterLast(' ')
            if (t.length < 14) return null
            return try {
                val base = java.time.LocalDateTime.parse(t.substring(0, 14), DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                    .toInstant(ZoneOffset.UTC).toEpochMilli()
                val frac = t.substringAfter('.', "").take(3).padEnd(3, '0').toIntOrNull() ?: 0
                base + if ('.' in t) frac else 0
            } catch (_: Exception) {
                null
            }
        }
    }
}
