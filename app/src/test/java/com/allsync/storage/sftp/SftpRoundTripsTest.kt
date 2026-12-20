package com.allsync.storage.sftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.session.ServerSession
import org.apache.sshd.sftp.server.SftpEventListener
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Nombre de requêtes SFTP et de canaux par fichier (débit sur Wi-Fi : chaque requête attend sa réponse). Les seuils
 * sont ceux du client actuel ; avant l'optimisation, la même suite coûtait plus du double.
 */
class SftpRoundTripsTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: SshServer
    private lateinit var root: File
    private val requests = AtomicInteger()
    private val nonReads = AtomicInteger()
    private val channels = AtomicInteger()
    private val clients = mutableListOf<SftpStorageClient>()

    @Before
    fun start() {
        root = tmp.newFolder("root")
        val counter = object : SftpEventListener {
            override fun received(session: ServerSession, type: Int, id: Int) {
                requests.incrementAndGet()
                if (type != SSH_FXP_READ) nonReads.incrementAndGet()
            }
            override fun initialized(session: ServerSession, version: Int) {
                channels.incrementAndGet()
            }
        }
        server = SshServer.setUpDefaultServer().apply {
            port = 0
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider(tmp.root.toPath().resolve("hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "u" && p == "p" }
            subsystemFactories = listOf(SftpSubsystemFactory().apply { addSftpEventListener(counter) })
            fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        }
        server.start()
    }

    @After
    fun stop() {
        clients.forEach { it.close() }
        server.stop(true)
    }

    private fun client(): SftpStorageClient {
        val key = server.keyPairProvider.loadKeys(null).first().public
        val storage = Storage(
            id = 1, type = StorageType.SFTP, name = "NAS", host = "127.0.0.1", port = server.port, username = "u",
            auth = StorageAuth.Password, pinnedFingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, key),
        )
        return SftpStorageClient(storage, StorageSecret.Password("p".toCharArray())).also { clients += it }
    }

    private companion object {
        const val SSH_FXP_READ = 5
    }

    @Test
    fun `envoi d'un fichier comme le moteur - peu de requetes, dossiers connus non relus`() = runBlocking {
        val c = client()
        c.testConnection()
        File(root, "Photos/2024/Mai").mkdirs()
        c.mkdirs("/Photos/2024/Mai")
        val perFile = (1..5).map { i ->
            val before = requests.get()
            // Suite de copyFile pour un nouveau fichier : stat final, mkdirs parent, envoi, stat temp, date, stat final,
            // renommage, stat final.
            assertEquals(null, c.stat("/Photos/2024/Mai/$i.jpg"))
            c.mkdirs("/Photos/2024/Mai")
            c.upload("/Photos/2024/Mai/.$i.jpg.allsync-part", ByteArrayInputStream(ByteArray(1000) { it.toByte() }), 1000)
            assertEquals(1000L, c.stat("/Photos/2024/Mai/.$i.jpg.allsync-part")!!.size)
            assertTrue(c.setModified("/Photos/2024/Mai/.$i.jpg.allsync-part", 1_600_000_000_000))
            assertEquals(null, c.stat("/Photos/2024/Mai/$i.jpg"))
            c.rename("/Photos/2024/Mai/.$i.jpg.allsync-part", "/Photos/2024/Mai/$i.jpg")
            assertEquals(1_600_000_000_000L, c.stat("/Photos/2024/Mai/$i.jpg")!!.modifiedAt)
            requests.get() - before
        }
        // stat, (mkdirs : 0), OPEN + WRITE + CLOSE, stat, SETSTAT, stat, LSTAT + RENAME, stat = 10 (19 avant).
        assertTrue("requêtes par fichier : $perFile", perFile.all { it <= 10 })
        assertEquals(1_600_000_000_000L, File(root, "Photos/2024/Mai/3.jpg").lastModified())
    }

    @Test
    fun `lectures successives - un canal reutilise, pas un par fichier`() = runBlocking {
        val data = Random(1).nextBytes(300_000)
        (1..6).forEach { File(root, "f$it").writeBytes(data) }
        val c = client()
        c.testConnection()
        val channelsBefore = channels.get()
        val before = nonReads.get()
        withContext(Dispatchers.IO) {
            (1..6).forEach { i -> assertArrayEquals(data, c.openRead("/f$i").use { it.readBytes() }) }
            // Lecture abandonnée au milieu : le canal reste utilisable pour la suivante.
            c.openRead("/f1").use { it.read(ByteArray(10)) }
            assertArrayEquals(data, c.openRead("/f2", 0).use { it.readBytes() })
        }
        assertEquals(1, channels.get() - channelsBefore)
        // Par fichier : STAT (celui de jsch) + OPEN + CLOSE, plus les lectures ; avant : INIT d'un canal neuf et un STAT
        // de plus.
        assertEquals(1 + 8 * 3, nonReads.get() - before) // INIT du seul canal ouvert
    }

    @Test
    fun `dossier connu supprime par un autre - recree a l'envoi`() = runBlocking {
        val c = client()
        c.mkdirs("/a/b")
        File(root, "a/b").delete()
        c.mkdirs("/a/b") // connu : sans requête
        c.upload("/a/b/f", ByteArrayInputStream(byteArrayOf(1, 2)))
        assertArrayEquals(byteArrayOf(1, 2), File(root, "a/b/f").readBytes())
    }

    @Test
    fun `ancetre connu supprime par un autre - toute la branche recreee`() = runBlocking {
        val c = client()
        c.mkdirs("/A/B")
        File(root, "A").deleteRecursively()
        // L'envoi recrée /A puis /A/B, au lieu de s'arrêter sur /A, connu mais disparu.
        c.upload("/A/B/x", ByteArrayInputStream(byteArrayOf(3)))
        assertArrayEquals(byteArrayOf(3), File(root, "A/B/x").readBytes())
        File(root, "A").deleteRecursively()
        // Même chose pour un sous-dossier neuf sous l'ancêtre disparu.
        c.mkdirs("/A/B/C")
        assertTrue(File(root, "A/B/C").isDirectory)
        c.upload("/A/B/C/y", ByteArrayInputStream(byteArrayOf(4)))
        assertArrayEquals(byteArrayOf(4), File(root, "A/B/C/y").readBytes())
    }

    @Test
    fun `dossier supprime par le client puis recree`() = runBlocking {
        val c = client()
        c.mkdirs("/x/y")
        c.delete("/x/y")
        c.mkdirs("/x/y")
        assertTrue(File(root, "x/y").isDirectory)
        c.rename("/x", "/z")
        c.mkdirs("/x/y")
        assertTrue(File(root, "x/y").isDirectory)
        try {
            c.upload("/absent/f", ByteArrayInputStream(byteArrayOf(1)))
            throw AssertionError("StorageException attendue")
        } catch (e: StorageException) {
            assertEquals(StorageError.NotFound("/absent"), e.error)
        }
    }
}
