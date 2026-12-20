package com.allsync.storage.sftp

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
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.jcraft.jsch.SftpATTRS
import com.jcraft.jsch.SftpException
import com.jcraft.jsch.SftpProgressMonitor
import com.jcraft.jsch.UIKeyboardInteractive
import com.jcraft.jsch.UserInfo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.cancellation.CancellationException

/**
 * Client SFTP sur jsch (fork mwiede), docs/spec/etape2.md §4.2 à §4.5.
 *
 * - `/` du stockage = dossier de connexion de l'utilisateur (ou [Storage.share] s'il est donné : absolu, ou relatif
 *   au dossier de connexion).
 * - Clé d'hôte épinglée ([Storage.pinnedFingerprint], `SHA256:base64`) ; au premier contact, [testConnection] lance
 *   [StorageError.FingerprintUnknown] avec l'empreinte vue. Jamais de `StrictHostKeyChecking=no`.
 * - Mot de passe (+ keyboard-interactive) ou clé privée avec phrase secrète facultative.
 * - Un canal SFTP principal (protégé par un verrou) pour les opérations courtes et l'envoi ; chaque [openRead] lit sur
 *   son propre canal, pour que le moteur puisse lire et interroger le même stockage en même temps. Les canaux de
 *   lecture refermés proprement sont gardés (au plus [MAX_IDLE_READERS]) et resservent au fichier suivant : ouvrir un
 *   canal coûte trois allers-retours.
 * - Débit : [BULK_REQUESTS] requêtes de 32 Kio en vol par canal (16 par défaut dans jsch, soit 512 Kio par aller-retour).
 * - Moins d'allers-retours par fichier : dossiers connus mémorisés par [mkdirs], et les vérifications préalables de
 *   [upload] et [rename] ne sont faites qu'en cas d'échec, pour nommer la bonne erreur.
 *
 * Signature du constructeur figée : c'est celle qu'appelle [com.allsync.storage.DefaultStorageClientFactory].
 */
class SftpStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : StorageClient {

    /**
     * Le remplacement atomique (`posix-rename@openssh.com`) dépend du serveur et n'est connu qu'une fois connecté ; les
     * capacités étant constantes pour une instance, on annonce faux : le moteur fait l'échange en trois renommages.
     */
    override val capabilities = StorageCapabilities(
        mtimeToleranceMs = 1_000,
        setModified = true,
        atomicReplace = false,
        resumeRead = true,
        resumeWrite = true,
        caseInsensitive = false,
        maxNameBytes = 255,
        forbiddenNameChars = "/",
    )

    private val lock = Mutex()
    private val hostKeys = PinnedHostKeyRepository(storage.pinnedFingerprint)

    @Volatile private var session: Session? = null
    @Volatile private var channel: ChannelSftp? = null
    @Volatile private var base: String = "/"
    @Volatile private var closed = false

    /** Canaux de lecture libres, avec la session qui les porte ; protégé par lui-même. */
    private val idleReaders = ArrayDeque<Pair<Session, ChannelSftp>>()

    /**
     * Dossiers dont l'existence a été vue par [mkdirs] (créés ou trouvés) : un nouvel appel pour l'un d'eux ne coûte
     * rien. Oubliés quand le client les supprime ou les renomme ; si un autre les a supprimés entre-temps, [upload]
     * s'en aperçoit à l'échec et recrée le dossier, comme l'aurait fait [mkdirs].
     */
    private val knownDirs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Date d'accès du dernier [stat] (chemin serveur, secondes), pour que [setModified] n'ait pas à relire. */
    @Volatile private var lastAtime: Pair<String, Int>? = null

    // ---------------------------------------------------------------- connexion

    private fun connected(): Boolean {
        val s = session ?: return false
        val c = channel ?: return false
        return s.isConnected && c.isConnected && !c.isClosed
    }

    /** Connecte si besoin ; appelé sous [lock]. */
    private fun ensureConnected(): ChannelSftp {
        if (closed) throw StorageException(StorageError.Io("client fermé"))
        if (connected()) return channel!!
        disconnectQuietly()
        val s = openSession()
        try {
            val c = s.openChannel("sftp") as ChannelSftp
            c.setBulkRequests(BULK_REQUESTS) // avant connect : la file de réception est dimensionnée à ce moment
            c.connect(CONNECT_TIMEOUT_MS)
            base = resolveBase(c)
            session = s
            channel = c
            return c
        } catch (e: SftpException) {
            s.disconnect()
            throw StorageException(SftpErrors.ofSftp(e, "/"), e)
        } catch (e: Exception) {
            s.disconnect()
            throw StorageException(SftpErrors.ofSession(e, hostKeys.observed, storage.pinnedFingerprint), e)
        }
    }

    private fun openSession(): Session {
        val host = storage.host?.trim().orEmpty()
        if (host.isEmpty()) throw StorageException(StorageError.Unreachable("hôte manquant"))
        if (storage.auth != StorageAuth.None && secret == null) throw StorageException(StorageError.SecretMissing)
        try {
            val jsch = JSch()
            jsch.hostKeyRepository = hostKeys
            val s = jsch.getSession(storage.username?.trim().orEmpty(), host, storage.port ?: DEFAULT_PORT)
            s.hostKeyRepository = hostKeys
            s.setConfig("StrictHostKeyChecking", "yes")
            s.setConfig("HashKnownHosts", "no")
            when (secret) {
                is StorageSecret.SshKey -> {
                    val pass = secret.passphrase?.let { String(it).toByteArray(Charsets.UTF_8) }
                    jsch.addIdentity("allsync-${storage.id}", secret.privateKey.copyOf(), null, pass)
                    pass?.fill(0)
                    s.setConfig("PreferredAuthentications", "publickey")
                }
                is StorageSecret.Password -> {
                    val pwd = String(secret.value)
                    s.setPassword(pwd.toByteArray(Charsets.UTF_8))
                    s.userInfo = PasswordUserInfo(pwd)
                    s.setConfig("PreferredAuthentications", "password,keyboard-interactive")
                }
                null -> s.setConfig("PreferredAuthentications", "none,password,keyboard-interactive")
            }
            s.setServerAliveInterval(KEEPALIVE_MS)
            s.serverAliveCountMax = 4
            s.connect(CONNECT_TIMEOUT_MS)
            return s
        } catch (e: StorageException) {
            throw e
        } catch (e: Exception) {
            throw StorageException(SftpErrors.ofSession(e, hostKeys.observed, storage.pinnedFingerprint), e)
        }
    }

    private fun resolveBase(c: ChannelSftp): String {
        val home = runCatching { c.home }.getOrNull()?.takeIf { it.startsWith("/") } ?: c.realpath(".")
        val share = storage.share?.trim()?.trim('/')?.takeIf { it.isNotEmpty() }
        val raw = when {
            share == null -> home
            storage.share.trim().startsWith("/") -> "/$share"
            else -> "${home.trimEnd('/')}/$share"
        }
        return StoragePaths.normalize(raw)
    }

    private fun disconnectQuietly() {
        drainIdleReaders()
        runCatching { channel?.disconnect() }
        runCatching { session?.disconnect() }
        channel = null
        session = null
    }

    /**
     * Chemin réel sur le serveur pour [path] du stockage, échappé pour jsch : il lit `*` et `?` comme des motifs (et
     * `\\` comme échappement) dans tous ses appels ; sans cela, `a?.txt` désignerait `ab.txt`.
     */
    private fun remote(path: String): String = escapeGlob(unescapedRemote(path))

    /** Le même chemin sans échappement, pour `mkdir`, le seul appel de jsch qui ne lit pas de motif. */
    private fun unescapedRemote(path: String): String {
        val p = StoragePaths.normalize(path)
        return if (p == StoragePaths.ROOT) base else if (base == "/") p else base + p
    }

    /**
     * Exécute [block] sous le verrou sur le canal principal. Si la connexion était déjà établie et qu'elle tombe en
     * route, elle est rétablie une fois et [block] rejoué seulement si [idempotent].
     */
    private suspend fun <T> op(path: String, idempotent: Boolean = true, block: (ChannelSftp) -> T): T =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val wasConnected = connected()
                val c = ensureConnected()
                try {
                    block(c)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val err = translate(e, path)
                    if (wasConnected && idempotent && err is StorageError.Unreachable && !connected()) {
                        val c2 = ensureConnected()
                        try {
                            block(c2)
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

    private fun translate(e: Exception, path: String): StorageError = when (e) {
        is StorageException -> e.error
        is SftpException -> {
            val err = SftpErrors.ofSftp(e, path)
            // jsch rend « 4 Failure » quand le canal est mort : c'est une coupure, pas une erreur du fichier.
            if (err is StorageError.Protocol && !connected()) StorageError.Unreachable(e.message) else err
        }
        else -> SftpErrors.ofSession(e, hostKeys.observed, storage.pinnedFingerprint)
    }

    // ---------------------------------------------------------------- contrat

    override suspend fun testConnection(): ConnectionInfo = op("/") { c ->
        c.stat(remote(StoragePaths.ROOT)) // le dossier de base doit exister
        ConnectionInfo(
            space = statvfs(c, remote(StoragePaths.ROOT)),
            fingerprint = hostKeys.observed,
            serverInfo = session?.serverVersion,
        )
    }

    override suspend fun stat(path: String): RemoteEntry? = op(path) { c ->
        try {
            val r = remote(path)
            val a = c.stat(r)
            lastAtime = if (a.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME != 0) r to a.aTime else null
            entryOf(StoragePaths.normalize(path), a)
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
        }
    }

    override suspend fun list(path: String): List<RemoteEntry> = op(path) { c ->
        val dir = StoragePaths.normalize(path)
        val r = remote(dir)
        val attrs = c.stat(r)
        if (!attrs.isDir) throw StorageException(StorageError.NotADirectory(dir))
        // Lire d'abord tout le dossier : jsch ne supporte pas d'autre requête pendant ls.
        val raw = ArrayList<Pair<String, SftpATTRS>>()
        c.ls(r) { e ->
            val name = e.filename
            if (name != "." && name != ".." && name.isNotEmpty() && !name.contains('/')) raw += name to e.attrs
            ChannelSftp.LsEntrySelector.CONTINUE
        }
        raw.mapNotNull { (name, attrs) ->
            val child = StoragePaths.join(dir, name)
            var a: SftpATTRS? = attrs
            if (attrs.isLink) {
                // Liens : suivis pour les fichiers, ignorés pour les dossiers (pas de boucle) et cassés.
                a = statOrNull(c, remote(child))
                if (a != null && a.isDir) a = null
            }
            a?.takeIf { it.isDir || it.isReg }?.let { entryOf(child, it) }
        }
    }

    override suspend fun openRead(path: String, offset: Long): InputStream = withContext(Dispatchers.IO) {
        require(offset >= 0)
        val p = StoragePaths.normalize(path)
        lastAtime = null
        val first = takeReader(p)
        try {
            open(first, p, offset)
        } catch (e: Exception) {
            val dead = first.channel.isClosed || !first.channel.isConnected
            // Un canal gardé a pu être fermé par le serveur entre deux fichiers : un neuf, une seule fois.
            if (!first.reused || !dead || e is StorageException) {
                val err = asReadError(e, first.channel, p)
                runCatching { first.channel.disconnect() }
                throw err
            }
            runCatching { first.channel.disconnect() }
            val fresh = takeReader(p, allowIdle = false)
            try {
                open(fresh, p, offset)
            } catch (e2: Exception) {
                val err = asReadError(e2, fresh.channel, p)
                runCatching { fresh.channel.disconnect() }
                throw err
            }
        }
    }

    /**
     * jsch relit lui-même les attributs avant d'ouvrir : pas de stat en plus ici. Ouvrir un dossier réussit sur bien des
     * serveurs, c'est la première lecture qui échoue : elle est donc faite tout de suite (c'est la première requête de
     * données, elle ne coûte rien de plus) pour que [StorageError.IsADirectory] sorte de [openRead], comme avant.
     */
    private fun open(reader: Reader, p: String, offset: Long): InputStream {
        val raw = reader.channel.get(remote(p), null, offset)
        val head = ByteArray(HEAD_BYTES)
        val n = try {
            raw.read(head, 0, head.size)
        } catch (e: Exception) {
            runCatching { raw.close() }
            throw e
        }
        return ChannelInputStream(raw, reader.channel, reader.session, p, head, n.coerceAtLeast(0), eof = n < 0)
    }

    private fun asReadError(e: Exception, ch: ChannelSftp, p: String): StorageException =
        e as? StorageException ?: StorageException(readFailure(ch, e, p), e)

    private class Reader(val channel: ChannelSftp, val session: Session, val reused: Boolean)

    /** Un canal de lecture : un libre de la session en cours si possible, sinon un neuf. */
    private suspend fun takeReader(p: String, allowIdle: Boolean = true): Reader = lock.withLock {
        val wasConnected = connected()
        try {
            ensureConnected()
            if (allowIdle) idleReader()?.let { return@withLock it }
            Reader(openChannel(), session!!, reused = false)
        } catch (e: Exception) {
            if (wasConnected && !connected()) {
                try {
                    ensureConnected()
                    Reader(openChannel(), session!!, reused = false)
                } catch (e2: Exception) {
                    throw if (e2 is StorageException) e2 else StorageException(translate(e2, p), e2)
                }
            } else {
                throw if (e is StorageException) e else StorageException(translate(e, p), e)
            }
        }
    }

    private fun idleReader(): Reader? {
        val s = session ?: return null
        synchronized(idleReaders) {
            while (idleReaders.isNotEmpty()) {
                val (owner, ch) = idleReaders.removeFirst()
                if (owner === s && s.isConnected && ch.isConnected && !ch.isClosed) return Reader(ch, owner, reused = true)
                runCatching { ch.disconnect() }
            }
        }
        return null
    }

    /** Rend un canal de lecture refermé proprement ; sinon (client fermé, session changée, trop de canaux) le ferme. */
    private fun giveBack(ch: ChannelSftp, owner: Session) {
        synchronized(idleReaders) {
            if (!closed && owner === session && owner.isConnected && ch.isConnected && !ch.isClosed &&
                idleReaders.size < MAX_IDLE_READERS
            ) {
                idleReaders.addLast(owner to ch)
                return
            }
        }
        runCatching { ch.disconnect() }
    }

    private fun drainIdleReaders() {
        val all = synchronized(idleReaders) { idleReaders.toList().also { idleReaders.clear() } }
        all.forEach { (_, ch) -> runCatching { ch.disconnect() } }
    }

    /**
     * Erreur d'ouverture d'une lecture. Un dossier n'est reconnu qu'ici, après coup (le stat préalable coûtait un
     * aller-retour par fichier) : le canal est dans un état sûr, l'échec de jsch étant synchrone.
     */
    private fun readFailure(ch: ChannelSftp, e: Exception, p: String): StorageError {
        val err = if (e is IOException) readError(e, ch) else translate(e, p)
        if (err is StorageError.NotFound || err.connectionLevel || !(e is SftpException || isStatusError(e))) return err
        val isDir = runCatching { statOrNull(ch, remote(p))?.isDir == true }.getOrDefault(false)
        return if (isDir) StorageError.IsADirectory(p) else err
    }

    private fun openChannel(): ChannelSftp {
        val s = session ?: throw StorageException(StorageError.Unreachable("session absente"))
        val c = s.openChannel("sftp") as ChannelSftp
        c.setBulkRequests(BULK_REQUESTS)
        c.connect(CONNECT_TIMEOUT_MS)
        return c
    }

    override suspend fun upload(
        path: String,
        source: InputStream,
        length: Long,
        append: Boolean,
        onProgress: (Long) -> Unit,
    ) = op(path, idempotent = false) { c ->
        val p = StoragePaths.normalize(path)
        val r = remote(p)
        val parentPath = StoragePaths.parent(p)
        lastAtime = null
        val monitor = Progress(onProgress)
        val input = SourceGuard(source)
        var retried = false
        while (true) {
            try {
                c.put(input, r, monitor, if (append) ChannelSftp.APPEND else ChannelSftp.OVERWRITE)
                break
            } catch (e: Exception) {
                // Une erreur de la source (lecture de l'autre côté) sort telle quelle ; le canal, laissé au milieu d'une
                // écriture par jsch, est refermé et sera rouvert à la prochaine opération.
                input.failure?.let { f ->
                    disconnectQuietly()
                    throw f
                }
                if (e !is SftpException) throw e
                // Rien n'a encore été lu de la source : l'échec vient de l'ouverture, on cherche pourquoi.
                if (input.consumed == 0L) {
                    val why = uploadFailure(c, p, parentPath)
                    if (why is StorageError.NotFound && why.path == parentPath && !retried && knownDirs.remove(parentPath)) {
                        // Dossier vu plus tôt puis supprimé par un autre : recréé, comme mkdirs l'aurait fait.
                        retried = true
                        forgetDirs(parentPath)
                        makeDirs(c, parentPath)
                        continue
                    }
                    if (why != null) throw StorageException(why, e)
                }
                throw StorageException(SftpErrors.ofSftp(e, p), e)
            }
        }
        monitor.flush()
    }

    /**
     * Pourquoi un envoi n'a pas pu ouvrir [p] : les mêmes erreurs que les vérifications faites autrefois avant chaque
     * envoi (cible qui est un dossier, parent absent ou qui n'est pas un dossier), ou null si rien de tel.
     */
    private fun uploadFailure(c: ChannelSftp, p: String, parentPath: String): StorageError? = try {
        val existing = lstatOrNull(c, remote(p))
        // Le dossier parent peut être un lien (dossier de base /homes → /volume1/homes sur un NAS) : on le suit.
        val parent = statOrNull(c, remote(parentPath))
        when {
            existing != null && existing.isDir -> StorageError.IsADirectory(p)
            parent == null -> StorageError.NotFound(parentPath)
            !parent.isDir -> StorageError.NotADirectory(parentPath)
            else -> null
        }
    } catch (e: Exception) {
        null
    }

    override suspend fun mkdirs(path: String) = op(path) { c ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) {
            if (!c.stat(remote(StoragePaths.ROOT)).isDir) throw StorageException(StorageError.NotADirectory(p))
            return@op
        }
        if (p in knownDirs) return@op
        makeDirs(c, p)
    }

    /**
     * Crée [p] et ses parents manquants en partant du plus profond : un dossier qui existe déjà coûte une requête, au
     * lieu d'une par niveau depuis la racine. Si un serveur répond autre chose que « absent » sous un fichier, on
     * reprend la descente depuis la racine, qui nomme exactement le niveau fautif.
     */
    private fun makeDirs(c: ChannelSftp, p: String) {
        val missing = ArrayDeque<String>()
        var current = p
        var verified: String? = null // ancêtre relu à l'instant, par opposition à un dossier connu non relu
        while (current != StoragePaths.ROOT && current !in knownDirs) {
            val a = try {
                statOrNull(c, remote(current))
            } catch (e: SftpException) {
                return makeDirsFromRoot(c, p)
            }
            if (a == null) {
                missing.addFirst(current)
                current = StoragePaths.parent(current)
                continue
            }
            if (!a.isDir) throw StorageException(StorageError.NotADirectory(current))
            knownDirs += current
            verified = current
            break
        }
        // Arrêt sur un dossier connu, donc non relu : s'il a été supprimé par un autre depuis, la création échoue. On
        // l'oublie (lui et ce qu'il contient) et on reprend depuis la racine, qui recrée chaque niveau manquant.
        val trusted = current.takeIf { verified != it && it != StoragePaths.ROOT && missing.isNotEmpty() }
        try {
            for (dir in missing) mkdirOne(c, dir)
        } catch (e: StorageException) {
            if (trusted == null) throw e
            forgetDirs(trusted)
            makeDirsFromRoot(c, p)
        }
    }

    private fun makeDirsFromRoot(c: ChannelSftp, p: String) {
        var current = StoragePaths.ROOT
        for (segment in p.removePrefix("/").split('/')) {
            current = StoragePaths.join(current, segment)
            val a = statOrNull(c, remote(current))
            when {
                a == null -> mkdirOne(c, current)
                !a.isDir -> throw StorageException(StorageError.NotADirectory(current))
                else -> knownDirs += current
            }
        }
    }

    private fun mkdirOne(c: ChannelSftp, dir: String) {
        try {
            c.mkdir(unescapedRemote(dir))
        } catch (e: SftpException) {
            // Créé entre-temps par quelqu'un d'autre : bien.
            val again = statOrNull(c, remote(dir))
            if (again == null || !again.isDir) {
                throw StorageException(SftpErrors.ofSftp(e, dir, targetExists = again != null), e)
            }
        }
        knownDirs += dir
    }

    /** Oublie [p] et tout ce qu'il contient parmi les dossiers connus. */
    private fun forgetDirs(p: String) {
        val prefix = if (p == StoragePaths.ROOT) "/" else "$p/"
        knownDirs.removeIf { it == p || it.startsWith(prefix) }
    }

    override suspend fun delete(path: String) = op(path) { c ->
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        val r = remote(p)
        lastAtime = null
        forgetDirs(p)
        val a = lstatOrNull(c, r) ?: return@op
        try {
            if (a.isDir) c.rmdir(r) else c.rm(r) // un lien symbolique est supprimé lui-même, jamais sa cible
        } catch (e: SftpException) {
            if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) return@op
            if (a.isDir && e.id != ChannelSftp.SSH_FX_PERMISSION_DENIED) {
                val notEmpty = runCatching { c.ls(r).any { it.filename != "." && it.filename != ".." } }.getOrDefault(false)
                if (notEmpty) throw StorageException(StorageError.DirectoryNotEmpty(p), e)
            }
            throw StorageException(SftpErrors.ofSftp(e, p), e)
        }
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) = op(from, idempotent = false) { c ->
        val f = StoragePaths.normalize(from)
        val t = StoragePaths.normalize(to)
        if (f == t) return@op
        lastAtime = null
        forgetDirs(f)
        // jsch utilise posix-rename quand le serveur l'offre, qui écrase sans prévenir : on vérifie avant.
        if (lstatOrNull(c, remote(t)) != null) {
            // Source absente : l'erreur la plus juste, comme avant.
            lstatOrNull(c, remote(f)) ?: throw StorageException(StorageError.NotFound(f))
            throw StorageException(
                if (replace) StorageError.Unsupported("SFTP : remplacement atomique") else StorageError.AlreadyExists(t),
            )
        }
        try {
            c.rename(remote(f), remote(t))
        } catch (e: SftpException) {
            // Source et parent de la cible ne sont vérifiés qu'en cas d'échec, pour nommer la bonne erreur.
            val why = runCatching {
                val parentPath = StoragePaths.parent(t)
                if (lstatOrNull(c, remote(f)) == null) return@runCatching StorageError.NotFound(f)
                val parent = statOrNull(c, remote(parentPath))
                when {
                    parent == null -> StorageError.NotFound(parentPath)
                    !parent.isDir -> StorageError.NotADirectory(parentPath)
                    else -> null
                }
            }.getOrNull()
            if (why != null) throw StorageException(why, e)
            val exists = runCatching { lstatOrNull(c, remote(t)) != null }.getOrDefault(false)
            throw StorageException(SftpErrors.ofSftp(e, if (exists) t else f, targetExists = exists), e)
        }
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = op(path) { c ->
        val p = StoragePaths.normalize(path)
        val r = remote(p)
        try {
            // Secondes non signées sur 32 bits : valable jusqu'en 2106.
            val mtime = (modifiedAt / 1000L).toInt()
            val known = lastAtime?.takeIf { it.first == r }
            if (known != null) {
                // Comme setMtime de jsch (date d'accès gardée, seules les dates envoyées), sans relire le fichier : le
                // moteur vient d'en faire le stat.
                c.setStat(r, SftpATTRS().apply { setACMODTIME(known.second, mtime) })
            } else {
                c.setMtime(r, mtime)
            }
            true
        } catch (e: SftpException) {
            when (e.id) {
                ChannelSftp.SSH_FX_NO_SUCH_FILE -> throw StorageException(StorageError.NotFound(p), e)
                ChannelSftp.SSH_FX_OP_UNSUPPORTED, ChannelSftp.SSH_FX_PERMISSION_DENIED -> false
                else -> throw StorageException(SftpErrors.ofSftp(e, p), e)
            }
        }
    }

    override suspend fun space(path: String): SpaceInfo? = op(path) { c -> statvfs(c, remote(path)) }

    override fun close() {
        synchronized(idleReaders) { closed = true }
        disconnectQuietly()
    }

    // ---------------------------------------------------------------- outils

    private fun statvfs(c: ChannelSftp, remotePath: String): SpaceInfo? {
        if (c.getExtension("statvfs@openssh.com") == null) return null
        return try {
            val v = c.statVFS(remotePath)
            val frag = v.fragmentSize.takeIf { it > 0 } ?: v.blockSize
            val free = v.availBlocks * frag
            val total = (v.blocks * frag).takeIf { it > 0 }
            SpaceInfo(freeBytes = free, totalBytes = total)
        } catch (e: SftpException) {
            null
        }
    }

    private fun statOrNull(c: ChannelSftp, r: String): SftpATTRS? = try {
        c.stat(r)
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    private fun lstatOrNull(c: ChannelSftp, r: String): SftpATTRS? = try {
        c.lstat(r)
    } catch (e: SftpException) {
        if (e.id == ChannelSftp.SSH_FX_NO_SUCH_FILE) null else throw e
    }

    private fun entryOf(path: String, a: SftpATTRS): RemoteEntry {
        val mtime = a.mTime.toLong() and 0xFFFF_FFFFL
        return RemoteEntry(
            path = path,
            isDirectory = a.isDir,
            size = if (a.isDir) 0 else a.size.coerceAtLeast(0),
            modifiedAt = if (a.flags and SftpATTRS.SSH_FILEXFER_ATTR_ACMODTIME != 0) mtime * 1000L else null,
        )
    }

    /** Cumule les octets envoyés et les signale au moins toutes les 256 Kio. */
    private class Progress(private val onProgress: (Long) -> Unit) : SftpProgressMonitor {
        private var total = 0L
        private var reported = 0L
        override fun init(op: Int, src: String?, dest: String?, max: Long) {}
        override fun count(count: Long): Boolean {
            total += count
            if (total - reported >= PROGRESS_STEP) {
                reported = total
                onProgress(total)
            }
            return true
        }
        override fun end() {}
        fun flush() {
            if (total != reported || total == 0L) onProgress(total)
            reported = total
        }
    }

    /** Source d'un envoi : jamais fermée (contrat de [upload]) ; garde l'exception qu'elle a levée. */
    private class SourceGuard(input: InputStream) : FilterInputStream(input) {
        var failure: Exception? = null
            private set
        /** Octets déjà lus (0 : jsch n'a pas encore commencé à écrire). */
        var consumed = 0L
            private set
        override fun read(): Int = guard { super.read().also { if (it >= 0) consumed++ } }
        override fun read(b: ByteArray, off: Int, len: Int): Int =
            guard { super.read(b, off, len).also { if (it > 0) consumed += it } }
        override fun close() {}
        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: Exception) {
            failure = e
            throw e
        }
    }

    /** Erreur d'un flux de lecture. */
    private fun readError(e: IOException, ch: ChannelSftp): StorageError =
        SftpErrors.networkError(e) ?: if (ch.isClosed || session?.isConnected != true) {
            StorageError.Unreachable(e.message)
        } else {
            StorageError.Io(e.message)
        }

    /** Réponse d'erreur du serveur, lue en entier par jsch (qui a refermé le fichier) : le canal peut encore servir. */
    private fun isStatusError(e: Exception) =
        e is IOException && (e.cause is SftpException || e.message?.startsWith("SFTP status error") == true)

    /**
     * Flux de lecture sur son propre canal ; erreurs traduites. Commence par les [headLen] octets déjà lus par
     * [open]. Le fermer ferme le fichier sur le serveur (jsch lit d'abord les réponses encore attendues) ; le canal est
     * alors rendu pour le fichier suivant, ou fermé s'il a connu la moindre erreur.
     */
    private inner class ChannelInputStream(
        input: InputStream,
        private val ch: ChannelSftp,
        private val owner: Session,
        private val path: String,
        private val head: ByteArray,
        private val headLen: Int,
        private var eof: Boolean,
    ) : FilterInputStream(input) {
        private var done = false
        private var healthy = true
        private var headPos = 0

        override fun read(): Int {
            val one = ByteArray(1)
            while (true) {
                val n = read(one, 0, 1)
                if (n < 0) return -1
                if (n == 1) return one[0].toInt() and 0xFF
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (headPos < headLen) {
                val n = minOf(len, headLen - headPos)
                System.arraycopy(head, headPos, b, off, n)
                headPos += n
                return n
            }
            if (eof) return -1
            return guard { super.read(b, off, len) }
        }

        override fun skip(n: Long): Long {
            if (n <= 0) return 0
            if (headPos < headLen) {
                val k = minOf(n, (headLen - headPos).toLong()).toInt()
                headPos += k
                return k.toLong()
            }
            if (eof) return 0
            return guard { super.skip(n) }
        }

        override fun available(): Int = if (headPos < headLen) headLen - headPos else if (eof) 0 else guard { super.available() }

        override fun markSupported() = false

        override fun close() {
            if (done) return
            done = true
            val clean = runCatching { super.close() }.isSuccess
            if (clean && healthy) giveBack(ch, owner) else runCatching { ch.disconnect() }
        }

        private inline fun <T> guard(block: () -> T): T = try {
            block()
        } catch (e: StorageException) {
            healthy = false
            throw e
        } catch (e: IOException) {
            healthy = false
            throw StorageException(readError(e, ch), e)
        }
    }

    /** Répond au keyboard-interactive avec le mot de passe ; refuse toute autre question (pas d'interface ici). */
    private class PasswordUserInfo(private val pwd: String) : UserInfo, UIKeyboardInteractive {
        override fun getPassphrase(): String? = null
        override fun getPassword(): String = pwd
        override fun promptPassword(message: String?) = true
        override fun promptPassphrase(message: String?) = false
        override fun promptYesNo(message: String?) = false
        override fun showMessage(message: String?) {}
        override fun promptKeyboardInteractive(
            destination: String?, name: String?, instruction: String?, prompt: Array<out String>?, echo: BooleanArray?,
        ): Array<String>? {
            val p = prompt ?: return null
            if (p.size != 1) return null
            return arrayOf(pwd)
        }
    }

    internal companion object {
        /** Échappe les caractères que jsch traite comme motif (`*`, `?`) ou comme échappement (`\\`). */
        fun escapeGlob(path: String): String = buildString(path.length) {
            for (ch in path) {
                if (ch == '\\' || ch == '*' || ch == '?') append('\\')
                append(ch)
            }
        }

        const val DEFAULT_PORT = 22
        const val CONNECT_TIMEOUT_MS = 30_000
        const val KEEPALIVE_MS = 30_000
        const val PROGRESS_STEP = 256L * 1024

        /**
         * Requêtes en vol par canal (lecture et écriture de 32 Kio chacune). 64 × 32 Kio = 2 Mio, la fenêtre locale de
         * jsch : au-delà, plus rien ne bouge (mesuré : 128 n'apporte rien de plus que 64).
         */
        const val BULK_REQUESTS = 64

        /** Canaux de lecture gardés ouverts entre deux fichiers (2 Mio de tampon chacun). */
        const val MAX_IDLE_READERS = 2

        /** Taille de la première lecture faite à l'ouverture (une réponse de jsch fait au plus 32 Kio). */
        const val HEAD_BYTES = 32 * 1024
    }
}
