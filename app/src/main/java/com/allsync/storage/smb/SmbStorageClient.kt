package com.allsync.storage.smb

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
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.msdtyp.FileTime
import com.hierynomus.mserref.NtStatus
import com.hierynomus.msfscc.FileAttributes
import com.hierynomus.msfscc.fileinformation.FileBasicInformation
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2CreateOptions
import com.hierynomus.mssmb2.SMB2Dialect
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.cancellation.CancellationException

/**
 * Client SMB 2/3 sur smbj (docs/spec/etape2.md §4.2 à §4.4).
 *
 * - [Storage.share] = `partage` ou `partage/sous/dossier` : `/` du stockage est la racine du partage, ou ce sous-dossier.
 * - [Storage.domain] facultatif ; `auth = None` → invité.
 * - Dialectes 3.1.1 à 2.1, chiffrement demandé (le serveur peut refuser), signature faite quand le serveur l'exige.
 * - Délais : 30 s pour ouvrir la connexion, 60 s par requête.
 *
 * Signature du constructeur figée : c'est celle qu'appelle [com.allsync.storage.DefaultStorageClientFactory].
 */
class SmbStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : StorageClient {

    override val capabilities = StorageCapabilities(
        mtimeToleranceMs = 2_000,
        setModified = true,
        atomicReplace = true,
        resumeRead = true,
        resumeWrite = true,
        caseInsensitive = true,
        maxNameBytes = 255,
        forbiddenNameChars = "\\/:*?\"<>|",
    )

    private val shareName: String
    private val basePath: String

    init {
        val parts = storage.share.orEmpty().replace('\\', '/').split('/').filter { it.isNotBlank() }
        shareName = parts.firstOrNull()?.trim().orEmpty()
        basePath = parts.drop(1).joinToString("\\") { it.trim() }
    }

    private val lock = Mutex()
    @Volatile private var client: SMBClient? = null
    @Volatile private var connection: Connection? = null
    @Volatile private var session: Session? = null
    @Volatile private var share: DiskShare? = null
    @Volatile private var closed = false

    // ---------------------------------------------------------------- connexion

    private fun connected(): Boolean {
        val s = share ?: return false
        return s.isConnected && connection?.isConnected == true
    }

    /** Connecte si besoin ; appelé sous [lock]. */
    private fun ensureConnected(): DiskShare {
        if (closed) throw StorageException(StorageError.Io("client fermé"))
        if (connected()) return share!!
        disconnectQuietly()
        val host = storage.host?.trim().orEmpty()
        if (host.isEmpty()) throw StorageException(StorageError.Unreachable("hôte manquant"))
        if (shareName.isEmpty()) throw StorageException(StorageError.ShareNotFound(null))
        val auth = authContext()
        val canEncrypt = !auth.isGuest && !auth.isAnonymous
        // Chiffrement demandé. Repli sans chiffrement si le serveur ne le permet pas (ou qu'un intermédiaire a ramené la
        // négociation en SMB 2.1) : la signature est alors exigée, pour qu'un tiers sur le réseau puisse au pire lire,
        // jamais modifier fichiers et listes ; et la connexion est signalée « non chiffrée » (ConnectionInfo.encrypted).
        // Une session invitée n'a pas de clé : ni chiffrement ni signature possibles, c'est le choix de l'utilisateur.
        return try {
            connectOnce(host, auth, encrypt = canEncrypt, signing = false).also { encrypted = canEncrypt }
        } catch (e: StorageException) {
            if (!canEncrypt || !mentionsEncryption(e)) throw e
            connectOnce(host, auth, encrypt = false, signing = true).also { encrypted = false }
        }
    }

    /** La connexion en cours est-elle chiffrée ? */
    @Volatile private var encrypted = false

    private fun mentionsEncryption(e: Throwable): Boolean {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            if (t.message?.contains("encrypt", ignoreCase = true) == true) return true
            t = t.cause
            depth++
        }
        return false
    }

    private fun connectOnce(host: String, auth: AuthenticationContext, encrypt: Boolean, signing: Boolean): DiskShare {
        val c = SMBClient(config(encrypt, signing))
        try {
            val conn = try {
                c.connect(host, storage.port ?: DEFAULT_PORT)
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.Connect), e)
            }
            val sess = try {
                conn.authenticate(auth)
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.Authenticate), e)
            }
            val sh = try {
                sess.connectShare(shareName)
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.TreeConnect, shareName), e)
            }
            if (sh !is DiskShare) {
                runCatching { sh.close() }
                throw StorageException(StorageError.ShareNotFound(shareName))
            }
            client = c
            connection = conn
            session = sess
            share = sh
            return sh
        } catch (e: Exception) {
            runCatching { c.close() }
            throw e
        }
    }

    private fun authContext(): AuthenticationContext = when {
        storage.auth == StorageAuth.None -> AuthenticationContext.guest()
        secret is StorageSecret.Password -> AuthenticationContext(
            storage.username?.trim().orEmpty(),
            secret.value.copyOf(),
            storage.domain?.trim()?.ifEmpty { null },
        )
        secret == null -> throw StorageException(StorageError.SecretMissing)
        else -> throw StorageException(StorageError.AuthFailed) // une clé SSH n'a pas de sens en SMB
    }

    private fun disconnectQuietly() {
        runCatching { share?.close() }
        runCatching { session?.close() }
        runCatching { connection?.close(true) }
        runCatching { client?.close() }
        share = null
        session = null
        connection = null
        client = null
    }

    /** Chemin smbj (relatif au partage, `\`, `""` pour la racine) de [path] du stockage. */
    internal fun smbPath(path: String): String = smbPathOf(basePath, path)

    /**
     * Exécute [block] sous le verrou. Si la connexion était déjà établie et tombe en route, elle est rétablie une fois
     * et [block] rejoué seulement si [idempotent].
     */
    private suspend fun <T> op(path: String, idempotent: Boolean = true, block: (DiskShare) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val wasConnected = connected()
                val sh = ensureConnected()
                try {
                    block(sh)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val err = translate(e, path)
                    if (wasConnected && idempotent && err is StorageError.Unreachable) {
                        disconnectQuietly()
                        val sh2 = ensureConnected()
                        try {
                            block(sh2)
                        } catch (e2: CancellationException) {
                            throw e2
                        } catch (e2: Exception) {
                            throw StorageException(translate(e2, path), e2)
                        }
                    } else {
                        throw if (e is StorageException) e else StorageException(err, e)
                    }
                }
            }
        }

    private fun translate(e: Exception, path: String): StorageError =
        SmbErrors.of(e, StoragePaths.normalize(path), share = shareName)

    // ---------------------------------------------------------------- contrat

    override suspend fun testConnection(): ConnectionInfo = op("/") { sh ->
        val info = sh.getFileInformation(smbPath("/"))
        if (!info.standardInformation.isDirectory) throw StorageException(StorageError.NotADirectory("/"))
        ConnectionInfo(
            space = spaceOf(sh),
            serverInfo = connection?.negotiatedProtocol?.dialect?.let { "SMB ${dialectName(it)}" },
            encrypted = encrypted,
        )
    }

    override suspend fun stat(path: String): RemoteEntry? = op(path) { sh -> statOrNull(sh, StoragePaths.normalize(path)) }

    override suspend fun list(path: String): List<RemoteEntry> = op(path) { sh ->
        val dir = StoragePaths.normalize(path)
        val e = statOrNull(sh, dir) ?: throw StorageException(StorageError.NotFound(dir))
        if (!e.isDirectory) throw StorageException(StorageError.NotADirectory(dir))
        sh.list(smbPath(dir)).mapNotNull { i ->
            val name = i.fileName
            if (name == "." || name == ".." || name.isEmpty()) return@mapNotNull null
            val attrs = i.fileAttributes
            val isDir = attrs and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L
            // Jonctions et liens de dossier (points d'analyse) : ignorés, pour ne jamais boucler.
            if (isDir && attrs and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value != 0L) return@mapNotNull null
            RemoteEntry(
                path = StoragePaths.join(dir, name),
                isDirectory = isDir,
                size = if (isDir) 0 else i.endOfFile.coerceAtLeast(0),
                modifiedAt = timeOf(i.lastWriteTime),
            )
        }
    }

    override suspend fun openRead(path: String, offset: Long): InputStream {
        require(offset >= 0)
        val p = StoragePaths.normalize(path)
        val (file, chunk) = op(p) { sh ->
            val f = sh.openFile(
                smbPath(p),
                EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.SYNCHRONIZE),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE),
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE, SMB2CreateOptions.FILE_SEQUENTIAL_ONLY),
            )
            f to chunkSize(read = true)
        }
        return SmbInputStream(file, offset, chunk, p)
    }

    override suspend fun upload(
        path: String,
        source: InputStream,
        length: Long,
        append: Boolean,
        onProgress: (Long) -> Unit,
    ) = op(path, idempotent = false) { sh ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.IsADirectory(p))
        val parent = StoragePaths.parent(p)
        val pe = statOrNull(sh, parent) ?: throw StorageException(StorageError.NotFound(parent))
        if (!pe.isDirectory) throw StorageException(StorageError.NotADirectory(parent))
        val file = sh.openFile(
            smbPath(p),
            EnumSet.of(
                AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_WRITE_DATA, AccessMask.FILE_APPEND_DATA,
                AccessMask.FILE_WRITE_ATTRIBUTES, AccessMask.SYNCHRONIZE,
            ),
            EnumSet.of(FileAttributes.FILE_ATTRIBUTE_NORMAL),
            EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ),
            if (append) SMB2CreateDisposition.FILE_OPEN_IF else SMB2CreateDisposition.FILE_OVERWRITE_IF,
            EnumSet.of(SMB2CreateOptions.FILE_NON_DIRECTORY_FILE),
        )
        file.use { f ->
            var offset = if (append) f.length else 0L
            // Blocs de 256 Kio au plus : la progression est signalée au moins à ce rythme (contrat de upload).
            val buf = ByteArray(minOf(chunkSize(read = false), PROGRESS_STEP.toInt()))
            var written = 0L
            var reported = 0L
            while (true) {
                val n = source.read(buf)
                if (n < 0) break
                if (n == 0) continue
                var off = 0
                while (off < n) {
                    val w = f.write(buf, offset, off, n - off).toInt()
                    if (w <= 0) throw StorageException(StorageError.Io("SMB : écriture nulle"))
                    off += w
                    offset += w
                }
                written += n
                if (written - reported >= PROGRESS_STEP) {
                    reported = written
                    onProgress(written)
                }
            }
            if (written != reported || written == 0L) onProgress(written)
        }
    }

    override suspend fun mkdirs(path: String) = op(path) { sh ->
        val p = StoragePaths.normalize(path)
        val root = statOrNull(sh, StoragePaths.ROOT) ?: throw StorageException(StorageError.NotFound(StoragePaths.ROOT))
        if (!root.isDirectory) throw StorageException(StorageError.NotADirectory(StoragePaths.ROOT))
        if (p == StoragePaths.ROOT) return@op
        var current = StoragePaths.ROOT
        for (segment in p.removePrefix("/").split('/')) {
            current = StoragePaths.join(current, segment)
            val e = statOrNull(sh, current)
            when {
                e == null -> try {
                    sh.mkdir(smbPath(current))
                } catch (ex: SMBApiException) {
                    val again = statOrNull(sh, current)
                    if (again == null || !again.isDirectory) throw StorageException(translate(ex, current), ex)
                }
                !e.isDirectory -> throw StorageException(StorageError.NotADirectory(current))
            }
        }
    }

    override suspend fun delete(path: String) = op(path) { sh ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        val e = statOrNull(sh, p) ?: return@op
        try {
            if (e.isDirectory) sh.rmdir(smbPath(p), false) else sh.rm(smbPath(p))
        } catch (ex: SMBApiException) {
            if (ex.status in GONE) return@op
            throw StorageException(translate(ex, p), ex)
        }
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) = op(from, idempotent = false) { sh ->
        val f = StoragePaths.normalize(from)
        val t = StoragePaths.normalize(to)
        if (f == t) return@op
        if (f == StoragePaths.ROOT || t == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied("/"))
        val source = statOrNull(sh, f) ?: throw StorageException(StorageError.NotFound(f))
        val parent = StoragePaths.parent(t)
        val pe = statOrNull(sh, parent) ?: throw StorageException(StorageError.NotFound(parent))
        if (!pe.isDirectory) throw StorageException(StorageError.NotADirectory(parent))
        // Même nom à la casse près : le partage est insensible à la casse, ce n'est pas un écrasement.
        val caseOnly = f.equals(t, ignoreCase = true)
        val target = if (caseOnly) null else statOrNull(sh, t)
        if (target != null) {
            when {
                !replace -> throw StorageException(StorageError.AlreadyExists(t))
                // Le remplacement ne vaut que fichier sur fichier : jamais un dossier remplacé ni remplaçant.
                target.isDirectory -> throw StorageException(StorageError.IsADirectory(t))
                source.isDirectory -> throw StorageException(StorageError.AlreadyExists(t))
            }
        }
        val entry = sh.open(
            smbPath(f),
            EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.SYNCHRONIZE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        entry.use {
            try {
                it.rename(smbPath(t), replace)
            } catch (ex: SMBApiException) {
                val err = if (ex.status == NtStatus.STATUS_OBJECT_NAME_COLLISION) {
                    StorageError.AlreadyExists(t)
                } else {
                    translate(ex, f)
                }
                throw StorageException(err, ex)
            }
        }
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = op(path) { sh ->
        val p = StoragePaths.normalize(path)
        try {
            sh.setFileInformation(
                smbPath(p),
                FileBasicInformation(
                    FileBasicInformation.DONT_SET,
                    FileBasicInformation.DONT_SET,
                    FileTime.ofEpochMillis(modifiedAt),
                    FileBasicInformation.DONT_SET,
                    0L, // 0 = attributs inchangés
                ),
            )
            true
        } catch (ex: SMBApiException) {
            when (ex.status) {
                NtStatus.STATUS_NOT_SUPPORTED, NtStatus.STATUS_INVALID_INFO_CLASS -> false
                else -> throw StorageException(translate(ex, p), ex)
            }
        }
    }

    override suspend fun space(path: String): SpaceInfo? = op(path) { sh -> spaceOf(sh) }

    override fun close() {
        closed = true
        disconnectQuietly()
    }

    // ---------------------------------------------------------------- outils

    private fun statOrNull(sh: DiskShare, path: String): RemoteEntry? = try {
        val info = sh.getFileInformation(smbPath(path))
        val isDir = info.standardInformation.isDirectory
        RemoteEntry(
            path = path,
            isDirectory = isDir,
            size = if (isDir) 0 else info.standardInformation.endOfFile.coerceAtLeast(0),
            modifiedAt = timeOf(info.basicInformation.lastWriteTime),
        )
    } catch (e: SMBApiException) {
        if (e.status in GONE) null else throw e
    }

    private fun spaceOf(sh: DiskShare): SpaceInfo? = try {
        val i = sh.shareInformation
        SpaceInfo(freeBytes = i.callerFreeSpace.coerceAtLeast(0), totalBytes = i.totalSpace.takeIf { it > 0 })
    } catch (e: SMBApiException) {
        null
    }

    private fun chunkSize(read: Boolean): Int {
        val np = connection?.negotiatedProtocol
        val max = (if (read) np?.maxReadSize else np?.maxWriteSize) ?: DEFAULT_CHUNK
        return max.coerceIn(64 * 1024, MAX_CHUNK)
    }

    /** Lecture à partir d'un décalage, par blocs ; la fermeture ferme le fichier distant. */
    private inner class SmbInputStream(
        private val file: File,
        private var position: Long,
        chunk: Int,
        private val path: String,
    ) : InputStream() {
        private val buf = ByteArray(chunk)
        private var len = 0
        private var pos = 0
        private var eof = false
        private var closedStream = false

        private fun fill(): Boolean {
            if (eof) return false
            val n = try {
                file.read(buf, position, 0, buf.size)
            } catch (e: Exception) {
                throw StorageException(translate(e, path), e)
            }
            if (n <= 0) {
                eof = true
                return false
            }
            position += n
            len = n
            pos = 0
            return true
        }

        override fun read(): Int {
            if (pos >= len && !fill()) return -1
            return buf[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, l: Int): Int {
            if (l == 0) return 0
            if (pos >= len && !fill()) return -1
            val n = minOf(l, len - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = len - pos

        override fun close() {
            if (closedStream) return
            closedStream = true
            runCatching { file.close() }
        }
    }

    /**
     * Ouvre la socket avec un délai de 30 s (smbj appelle `createSocket(host, port)` sans délai), et sans l'algorithme de
     * Nagle : smbj envoie l'en-tête de 4 octets à part du corps des requêtes de plus de 9 000 octets, et la fin de chaque
     * écriture attendait alors l'accusé retardé du serveur (jusqu'à ~40 ms par requête).
     */
    private object ConnectTimeoutSocketFactory : SocketFactory() {
        private fun socket() = Socket().apply { tcpNoDelay = true }
        override fun createSocket(): Socket = socket()
        override fun createSocket(host: String, port: Int): Socket =
            socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            socket().apply {
                bind(InetSocketAddress(localHost, localPort))
                connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            }
        override fun createSocket(host: InetAddress, port: Int): Socket =
            socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) }
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            socket().apply {
                bind(InetSocketAddress(localAddress, localPort))
                connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS)
            }
    }

    internal companion object {
        /** [signing] : exigée pour le repli sans chiffrement (une session non chiffrée reste au moins intègre). */
        internal fun config(encrypt: Boolean, signing: Boolean): SmbConfig = SmbConfig.builder()
            .withSecurityProvider(BCSecurityProvider())
            .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1)
            .withEncryptData(encrypt)
            .withSigningRequired(signing)
            .withDfsEnabled(false)
            .withMultiProtocolNegotiate(false)
            .withTimeout(REQUEST_TIMEOUT_S, TimeUnit.SECONDS)
            // Pas de délai de lecture sur la socket : smbj couperait une connexion simplement inactive. Les requêtes ont
            // leur propre délai (withTimeout) et l'ouverture le sien (ConnectTimeoutSocketFactory).
            .withSoTimeout(0)
            .withSocketFactory(ConnectTimeoutSocketFactory)
            .build()

        const val DEFAULT_PORT = 445
        const val CONNECT_TIMEOUT_MS = 30_000
        const val REQUEST_TIMEOUT_S = 60L
        const val PROGRESS_STEP = 256L * 1024
        const val DEFAULT_CHUNK = 1024 * 1024
        const val MAX_CHUNK = 4 * 1024 * 1024

        private val GONE = setOf(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_DELETE_PENDING,
            NtStatus.STATUS_FILE_DELETED,
        )

        /** Chemin smbj sous [base] (déjà en `\`) pour le chemin de stockage [path]. */
        fun smbPathOf(base: String, path: String): String {
            val rel = StoragePaths.normalize(path).removePrefix("/").replace('/', '\\')
            return when {
                base.isEmpty() -> rel
                rel.isEmpty() -> base
                else -> "$base\\$rel"
            }
        }

        /** Date Windows → ms epoch ; null pour 0 (date absente). */
        fun timeOf(t: FileTime?): Long? = t?.takeIf { it.windowsTimeStamp > 0 }?.toEpochMillis()

        private fun dialectName(d: SMB2Dialect) = when (d) {
            SMB2Dialect.SMB_3_1_1 -> "3.1.1"
            SMB2Dialect.SMB_3_0_2 -> "3.0.2"
            SMB2Dialect.SMB_3_0 -> "3.0"
            SMB2Dialect.SMB_2_1 -> "2.1"
            SMB2Dialect.SMB_2_0_2 -> "2.0.2"
            else -> d.name
        }
    }
}
