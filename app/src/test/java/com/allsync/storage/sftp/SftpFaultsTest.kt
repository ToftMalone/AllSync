package com.allsync.storage.sftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.HostConnect
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.common.util.buffer.Buffer
import org.apache.sshd.common.util.buffer.ByteArrayBuffer
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.keyboard.InteractiveChallenge
import org.apache.sshd.server.auth.keyboard.KeyboardInteractiveAuthenticator
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.common.extensions.openssh.AbstractOpenSSHExtensionParser.OpenSSHExtension
import org.apache.sshd.sftp.server.FileHandle
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystem
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** Serveur SFTP qui refuse, se fige ou répond de travers : le client ne doit ni mentir, ni rester bloqué. */
class SftpFaultsTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: SshServer
    private lateinit var root: File
    private val clients = mutableListOf<SftpStorageClient>()
    private val logins = AtomicInteger()
    private val answers = java.util.Collections.synchronizedList(mutableListOf<String>())

    /** Les écritures à partir de cet octet sont refusées (SSH_FX_FAILURE). */
    @Volatile private var refuseWritesFrom = Long.MAX_VALUE

    /** Type de requête SFTP qui fige le processus SFTP (sshd, lui, continue de répondre), 0 : aucun. */
    @Volatile private var hangOn = 0
    private val release = CountDownLatch(1)

    /** Espace libre annoncé par statvfs, null : extension absente. */
    @Volatile private var freeBytes: Long? = null

    @Before
    fun start() {
        root = tmp.newFolder("root")
        val faults = object : SftpEventListener {
            override fun received(session: ServerSession, type: Int, id: Int) {
                if (type == hangOn) release.await()
            }
            override fun writing(
                session: ServerSession?, remoteHandle: String?, localHandle: FileHandle?, offset: Long, data: ByteArray?,
                dataOffset: Int, dataLen: Int,
            ) {
                if (offset + dataLen > refuseWritesFrom) throw IOException("Failure")
            }
        }
        val factory = object : SftpSubsystemFactory() {
            override fun createSubsystem(channel: ChannelSession): Command =
                StatVfsSubsystem(channel, this).also { sub ->
                    registeredListeners.forEach(sub::addSftpEventListener)
                }
        }
        factory.addSftpEventListener(faults)
        server = SshServer.setUpDefaultServer().apply {
            port = 0
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider(tmp.root.toPath().resolve("hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { _, p, _ -> logins.incrementAndGet(); p == "p" }
            subsystemFactories = listOf(factory)
            fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        }
        server.start()
    }

    private inner class StatVfsSubsystem(channel: ChannelSession, f: SftpSubsystemFactory) : SftpSubsystem(channel, f) {
        override fun resolveOpenSSHExtensions(session: ServerSession?): List<OpenSSHExtension> =
            if (freeBytes == null) emptyList() else listOf(OpenSSHExtension(STATVFS, "2"))

        override fun executeExtendedCommand(buffer: Buffer, id: Int, extension: String) {
            if (extension != STATVFS) return super.executeExtendedCommand(buffer, id, extension)
            val reply = prepareReply(ByteArrayBuffer())
            reply.putByte(201.toByte()) // SSH_FXP_EXTENDED_REPLY
            reply.putInt(id.toLong())
            // bsize, frsize, blocks, bfree, bavail, files, ffree, favail, fsid, flag, namemax
            val free = freeBytes!! / 1024
            for (v in listOf(1024L, 1024L, 1_000_000L, free, free, 1000L, 1000L, 1000L, 1L, 0L, 255L)) reply.putLong(v)
            send(reply)
        }
    }

    @After
    fun stop() {
        release.countDown()
        clients.forEach { it.close() }
        server.stop(true)
    }

    private fun client(password: String = "p", host: String = "127.0.0.1"): SftpStorageClient {
        val key = server.keyPairProvider.loadKeys(null).first().public
        val storage = Storage(
            id = 1, type = StorageType.SFTP, name = "NAS", host = host, port = server.port, username = "u",
            auth = StorageAuth.Password, pinnedFingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, key),
        )
        return SftpStorageClient(storage, StorageSecret.Password(password.toCharArray())).also { clients += it }
    }

    private suspend fun expectError(block: suspend () -> Unit): StorageError {
        try {
            block()
        } catch (e: StorageException) {
            return e.error
        }
        fail("StorageException attendue")
        error("inaccessible")
    }

    @Test
    fun `ecriture refusee en plein envoi - les reponses suivantes restent les bonnes`() = runBlocking {
        (1..70).forEach { File(root, "f$it").writeBytes(ByteArray(it)) }
        val c = client()
        refuseWritesFrom = 1L shl 20
        val err = expectError { c.upload("/gros", ByteArrayInputStream(ByteArray(6 shl 20)), 6L shl 20) }
        assertTrue("$err", err is StorageError.Protocol) // pas Unreachable : la synchro continue avec le fichier suivant
        refuseWritesFrom = Long.MAX_VALUE
        c.mkdirs("/neuf")
        assertTrue(File(root, "neuf").isDirectory)
        (1..70).forEach { assertEquals(it.toLong(), c.stat("/f$it")!!.size) }
        assertNull(c.stat("/absent"))
        assertEquals(StorageError.AlreadyExists("/f2"), expectError { c.rename("/f1", "/f2") })
    }

    @Test
    fun `disque plein sans code du serveur - NoSpace si statvfs le confirme, sinon l'erreur d'origine`() = runBlocking {
        freeBytes = 100_000
        refuseWritesFrom = 1L shl 20
        val send = suspend { client().upload("/gros", ByteArrayInputStream(ByteArray(4 shl 20)), 4L shl 20) }
        assertEquals(StorageError.NoSpace, expectError { send() })
        freeBytes = 1L shl 29
        assertTrue(expectError { send() } is StorageError.Protocol)
        freeBytes = null
        assertTrue(expectError { send() } is StorageError.Protocol)
    }

    /** Un nom dont les adresses sont [addresses], le temps de [block]. */
    private fun named(vararg addresses: String, block: suspend () -> Unit) {
        val resolve = HostConnect.resolve
        HostConnect.resolve = { addresses.map(InetAddress::getByName) }
        try {
            runBlocking { block() }
        } finally {
            HostConnect.resolve = resolve
        }
    }

    @Test
    fun `nom a deux adresses - la deuxieme sert si la premiere refuse`() = named("127.0.0.2", "127.0.0.1") {
        client(host = "nas.test").testConnection()
    }

    @Test(timeout = 30_000)
    fun `nom a deux adresses - l'arret demande n'essaie pas la suivante`() {
        // File d'attente pleine : le noyau ne répond plus aux demandes de connexion, comme un pare-feu.
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.2")).use { deaf ->
            val fill = List(4) { Socket() }
            fill.forEach { s -> runCatching { s.connect(deaf.localSocketAddress, 200) } }
            named("127.0.0.2", "127.0.0.2", "127.0.0.2") {
                val c = SftpStorageClient(
                    Storage(
                        id = 1, type = StorageType.SFTP, name = "NAS", host = "nas.test", port = deaf.localPort, username = "u",
                        auth = StorageAuth.Password,
                    ),
                    StorageSecret.Password("p".toCharArray()),
                ).also { clients += it }
                c.stopGraceMs = 200
                val test = CoroutineScope(Dispatchers.IO).launch { c.testConnection() }
                delay(500)
                assertTrue("la connexion devrait attendre", test.isActive)
                withTimeout(5_000) { test.cancelAndJoin() }
            }
            fill.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `mauvais mot de passe - un seul essai par connexion`() = runBlocking {
        assertEquals(StorageError.AuthFailed, expectError { client("faux").testConnection() })
        assertEquals(1, logins.get())
    }

    /** Serveur qui n'offre que keyboard-interactive, avec une seule question. */
    private fun keyboardOnly(prompt: String, echo: Boolean) {
        server.userAuthFactories = listOf(org.apache.sshd.server.auth.keyboard.UserAuthKeyboardInteractiveFactory.INSTANCE)
        server.keyboardInteractiveAuthenticator = object : KeyboardInteractiveAuthenticator {
            override fun generateChallenge(s: ServerSession?, user: String?, lang: String?, sub: String?) =
                InteractiveChallenge().apply { interactionName = ""; interactionInstruction = ""; languageTag = ""; addPrompt(prompt, echo) }
            override fun authenticate(s: ServerSession?, user: String?, responses: List<String>): Boolean {
                answers += responses
                return responses == listOf("p")
            }
        }
    }

    @Test
    fun `keyboard-interactive - repond au mot de passe, une seule fois s'il est refuse`() = runBlocking {
        keyboardOnly("Mot de passe : ", echo = false)
        client().testConnection()
        assertEquals(listOf("p"), answers.toList())
        answers.clear()
        assertEquals(StorageError.AuthFailed, expectError { client("faux").testConnection() })
        assertEquals(listOf("faux"), answers.toList())
    }

    @Test
    fun `keyboard-interactive - une question affichee en clair ne recoit jamais le mot de passe`() = runBlocking {
        keyboardOnly("Verification code: ", echo = true)
        assertEquals(StorageError.AuthFailed, expectError { client().testConnection() })
        assertTrue("$answers", answers.none { it == "p" })
    }

    @Test
    fun `serveur fige - Unreachable apres le delai`() = runBlocking {
        val c = client()
        c.testConnection()
        c.serverTimeoutMs = 500
        hangOn = SSH_FXP_STAT
        withTimeout(10_000) {
            val err = expectError { c.stat("/") }
            assertTrue("$err", err is StorageError.Unreachable)
        }
        // Le serveur va mieux : le même client se reconnecte.
        hangOn = 0
        assertTrue(c.stat("/")!!.isDirectory)
    }

    @Test
    fun `serveur fige pendant une lecture - Unreachable apres le delai`() = runBlocking {
        File(root, "gros").writeBytes(ByteArray(20 shl 20))
        val c = client()
        c.serverTimeoutMs = 500
        withTimeout(10_000) {
            withContext(Dispatchers.IO) {
                val input = c.openRead("/gros")
                hangOn = SSH_FXP_READ
                val err = expectError { input.use { it.readBytes() } }
                assertTrue("$err", err is StorageError.Unreachable)
            }
        }
    }

    @Test
    fun `serveur fige - l'arret demande par l'utilisateur aboutit`() = runBlocking {
        val c = client()
        c.testConnection()
        c.stopGraceMs = 300
        hangOn = SSH_FXP_STAT
        val job = launch { c.stat("/") }
        delay(500)
        withTimeout(5_000) { job.cancelAndJoin() }
    }

    @Test
    fun `source plus lente que le delai - l'envoi n'est pas coupe`() = runBlocking {
        val c = client()
        c.serverTimeoutMs = 300
        val data = ByteArray(100_000) { it.toByte() }
        val slow = object : InputStream() {
            private val inner = ByteArrayInputStream(data)
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                Thread.sleep(700) // pause demandée, ou fichier local lent
                return inner.read(b, off, minOf(len, 50_000))
            }
        }
        c.upload("/lent", slow, data.size.toLong())
        assertArrayEquals(data, File(root, "lent").readBytes())
    }

    @Test
    fun `liens non suivis - signales, et un lien illisible ne fait pas echouer le dossier`() = runBlocking {
        File(root, "vrai").mkdirs()
        File(root, "f.txt").writeText("abc")
        fun link(name: String, target: File) = Files.createSymbolicLink(File(root, name).toPath(), target.toPath())
        link("vers-dossier", File(root, "vrai"))
        link("vers-fichier", File(root, "f.txt"))
        link("casse", File(root, "rien"))
        link("tourne-a", File(root, "tourne-b"))
        link("tourne-b", File(root, "tourne-a"))
        val list = client().list("/").associateBy { it.name }
        assertEquals(setOf("vrai", "f.txt", "vers-dossier", "vers-fichier", "casse", "tourne-a", "tourne-b"), list.keys)
        assertEquals(
            setOf("vers-dossier", "casse", "tourne-a", "tourne-b"),
            list.values.filter { it.skipped == SkippedEntry.NotFollowed }.map { it.name }.toSet(),
        )
        assertEquals(3L, list.getValue("vers-fichier").size)
    }

    @Test
    fun `nom qui n'est pas de l'UTF-8 - signale comme illisible`() = runBlocking {
        assumeTrue(System.getProperty("sun.jnu.encoding").equals("UTF-8", ignoreCase = true))
        File(root, "\uFFFDt\uFFFD.jpg").writeText("x")
        File(root, "b.jpg").writeText("x")
        val list = client().list("/")
        assertEquals(listOf("b.jpg"), list.filter { it.skipped == null }.map { it.name })
        assertEquals(SkippedEntry.UndecodableName, list.single { it.skipped != null }.skipped)
    }

    @Test
    fun `liste sans fin - refusee, et le canal reste utilisable`() = runBlocking {
        (1..30).forEach { File(root, "f$it").writeText("x") }
        val c = client()
        c.maxEntries = 10
        assertTrue(expectError { c.list("/") } is StorageError.Protocol)
        assertEquals(1L, c.stat("/f3")!!.size)
    }

    private companion object {
        const val STATVFS = "statvfs@openssh.com"
        const val SSH_FXP_READ = 5
        const val SSH_FXP_STAT = 17
    }
}
