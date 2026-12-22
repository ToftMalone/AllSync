package com.allsync.storage.smb

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.storage.ConnectionInfo
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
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
import com.hierynomus.mssmb2.SMB2Packet
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.smbj.SMBClient
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.auth.AuthenticationContext
import com.hierynomus.smbj.connection.AllSyncSmbjConnection
import com.hierynomus.smbj.connection.Connection
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import com.hierynomus.smbj.session.Session
import com.hierynomus.smbj.share.AllSyncSmbjShare
import com.hierynomus.smbj.share.Directory
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.InputStream
import java.util.EnumSet
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException

/**
 * Client SMB 2/3 sur smbj (docs/spec/etape2.md §4.2 à §4.4).
 *
 * - [Storage.share] = `partage` ou `partage/sous/dossier` : `/` du stockage est la racine du partage, ou ce sous-dossier.
 * - [Storage.domain] facultatif ; `auth = None` → invité.
 * - Dialectes 3.1.1 à 2.1. Avec un mot de passe : chiffrement demandé (le serveur peut ne pas le permettre), signature
 *   exigée sinon, et jamais de session invitée ou anonyme à la place du compte. Voir [SmbWire] pour le contrôle des réponses.
 * - Délais : 30 s pour ouvrir la connexion, 60 s par requête ; un serveur muet est lâché, voir [guarded].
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
        mangledNames = true,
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
    @Volatile private var wire: SmbWire? = null
    @Volatile private var closed = false

    // ---------------------------------------------------------------- connexion

    private fun connected(): Boolean {
        val s = share ?: return false
        if (wire?.condemned != false) return false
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
        // Session invitée ou anonyme voulue par l'utilisateur : pas de clé, donc ni chiffrement ni signature possibles.
        return connectOnce(host, auth, account = !auth.isGuest && !auth.isAnonymous)
    }

    /** La connexion en cours est-elle chiffrée ? Vu sur la session ouverte, pas seulement demandé. */
    @Volatile private var encrypted = false

    /**
     * [account] : identification avec un compte. La session doit alors être celle de ce compte (certains serveurs
     * répondent « invité » à un nom inconnu, et un faux serveur peut le faire sans connaître le mot de passe), et chaque
     * réponse doit être chiffrée ou, si le serveur ne chiffre pas, signée : un tiers sur le réseau peut au pire lire,
     * jamais modifier fichiers et listes. Une connexion non chiffrée est signalée (ConnectionInfo.encrypted).
     */
    private fun connectOnce(host: String, auth: AuthenticationContext, account: Boolean): DiskShare {
        val w = SmbWire()
        wire = w
        val c = SMBClient(config(account, w))
        try {
            val conn = try {
                c.connect(host, storage.port ?: DEFAULT_PORT)
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.Connect), e)
            }
            val sess = try {
                conn.authenticate(auth).also {
                    if (account && (it.isGuest || it.isAnonymous)) throw SMB2GuestSigningRequiredException()
                    encrypted = it.shouldEncryptData()
                    if (account) {
                        // smbj lève cette exigence quand le serveur impose le chiffrement ; elle vaut pour le clair.
                        it.sessionContext.isSigningRequired = true
                        w.protect(it.sessionId, encrypted)
                    }
                }
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.Authenticate), e)
            }
            val sh = try {
                sess.connectShare(shareName)
            } catch (e: Exception) {
                throw StorageException(SmbErrors.of(e, "/", SmbErrors.Stage.TreeConnect, shareName), e)
            }
            if (sh !is DiskShare) throw StorageException(StorageError.ShareNotFound(shareName))
            client = c
            connection = conn
            session = sess
            share = sh
            return sh
        } catch (e: Throwable) {
            w.abort()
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

    /** Fin de connexion polie, bornée à [GOODBYE_MS] ; immédiate si la connexion est déjà perdue. */
    private fun disconnectQuietly() {
        val w = wire
        val cut = w?.let {
            if (it.condemned) it.abort()
            it.abortAfter(GOODBYE_MS)
        }
        runCatching { share?.close() }
        runCatching { session?.close() }
        runCatching { connection?.close(true) }
        runCatching { client?.close() }
        cut?.cancel(false)
        w?.abort()
        share = null
        session = null
        connection = null
        client = null
        wire = null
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
                guarded {
                    val wasConnected = connected()
                    val sh = ensureConnected()
                    try {
                        attempt(path, sh, block)
                    } catch (e: StorageException) {
                        if (!wasConnected || !idempotent || e.error !is StorageError.Unreachable) throw e
                        currentCoroutineContext().ensureActive()
                        attempt(path, ensureConnected(), block)
                    }
                }
            }
        }

    /** [block], erreurs traduites ; une connexion qui a lâché est coupée (la suivante sera neuve). */
    private fun <T> attempt(path: String, sh: DiskShare, block: (DiskShare) -> T): T = try {
        block(sh)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        val err = translate(e, path)
        if (err is StorageError.Unreachable) disconnectQuietly()
        throw if (e is StorageException) e else StorageException(err, e)
    } catch (e: StackOverflowError) {
        // smbj suit les liens renvoyés par le serveur en s'appelant lui-même, sans limite.
        wire?.abort()
        disconnectQuietly()
        throw StorageException(StorageError.Protocol("SMB : boucle de liens"), e)
    }

    /**
     * Exécute [block], fait d'appels bloquants que l'annulation d'une coroutine n'interrompt pas, sous surveillance : la
     * connexion est coupée si un envoi n'avance plus depuis [WRITE_STALL_MS] (smbj n'y met aucune limite), ou si l'arrêt
     * est demandé et que plus rien ne passe depuis [CANCEL_IDLE_MS]. Tant que des octets passent, un arrêt laisse finir
     * les écritures en vol : la reprise compte sur un fichier sans trou.
     */
    private suspend fun <T> guarded(block: suspend () -> T): T = coroutineScope {
        val finished = CompletableDeferred<Unit>()
        launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                while (withTimeoutOrNull(WATCH_MS) { finished.await() } == null) {
                    wire?.let { if (it.blockedWriteMs() > WRITE_STALL_MS) it.abort() }
                }
            } catch (e: CancellationException) {
                val cancelledAt = System.nanoTime()
                withContext(NonCancellable) {
                    while (withTimeoutOrNull(1_000) { finished.await() } == null) {
                        val waited = (System.nanoTime() - cancelledAt) / 1_000_000
                        wire?.let { if (minOf(it.idleMs(), waited) > CANCEL_IDLE_MS) it.abort() }
                    }
                }
                throw e
            }
        }
        try {
            block()
        } finally {
            finished.complete(Unit)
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
            // Jonctions et liens de dossier : non suivis, pour ne jamais boucler. Lien vers un fichier : sa taille et sa
            // date dans la liste sont celles du lien, alors que toute autre opération viserait la cible.
            if (isUnfollowed(attrs, i.eaSize)) {
                return@mapNotNull RemoteEntry(StoragePaths.join(dir, name), isDir, skipped = SkippedEntry.NotFollowed)
            }
            val real = if (SHORT_NAME.matches(name)) realName(sh, dir, name) else name
            if (real == null) {
                return@mapNotNull RemoteEntry(StoragePaths.join(dir, name), isDir, skipped = SkippedEntry.UndecodableName)
            }
            RemoteEntry(
                path = StoragePaths.join(dir, real),
                isDirectory = isDir,
                size = if (isDir) 0 else i.endOfFile.coerceAtLeast(0),
                modifiedAt = timeOf(i.lastWriteTime),
                alias = name.takeIf { it != real },
            )
        }
    }

    /**
     * Le vrai nom de [name], qui a la forme des noms que Samba donne aux noms impossibles sous Windows (« CSHOFG~F » pour
     * « Vol. 2. », « NDH6SA~M.TXT » pour « nul.txt »). Seulement pour ceux que l'app a pu envoyer elle-même
     * ([StorageCapabilities.isMangled]) : les autres (« : », « ? »…) ne s'ouvrent que sous le nom montré, qui reste.
     * null si le serveur ne répond pas pour cet élément : on ne sait pas de quel fichier il s'agit.
     */
    private fun realName(sh: DiskShare, dir: String, name: String): String? = try {
        val real = sh.getFileInformation(smbPath(StoragePaths.join(dir, name))).nameInformation.orEmpty()
            .trimEnd('\u0000').substringAfterLast('\\')
        if (capabilities.isMangled(real) && real.none { it in capabilities.forbiddenNameChars }) real else name
    } catch (e: SMBApiException) {
        if (StorageException(translate(e, dir), e).error.connectionLevel) throw e
        null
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
            f to AllSyncSmbjShare.readBufferSize(sh)
        }
        return SmbPipeline.ReadAheadStream(
            asyncFile(file, p),
            offset,
            chunk,
            onClose = { file.close() },
            mapError = { e -> StorageException(translate(e, p), e) },
        )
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
        // Le parent n'est examiné que si l'ouverture échoue faute de chemin (le moteur l'a créé juste avant) : même
        // erreur qu'avant, trois requêtes de moins par fichier.
        val file = try {
            sh.openFile(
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
        } catch (ex: SMBApiException) {
            if (ex.status in NO_PATH) checkParent(sh, p)
            throw ex
        }
        file.use { f ->
            val start = if (append) f.length else 0L
            SmbPipeline.write(asyncFile(f, p), source, start, length, AllSyncSmbjShare.writeBufferSize(sh), onProgress)
        }
        Unit
    }

    override suspend fun mkdirs(path: String) = op(path) { sh ->
        val p = StoragePaths.normalize(path)
        // Du plus profond vers la racine : un dossier qui existe déjà (cas courant) coûte un seul examen, au lieu d'un
        // par niveau depuis la racine.
        val missing = ArrayDeque<String>()
        var current = p
        while (true) {
            val e = if (current == StoragePaths.ROOT) {
                statOrNull(sh, current) ?: throw StorageException(StorageError.NotFound(current))
            } else {
                dirStatOrNull(sh, current)
            }
            if (e != null) {
                if (!e.isDirectory) throw StorageException(StorageError.NotADirectory(current))
                break
            }
            missing.addFirst(current)
            current = StoragePaths.parent(current)
        }
        for (dir in missing) {
            try {
                sh.mkdir(smbPath(dir))
            } catch (ex: SMBApiException) {
                val again = statOrNull(sh, dir)
                if (again == null || !again.isDirectory) throw StorageException(translate(ex, dir), ex)
            }
        }
    }

    override suspend fun delete(path: String) = op(path) { sh ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        val e = statOrNull(sh, p) ?: return@op
        try {
            // Jamais à travers un lien : s'il y en a un à cet endroit, c'est lui qui serait supprimé, pas sa cible.
            sh.open(
                smbPath(p),
                EnumSet.of(AccessMask.DELETE),
                null,
                SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN,
                EnumSet.of(
                    if (e.isDirectory) SMB2CreateOptions.FILE_DIRECTORY_FILE else SMB2CreateOptions.FILE_NON_DIRECTORY_FILE,
                    SMB2CreateOptions.FILE_OPEN_REPARSE_POINT,
                ),
            ).use { it.deleteOnClose() }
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
        // Source absente : l'ouverture échoue (NotFound(from)) ; son type vient de la réponse à l'ouverture.
        val entry = sh.open(
            smbPath(f),
            EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES, AccessMask.SYNCHRONIZE),
            null,
            SMB2ShareAccess.ALL,
            SMB2CreateDisposition.FILE_OPEN,
            null,
        )
        entry.use {
            // Même nom à la casse près : le partage est insensible à la casse, ce n'est pas un écrasement. Sans
            // `replace`, le serveur refuse lui-même une cible existante (OBJECT_NAME_COLLISION), sans examen préalable.
            val caseOnly = f.equals(t, ignoreCase = true)
            val target = if (caseOnly || !replace) null else statOrNull(sh, t)
            if (target != null) {
                when {
                    // Le remplacement ne vaut que fichier sur fichier : jamais un dossier remplacé ni remplaçant.
                    target.isDirectory -> throw StorageException(StorageError.IsADirectory(t))
                    it is Directory -> throw StorageException(StorageError.AlreadyExists(t))
                }
            }
            try {
                it.rename(smbPath(t), replace)
            } catch (ex: SMBApiException) {
                if (ex.status in NO_PATH) checkParent(sh, t)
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

    /** Comme [statOrNull], mais un chemin qui traverse un fichier (NOT_A_DIRECTORY) compte comme absent. */
    private fun dirStatOrNull(sh: DiskShare, path: String): RemoteEntry? = try {
        statOrNull(sh, path)
    } catch (e: SMBApiException) {
        if (e.status == NtStatus.STATUS_NOT_A_DIRECTORY) null else throw e
    }

    /** Lance NotFound / NotADirectory du parent de [path] s'il manque ou n'est pas un dossier ; sinon ne fait rien. */
    private fun checkParent(sh: DiskShare, path: String) {
        val parent = StoragePaths.parent(path)
        val pe = statOrNull(sh, parent) ?: throw StorageException(StorageError.NotFound(parent))
        if (!pe.isDirectory) throw StorageException(StorageError.NotADirectory(parent))
    }

    private fun spaceOf(sh: DiskShare): SpaceInfo? = try {
        val i = sh.shareInformation
        SpaceInfo(freeBytes = i.callerFreeSpace.coerceAtLeast(0), totalBytes = i.totalSpace.takeIf { it > 0 })
    } catch (e: SMBApiException) {
        null
    }

    /** [file] vu par [SmbPipeline] : requêtes asynchrones de smbj, réponses vérifiées comme le fait smbj en synchrone. */
    private fun asyncFile(file: File, path: String) = object : SmbPipeline.AsyncFile {
        private val used = wire

        override fun sendWrite(buf: ByteArray, off: Int, length: Int, fileOffset: Long): SmbPipeline.Pending<Int> {
            val future = AllSyncSmbjShare.writeAsync(file, buf, off, length, fileOffset)
            return SmbPipeline.Pending {
                val r = receive(file, future)
                if (r.header.statusCode != NtStatus.STATUS_SUCCESS.value) throw SMBApiException(r.header, "Write failed for $path")
                r.bytesWritten
            }
        }

        private fun <P : SMB2Packet> receive(file: File, future: Future<P>): P = try {
            AllSyncSmbjShare.receive(file, future, REQUEST_TIMEOUT_MS)
        } catch (e: Exception) {
            // Sinon chaque requête en vol, puis la fermeture du fichier, attendrait à son tour 60 s.
            if (translate(e, path) is StorageError.Unreachable) used?.condemn()
            throw e
        }

        override fun writeSync(buf: ByteArray, off: Int, length: Int, fileOffset: Long): Int =
            file.write(buf, fileOffset, off, length).toInt()

        override fun sendRead(fileOffset: Long, length: Int): SmbPipeline.Pending<ByteArray?> {
            val future = AllSyncSmbjShare.readAsync(file, fileOffset, length)
            return SmbPipeline.Pending {
                val r = receive(file, future)
                when (r.header.statusCode) {
                    NtStatus.STATUS_SUCCESS.value -> r.data
                    NtStatus.STATUS_END_OF_FILE.value -> null
                    else -> throw SMBApiException(r.header, "Read failed for $path")
                }
            }
        }

        override fun canSend(bytes: Int): Boolean {
            val c = connection ?: return false
            // smbj n'accorde à une requête tous ses crédits que s'il en reste davantage (Connection.send).
            return AllSyncSmbjConnection.availableCredits(c) > 1 + (bytes - 1) / CREDIT_BYTES
        }

        override fun setLength(length: Long) = file.setLength(length)
    }

    internal companion object {
        /**
         * [account] : session d'un compte, chiffrée si le serveur le permet et signée sinon (smbj ne signe pas ce qu'il
         * chiffre). Une session invitée n'a pas de clé.
         */
        internal fun config(account: Boolean, wire: SmbWire): SmbConfig = SmbConfig.builder()
            .withSecurityProvider(SmbSecurityProvider())
            .withDialects(SMB2Dialect.SMB_3_1_1, SMB2Dialect.SMB_3_0_2, SMB2Dialect.SMB_3_0, SMB2Dialect.SMB_2_1)
            .withEncryptData(account)
            .withSigningRequired(account)
            .withDfsEnabled(false)
            // Sinon smbj garde ouvert, et en mémoire, chaque dossier listé jusqu'à la fin de la connexion.
            .withDirectoryLeasingEnabled(false)
            .withMultiProtocolNegotiate(false)
            .withTimeout(REQUEST_TIMEOUT_S, TimeUnit.SECONDS)
            // Pas de délai de lecture sur la socket : smbj couperait une connexion simplement inactive. Les requêtes ont
            // leur propre délai (withTimeout) et l'ouverture le sien (SmbWire).
            .withSoTimeout(0)
            .withSocketFactory(wire.socketFactory)
            .withTransportLayerFactory(wire.transportFactory)
            // Requêtes READ/WRITE jusqu'à ce bloc (smbj prend le minimum avec ce que le serveur a négocié).
            .withReadBufferSize(IO_CHUNK)
            .withWriteBufferSize(IO_CHUNK)
            .build()

        /** Forme des noms de remplacement de Samba (`mangled names`, méthode hash2) et des noms courts de Windows. */
        private val SHORT_NAME = Regex("""[^~.]{1,6}~[0-9A-Z]{1,6}(\.[^.]{1,3})?""")

        const val DEFAULT_PORT = 445
        const val CONNECT_TIMEOUT_MS = 30_000
        const val REQUEST_TIMEOUT_S = 60L
        const val REQUEST_TIMEOUT_MS = REQUEST_TIMEOUT_S * 1000

        /** Délai de la déconnexion polie (partage, session), avant de fermer la socket. */
        private const val GOODBYE_MS = 5_000L
        private const val WATCH_MS = 5_000L
        /** Envoi bloqué (le serveur ne lit plus) : au-delà, la connexion est coupée. */
        private const val WRITE_STALL_MS = 60_000L
        /** Après une demande d'arrêt, silence au-delà duquel la connexion est coupée. */
        private const val CANCEL_IDLE_MS = 30_000L

        /** Taille visée d'une requête READ/WRITE ; avec [SmbPipeline.DEPTH] en vol, de quoi couvrir l'aller-retour. */
        const val IO_CHUNK = 2 * 1024 * 1024
        /** Octets couverts par un crédit SMB 2.1+. */
        private const val CREDIT_BYTES = 65_536

        /** Ouverture ou renommage refusé faute de chemin : le parent manque peut-être, ou n'est pas un dossier. */
        private val NO_PATH = setOf(
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_NOT_A_DIRECTORY,
        )

        private val GONE = setOf(
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND,
            NtStatus.STATUS_OBJECT_PATH_NOT_FOUND,
            NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_DELETE_PENDING,
            NtStatus.STATUS_FILE_DELETED,
        )

        /**
         * Chemin smbj sous [base] (déjà en `\`) pour le chemin de stockage [path]. Un nom qui contient `\` (permis
         * ailleurs) est refusé : il désignerait un autre dossier.
         */
        fun smbPathOf(base: String, path: String): String {
            if ('\\' in path) throw StorageException(StorageError.NameNotAllowed(path))
            val rel = StoragePaths.normalize(path).removePrefix("/").replace('/', '\\')
            return when {
                base.isEmpty() -> rel
                rel.isEmpty() -> base
                else -> "$base\\$rel"
            }
        }

        /**
         * Élément d'une liste à ne pas suivre : tout dossier à point d'analyse, et les fichiers qui sont des liens
         * symboliques ([eaSize] porte alors le type du point d'analyse, MS-FSCC 2.4.17). Les autres fichiers à point
         * d'analyse (déduplication, fichiers en ligne) sont de vrais fichiers.
         */
        internal fun isUnfollowed(attributes: Long, eaSize: Long): Boolean = when {
            attributes and FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.value == 0L -> false
            attributes and FileAttributes.FILE_ATTRIBUTE_DIRECTORY.value != 0L -> true
            else -> eaSize and 0xFFFFFFFFL == IO_REPARSE_TAG_SYMLINK
        }

        private const val IO_REPARSE_TAG_SYMLINK = 0xA000000CL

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
