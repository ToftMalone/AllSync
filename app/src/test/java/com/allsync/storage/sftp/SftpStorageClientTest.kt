package com.allsync.storage.sftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageError.KeyUnusable.Reason
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.jcraft.jsch.JSch
import com.jcraft.jsch.KeyPair
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.config.keys.PublicKeyEntry
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.auth.pubkey.PublickeyAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.ServerSocket
import java.util.Collections
import kotlin.random.Random

/** Client SFTP contre un serveur Apache MINA SSHD embarqué (dossier temporaire comme racine). */
class SftpStorageClientTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var server: SshServer
    private lateinit var root: File
    private lateinit var hostFingerprint: String
    private val authorizedKeys = Collections.synchronizedList(mutableListOf<String>())
    private val clients = mutableListOf<SftpStorageClient>()

    @Before
    fun start() {
        root = tmp.newFolder("root")
        server = SshServer.setUpDefaultServer().apply {
            port = 0
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider(tmp.root.toPath().resolve("hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == USER && p == PASSWORD }
            publickeyAuthenticator = PublickeyAuthenticator { u, key, _ ->
                u == USER && PublicKeyEntry.toString(key).substringAfter(' ').substringBefore(' ') in authorizedKeys
            }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(root.toPath())
        }
        server.start()
        val hostKey = server.keyPairProvider.loadKeys(null).first().public
        hostFingerprint = KeyUtils.getFingerPrint(BuiltinDigests.sha256, hostKey)
    }

    @After
    fun stop() {
        clients.forEach { it.close() }
        server.stop(true)
    }

    private fun storage(
        pinned: String? = hostFingerprint,
        port: Int = server.port,
        auth: StorageAuth = StorageAuth.Password,
        share: String? = null,
    ) = Storage(
        id = 7, type = StorageType.SFTP, name = "NAS", host = "127.0.0.1", port = port, username = USER,
        auth = auth, pinnedFingerprint = pinned, share = share,
    )

    private fun client(
        storage: Storage = storage(),
        secret: StorageSecret? = StorageSecret.Password(PASSWORD.toCharArray()),
    ) = SftpStorageClient(storage, secret).also { clients += it }

    private suspend fun expectError(block: suspend () -> Unit): StorageError {
        try {
            block()
        } catch (e: StorageException) {
            return e.error
        }
        fail("StorageException attendue")
        error("inaccessible")
    }

    private fun bytes(n: Int) = Random(n).nextBytes(n)

    // ------------------------------------------------------------ empreinte et identification

    @Test
    fun `premier contact sans empreinte epinglee - FingerprintUnknown avec celle du serveur`() = runBlocking {
        val err = expectError { client(storage(pinned = null)).testConnection() }
        assertEquals(StorageError.FingerprintUnknown(hostFingerprint), err)
        assertTrue(hostFingerprint.startsWith("SHA256:"))
    }

    @Test
    fun `empreinte acceptee - connexion, espace et banniere`() = runBlocking {
        val info = client().testConnection()
        assertEquals(hostFingerprint, info.fingerprint)
        assertTrue(info.serverInfo.orEmpty().startsWith("SSH-2.0"))
        // MINA n'offre pas statvfs@openssh.com : pas d'espace connu, sans erreur.
        info.space?.let { assertTrue(it.freeBytes >= 0) }
        assertEquals(info.space, client().space("/"))
    }

    @Test
    fun `empreinte epinglee saisie sans prefixe ni padding - acceptee`() = runBlocking {
        val loose = hostFingerprint.removePrefix("SHA256:") + "="
        client(storage(pinned = loose)).testConnection()
        Unit
    }

    @Test
    fun `empreinte changee - FingerprintChanged et aucune operation`() = runBlocking {
        val other = "SHA256:" + "A".repeat(43)
        val c = client(storage(pinned = other))
        val err = expectError { c.stat("/") }
        assertEquals(StorageError.FingerprintChanged(other, hostFingerprint), err)
        assertTrue(err.connectionLevel)
    }

    @Test
    fun `mauvais mot de passe - AuthFailed`() = runBlocking {
        val err = expectError { client(secret = StorageSecret.Password("faux".toCharArray())).testConnection() }
        assertEquals(StorageError.AuthFailed, err)
    }

    @Test
    fun `secret absent - SecretMissing`() = runBlocking {
        assertEquals(StorageError.SecretMissing, expectError { client(secret = null).testConnection() })
    }

    @Test
    fun `port ferme - Unreachable`() = runBlocking {
        val free = ServerSocket(0).use { it.localPort }
        val err = expectError { client(storage(port = free)).testConnection() }
        assertTrue("$err", err is StorageError.Unreachable)
        assertTrue(err.transient)
    }

    @Test
    fun `cle privee RSA avec phrase secrete`() = runBlocking {
        val jsch = JSch()
        val kp = KeyPair.genKeyPair(jsch, KeyPair.RSA, 2048)
        authorizedKeys += java.util.Base64.getEncoder().encodeToString(kp.publicKeyBlob)
        val pem = ByteArrayOutputStream().also { kp.writePrivateKey(it, "phrase".toByteArray()) }.toByteArray()
        val st = storage(auth = StorageAuth.SshKey)
        client(st, StorageSecret.SshKey(pem, "phrase".toCharArray())).testConnection()
        val err = expectError { client(st, StorageSecret.SshKey(pem, "autre".toCharArray())).testConnection() }
        assertEquals(StorageError.KeyUnusable(Reason.PassphraseWrong), err)
        val missing = expectError { client(st, StorageSecret.SshKey(pem)).testConnection() }
        assertEquals(StorageError.KeyUnusable(Reason.PassphraseMissing), missing)
    }

    /** Mal déchiffrée, une clé peut annoncer une longueur énorme : jsch manque alors de mémoire (une phrase sur mille). */
    @Test
    fun `mauvaise phrase secrete qui fait manquer de memoire - dite comme les autres`() = runBlocking {
        val kp = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val pem = ByteArrayOutputStream().also { kp.writePrivateKey(it, "phrase".toByteArray()) }.toByteArray()
        val wrong = (0 until 50_000).map { "autre$it" }.first {
            try {
                JSch().addIdentity("essai", pem.copyOf(), null, it.toByteArray())
                false
            } catch (_: Exception) {
                false
            } catch (_: OutOfMemoryError) {
                true
            }
        }
        val err = expectError { client(storage(auth = StorageAuth.SshKey), StorageSecret.SshKey(pem, wrong.toCharArray())).testConnection() }
        assertEquals(StorageError.KeyUnusable(Reason.PassphraseWrong), err)
    }

    @Test
    fun `fichier qui n'est pas une cle privee`() = runBlocking {
        val kp = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val pub = ByteArrayOutputStream().also { kp.writePublicKey(it, "moi@pc") }.toByteArray()
        for (file in listOf(pub, "du texte".toByteArray(), Random(1).nextBytes(300))) {
            val err = expectError { client(storage(auth = StorageAuth.SshKey), StorageSecret.SshKey(file)).testConnection() }
            assertEquals(StorageError.KeyUnusable(Reason.NotAPrivateKey), err)
        }
    }

    @Test
    fun `cle privee Ed25519 sans phrase secrete`() = runBlocking {
        val kp = KeyUtils.generateKeyPair("ssh-ed25519", 256)
        authorizedKeys += PublicKeyEntry.toString(kp.public).substringAfter(' ').substringBefore(' ')
        val pem = ByteArrayOutputStream().also {
            org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(kp, "test", null, it)
        }.toByteArray()
        client(storage(auth = StorageAuth.SshKey), StorageSecret.SshKey(pem)).testConnection()
        Unit
    }

    @Test
    fun `cle non autorisee - AuthFailed`() = runBlocking {
        val kp = KeyPair.genKeyPair(JSch(), KeyPair.RSA, 2048)
        val pem = ByteArrayOutputStream().also { kp.writePrivateKey(it) }.toByteArray()
        val err = expectError { client(storage(auth = StorageAuth.SshKey), StorageSecret.SshKey(pem)).testConnection() }
        assertEquals(StorageError.AuthFailed, err)
    }

    // ------------------------------------------------------------ opérations

    @Test
    fun `envoi, lecture, reprise et date`() = runBlocking {
        val c = client()
        c.mkdirs("/Photos/2024/Mai")
        assertTrue(File(root, "Photos/2024/Mai").isDirectory)
        c.mkdirs("/Photos/2024/Mai") // déjà là : sans effet

        val data = bytes(700_000)
        val progress = mutableListOf<Long>()
        c.upload("/Photos/2024/Mai/a.jpg", ByteArrayInputStream(data), data.size.toLong()) { progress += it }
        assertArrayEquals(data, File(root, "Photos/2024/Mai/a.jpg").readBytes())
        assertEquals(data.size.toLong(), progress.last())
        assertTrue(progress.size >= 2)

        val e = c.stat("/Photos/2024/Mai/a.jpg")!!
        assertFalse(e.isDirectory)
        assertEquals(data.size.toLong(), e.size)
        assertNotNull(e.modifiedAt)

        val t = 1_600_000_000_123L
        assertTrue(c.setModified("/Photos/2024/Mai/a.jpg", t))
        assertEquals(1_600_000_000_000L, c.stat("/Photos/2024/Mai/a.jpg")!!.modifiedAt)
        assertEquals(1_600_000_000_000L, File(root, "Photos/2024/Mai/a.jpg").lastModified())

        val all = withContext(Dispatchers.IO) { c.openRead("/Photos/2024/Mai/a.jpg").use { it.readBytes() } }
        assertArrayEquals(data, all)
        val tail = withContext(Dispatchers.IO) { c.openRead("/Photos/2024/Mai/a.jpg", 500_000).use { it.readBytes() } }
        assertArrayEquals(data.copyOfRange(500_000, data.size), tail)

        // Reprise d'un envoi : ajout à la fin.
        val part = File(root, "Photos/2024/Mai/.b.jpg.allsync-part")
        c.upload("/Photos/2024/Mai/.b.jpg.allsync-part", ByteArrayInputStream(data.copyOfRange(0, 100_000)))
        c.upload("/Photos/2024/Mai/.b.jpg.allsync-part", ByteArrayInputStream(data.copyOfRange(100_000, data.size)), append = true)
        assertArrayEquals(data, part.readBytes())

        // Envoi sans append : remplace.
        c.upload("/Photos/2024/Mai/.b.jpg.allsync-part", ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(1, 2, 3), part.readBytes())
    }

    @Test
    fun `liste, stat et erreurs de chemin`() = runBlocking {
        File(root, "d/sous").mkdirs()
        File(root, "d/f.txt").writeText("x")
        val c = client()
        val list = c.list("/d").sortedBy { it.path }
        assertEquals(listOf("/d/f.txt", "/d/sous"), list.map { it.path })
        assertEquals(listOf(false, true), list.map { it.isDirectory })
        assertEquals(1L, list[0].size)
        assertEquals(listOf("/d"), c.list("/").map { it.path })

        assertNull(c.stat("/absent"))
        assertTrue(c.stat("/")!!.isDirectory)
        assertEquals(StorageError.NotFound("/absent"), expectError { c.list("/absent") })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.list("/d/f.txt") })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.mkdirs("/d/f.txt/x") })
        assertEquals(StorageError.NotFound("/nulle/part"), expectError {
            c.upload("/nulle/part/f", ByteArrayInputStream(byteArrayOf(1)))
        })
        assertTrue(expectError { c.openRead("/absent") } is StorageError.NotFound)
        assertEquals(StorageError.IsADirectory("/d"), expectError { c.openRead("/d") })
        assertEquals(StorageError.NotFound("/absent"), expectError { c.setModified("/absent", 0) })
    }

    @Test
    fun `liens symboliques - fichier suivi, dossier non suivi`() = runBlocking {
        File(root, "vrai").mkdirs()
        File(root, "vrai/f.txt").writeText("abc")
        File(root, "liens").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(root, "liens/f-lien.txt").toPath(), File(root, "vrai/f.txt").toPath())
        java.nio.file.Files.createSymbolicLink(File(root, "liens/boucle").toPath(), File(root, "liens").toPath())
        java.nio.file.Files.createSymbolicLink(File(root, "liens/casse").toPath(), File(root, "rien").toPath())
        val list = client().list("/liens").filter { it.skipped == null }
        assertEquals(listOf("/liens/f-lien.txt"), list.map { it.path })
        assertEquals(3L, list.single().size)
    }

    @Test
    fun `renommer sans jamais ecraser`() = runBlocking {
        File(root, "a.txt").writeText("A")
        File(root, "b.txt").writeText("B")
        File(root, "dir").mkdirs()
        val c = client()
        assertEquals(StorageError.AlreadyExists("/b.txt"), expectError { c.rename("/a.txt", "/b.txt") })
        assertEquals("B", File(root, "b.txt").readText())
        assertTrue(expectError { c.rename("/a.txt", "/b.txt", replace = true) } is StorageError.Unsupported)
        assertEquals("B", File(root, "b.txt").readText())
        assertEquals(StorageError.NotFound("/absent"), expectError { c.rename("/absent", "/c.txt") })
        assertEquals(StorageError.NotFound("/nulle"), expectError { c.rename("/a.txt", "/nulle/c.txt") })

        c.rename("/a.txt", "/dir/c.txt")
        assertFalse(File(root, "a.txt").exists())
        assertEquals("A", File(root, "dir/c.txt").readText())
        c.rename("/dir", "/dir2")
        assertTrue(File(root, "dir2/c.txt").exists())
    }

    @Test
    fun `supprimer - fichier, dossier vide, refus du dossier plein, absent sans erreur`() = runBlocking {
        File(root, "plein/x").mkdirs()
        File(root, "vide").mkdirs()
        File(root, "f").writeText("f")
        val c = client()
        c.delete("/f")
        assertFalse(File(root, "f").exists())
        c.delete("/vide")
        assertFalse(File(root, "vide").exists())
        c.delete("/absent")
        assertEquals(StorageError.DirectoryNotEmpty("/plein"), expectError { c.delete("/plein") })
        assertTrue(File(root, "plein/x").isDirectory)
        assertTrue(expectError { c.delete("/") } is StorageError.AccessDenied)
    }

    @Test
    fun `supprimer un lien de dossier ne touche pas sa cible`() = runBlocking {
        File(root, "cible/x").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(root, "lien").toPath(), File(root, "cible").toPath())
        client().delete("/lien")
        assertFalse(File(root, "lien").exists())
        assertTrue(File(root, "cible/x").isDirectory)
    }

    @Test
    fun `dossier de base dans share`() = runBlocking {
        File(root, "base/sous").mkdirs()
        val c = client(storage(share = "/base"))
        assertEquals(listOf("/sous"), c.list("/").map { it.path })
        c.upload("/sous/f", ByteArrayInputStream(byteArrayOf(9)))
        assertTrue(File(root, "base/sous/f").exists())
    }

    @Test
    fun `noms avec etoile, point d'interrogation et barre oblique inverse - jamais un autre fichier`() = runBlocking {
        File(root, "ab.txt").writeText("PRECIEUX")
        File(root, "xy.jpg").writeText("XY")
        val c = client()
        assertNull(c.stat("/a?.txt"))
        c.upload("/a?.txt", ByteArrayInputStream("NEUF".toByteArray()))
        assertEquals("PRECIEUX", File(root, "ab.txt").readText())
        assertEquals("NEUF", File(root, "a?.txt").readText())
        assertEquals(4L, c.stat("/a?.txt")!!.size)
        c.upload("/x*.jpg", ByteArrayInputStream("ETOILE".toByteArray()))
        assertEquals(6L, c.stat("/x*.jpg")!!.size)
        c.upload("/q\\w.txt", ByteArrayInputStream("BS".toByteArray()))
        assertEquals("BS", File(root, "q\\w.txt").readText())
        assertEquals(setOf("/a?.txt", "/ab.txt", "/x*.jpg", "/xy.jpg", "/q\\w.txt"), c.list("/").map { it.path }.toSet())
        c.mkdirs("/d?")
        c.upload("/d?/inner.txt", ByteArrayInputStream("I".toByteArray()))
        assertEquals(listOf("/d?/inner.txt"), c.list("/d?").map { it.path })
        assertTrue(c.setModified("/a?.txt", 1_700_000_000_000))
        c.rename("/a?.txt", "/a*?.txt")
        assertEquals("PRECIEUX", File(root, "ab.txt").readText())
        assertEquals("NEUF", c.openRead("/a*?.txt").use { it.readBytes().decodeToString() })
        c.delete("/a*?.txt")
        c.delete("/x*.jpg")
        assertTrue(File(root, "ab.txt").exists())
        assertTrue(File(root, "xy.jpg").exists())
        assertFalse(File(root, "a*?.txt").exists())
    }

    @Test
    fun `dossier de base qui est un lien symbolique - envoi possible`() = runBlocking {
        File(root, "reel").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(root, "lnk").toPath(), File(root, "reel").toPath())
        val c = client(storage(share = "lnk"))
        c.upload("/a.txt", ByteArrayInputStream("A".toByteArray()))
        assertEquals("A", File(root, "reel/a.txt").readText())
    }

    @Test
    fun `connexion coupee - retablie une fois`() = runBlocking {
        File(root, "f").writeText("f")
        val c = client()
        assertNotNull(c.stat("/f"))
        server.activeSessions.forEach { it.close(true) }
        Thread.sleep(200)
        assertNotNull(c.stat("/f"))
        assertEquals(1, c.list("/").size)
    }

    @Test
    fun `lecture en cours et autres operations en parallele`() = runBlocking {
        val data = bytes(2_000_000)
        File(root, "gros").writeBytes(data)
        val c = client()
        withContext(Dispatchers.IO) {
            c.openRead("/gros").use { input ->
                val head = ByteArray(1000)
                var n = 0
                while (n < head.size) n += input.read(head, n, head.size - n)
                // Pendant la lecture, le même client répond à d'autres demandes.
                assertEquals(2_000_000L, c.stat("/gros")!!.size)
                c.mkdirs("/x")
                val rest = input.readBytes()
                assertArrayEquals(data, head + rest)
            }
        }
    }

    @Test
    fun `close idempotent puis refus`() = runBlocking {
        val c = client()
        c.testConnection()
        c.close()
        c.close()
        assertTrue(expectError { c.stat("/") } is StorageError.Io)
    }

    @Test
    fun `capacites SFTP`() {
        val cap = client().capabilities
        assertEquals(1_000L, cap.mtimeToleranceMs)
        assertTrue(cap.setModified && cap.resumeRead && cap.resumeWrite)
        assertFalse(cap.caseInsensitive)
        assertFalse(cap.atomicReplace)
    }

    private companion object {
        const val USER = "thomas"
        const val PASSWORD = "s3cret!"
    }
}
