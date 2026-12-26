package com.allsync.storage.crypt

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.storage.contract.StorageClientContract
import com.allsync.storage.ftp.FtpStorageClient
import com.allsync.storage.ftp.TestFtpServer
import com.allsync.storage.local.LocalStorageClient
import com.allsync.storage.webdav.WebDavStorageClient
import com.allsync.storage.webdav.WsgiDavServer
import com.allsync.testing.MemoryStorage
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.BeforeClass
import org.junit.Test

private val KEYS = CryptKeys.derive("un mot de passe".toCharArray())

private fun hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Le contrat commun des clients, à travers le chiffrement, sur un vrai dossier. */
class CryptLocalContractTest : StorageClientContract() {
    private val dir = Files.createTempDirectory("allsync-crypt").toFile()
    override val unicodeNames = true // les noms écrits sur le disque sont en ASCII

    override fun newClient(): StorageClient = CryptStorageClient(LocalStorageClient(dir) { true }, "/", KEYS)

    override fun cleanup() {
        dir.deleteRecursively()
    }
}

/** Le même contrat sur FTP : un seul canal, l'en-tête puis la suite d'un fichier se lisent en deux transferts. */
class CryptFtpContractTest : StorageClientContract() {
    private val server = TestFtpServer()
    override val unicodeNames = true

    override fun newClient(): StorageClient = CryptStorageClient(
        FtpStorageClient(
            Storage(id = 1, type = StorageType.FTP, name = "t", host = "127.0.0.1", port = server.port, username = TestFtpServer.USER, auth = StorageAuth.Password),
            StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray()),
        ),
        "/", KEYS,
    )

    override fun cleanup() = server.close()
}

/** Le même contrat sur WebDAV (Content-Length et Range calculés sur les tailles chiffrées). */
class CryptWebDavContractTest : StorageClientContract() {
    private lateinit var server: WsgiDavServer
    override val unicodeNames = true

    override fun newClient(): StorageClient {
        server = WsgiDavServer("/dav", digest = true)
        val storage = Storage(id = 3, type = StorageType.WEBDAV, name = "t", host = "127.0.0.1", port = server.port, username = WsgiDavServer.USER, share = "/dav", auth = StorageAuth.Password)
        return CryptStorageClient(WebDavStorageClient(storage, StorageSecret.Password(WsgiDavServer.PASSWORD.toCharArray())), "/", KEYS)
    }

    override fun cleanup() = server.close()

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsServer() = WsgiDavServer.assumeInstalled()
    }
}

/** Ce que le chiffrement ajoute au contrat : rien en clair, rien d'inconnu pris pour absent, dossiers refusés. */
class CryptStorageClientTest {
    private val storage = MemoryStorage(StorageCapabilities(caseInsensitive = false, forbiddenNameChars = "\\:*?\"<>|", mangledNames = true, resumeWrite = true)).apply {
        dirs += "/Backup"
    }
    private val client = CryptStorageClient(storage.client(), "/Backup", KEYS)

    private fun put(path: String, content: ByteArray) = runBlocking { client.upload(path, ByteArrayInputStream(content), content.size.toLong()) }

    private fun error(block: suspend () -> Unit): StorageError = try {
        runBlocking { block() }
        fail("aucune erreur")
        throw AssertionError()
    } catch (e: StorageException) {
        e.error
    }

    @Test
    fun `rien n'est ecrit en clair, ni nom ni contenu`(): Unit = runBlocking {
        client.mkdirs("/Backup/Vacances/Été")
        put("/Backup/Vacances/Été/plage.jpg", "contenu secret".toByteArray())
        client.rename("/Backup/Vacances/Été/plage.jpg", "/Backup/Vacances/mer.jpg")
        val name = Regex("[0-9a-v]{26,}")
        for (path in storage.dirs.filter { it != "/" && it != "/Backup" } + storage.files.keys) {
            assertTrue(path, path.removePrefix("/Backup/").split('/').all { name.matches(it) })
        }
        assertFalse("secret" in storage.files.values.single().bytes.decodeToString())
        assertEquals(listOf("/Backup/Vacances/mer.jpg", "/Backup/Vacances/Été"), client.list("/Backup/Vacances").map { it.path }.sorted())
    }

    @Test
    fun `capacites - les noms interdits ne comptent plus, la longueur si, pas de reprise d'envoi`() {
        val caps = client.capabilities
        assertEquals("", caps.forbiddenNameChars)
        assertFalse(caps.mangledNames)
        assertFalse(caps.caseInsensitive)
        assertFalse(caps.resumeWrite)
        assertEquals(143, caps.maxNameBytes)
    }

    @Test
    fun `lecture a partir de n'importe quel decalage`(): Unit = runBlocking {
        val data = ByteArray(200_000) { (it * 31 % 251).toByte() }
        put("/Backup/gros.bin", data)
        for (offset in listOf(0, 1, 65_535, 65_536, 65_537, 131_072, 199_999)) {
            assertArrayEquals(
                data.copyOfRange(offset, data.size), client.openRead("/Backup/gros.bin", offset.toLong()).use { it.readBytes() },
            )
        }
    }

    @Test
    fun `dossier vide, absent, ou avec des fichiers chiffres - accepte`(): Unit = runBlocking {
        client.checkFolder()
        CryptStorageClient(storage.client(), "/Absent", KEYS).checkFolder()
        storage.write("/Backup/.DS_Store", "x")
        client.checkFolder()
        put("/Backup/a.txt", ByteArray(3))
        storage.write("/Backup/en clair.txt", "x")
        client.checkFolder()
    }

    @Test
    fun `racine d'un partage vide, avec les dossiers du serveur - acceptee`(): Unit = runBlocking {
        for (name in listOf("\$RECYCLE.BIN", "System Volume Information", "@Recycle", "@Recently-Snapshot")) storage.dirs += "/Backup/$name"
        client.checkFolder()
        assertNull(client.holdsReadableNames())
        put("/Backup/a.txt", ByteArray(3))
        assertEquals(true, client.holdsReadableNames())
    }

    @Test
    fun `dossier chiffre reconnu sans mot de passe - meme avec tout dans des sous-dossiers, jamais sur les seuls noms`(): Unit = runBlocking {
        suspend fun found() = CryptStorageClient.holdsEncryptedFiles(storage.client(), "/Backup")
        assertFalse(found())
        assertFalse(CryptStorageClient.holdsEncryptedFiles(storage.client(), "/Absent"))
        client.mkdirs("/Backup/vide")
        assertFalse(found())
        client.mkdirs("/Backup/2026/Été")
        put("/Backup/2026/Été/a.jpg", ByteArray(0))
        storage.write("/Backup/.DS_Store", "x")
        assertTrue(found())
        storage.write("/Backup/en clair.txt", "x")
        assertFalse(found())
        storage.files.clear()
        storage.write("/Backup/0123456789abcdef0123456789abcdef", "une photo nommée par son empreinte")
        assertFalse(found())
        storage.write("/Backup/0123456789abcdef0123456789abcdef", "court")
        assertFalse(found())
    }

    @Test
    fun `fichiers en clair seulement, ou autre mot de passe - refuse`(): Unit = runBlocking {
        storage.write("/Backup/en clair.txt", "x")
        assertEquals(StorageError.EncryptedFolderUnreadable("/Backup"), error { client.checkFolder() })
        storage.files.clear()
        repeat(300) { put("/Backup/IMG_$it.jpg", ByteArray(1)) }
        val other = CryptStorageClient(storage.client(), "/Backup", CryptKeys.derive("un autre".toCharArray()))
        assertEquals(StorageError.EncryptedFolderUnreadable("/Backup"), error { other.checkFolder() })
        assertTrue(other.list("/Backup").all { it.skipped == SkippedEntry.UndecodableName })
    }

    @Test
    fun `nom illisible - signale comme inconnu, sans prendre la place du fichier du meme nom`(): Unit = runBlocking {
        put("/Backup/photo.jpg", ByteArray(5))
        storage.write("/Backup/photo.jpg", "en clair")
        storage.write("/Backup/Thumbs.db", "x")
        val entries = client.list("/Backup").associateBy { it.name }
        assertEquals(RemoteEntry("/Backup/photo.jpg", false, 5, entries["photo.jpg"]!!.modifiedAt), entries["photo.jpg"])
        assertEquals(SkippedEntry.UndecodableName, entries["photo.jpg (illisible)"]!!.skipped)
        assertEquals(SkippedEntry.NotFollowed, entries["Thumbs.db"]!!.skipped)
        assertEquals(3, entries.size)
    }

    @Test
    fun `fichier coupe ou remplace par du clair - la lecture echoue au lieu de rendre moins`(): Unit = runBlocking {
        put("/Backup/a.bin", ByteArray(100_000) { 7 })
        val path = storage.files.keys.single()
        val sealed = storage.files.getValue(path).bytes
        for (bad in listOf(ByteArray(0), sealed.copyOf(20), sealed.copyOf(90_000), "du texte en clair, assez long pour un en-tête".toByteArray())) {
            storage.files[path] = MemoryStorage.File(bad, 1)
            val e = error { client.openRead("/Backup/a.bin").use { it.readBytes() } }
            assertEquals("/Backup/a.bin", (e as StorageError.Undecryptable).path)
            assertTrue(client.stat("/Backup/a.bin")!!.size < 100_000)
        }
    }

    @Test
    fun `hors du dossier du job, ou le dossier lui-meme - rien ne s'ecrit`() {
        for (path in listOf("/Autre/x.txt", "/Backup2/x.txt", "/x.txt", "/Backup", "/")) {
            assertTrue(error { client.upload(path, ByteArrayInputStream(ByteArray(1))) } is StorageError.Unsupported)
            assertTrue(error { client.delete(path) } is StorageError.Unsupported)
            assertTrue(error { client.rename("/Backup/a", path) } is StorageError.Unsupported)
        }
        assertTrue(error { client.mkdirs("/Autre") } is StorageError.Unsupported)
        assertTrue(storage.files.isEmpty())
    }

    @Test
    fun `les erreurs portent le nom en clair`(): Unit = runBlocking {
        assertEquals(StorageError.NotFound("/Backup/absent.txt"), error { client.openRead("/Backup/absent.txt") })
        put("/Backup/a", ByteArray(1))
        put("/Backup/b", ByteArray(1))
        assertEquals(StorageError.AlreadyExists("/Backup/b"), error { client.rename("/Backup/a", "/Backup/b") })
        assertNull(client.stat("/Backup/absent.txt"))
    }

    @Test
    fun `serveur qui change la casse des noms - relus quand meme`(): Unit = runBlocking {
        val upper = object : StorageClient by storage.client() {
            override val capabilities = StorageCapabilities(caseInsensitive = true)
            override suspend fun list(path: String) =
                storage.client().list(path).map { it.copy(path = "/Backup/" + it.name.uppercase()) }
        }
        put("/Backup/Photo.JPG", ByteArray(4))
        assertEquals("Photo.JPG", CryptStorageClient(upper, "/Backup", KEYS).list("/Backup").single().name)
    }
}

/** Avec le vrai rclone, dans les deux sens ; sauté s'il n'est pas installé (les valeurs fixes sont dans [CryptFormatTest]). */
class CryptRcloneInteropTest {
    private val password = "Mot de passe ☕ d'AllSync"
    private val files = mapOf(
        "vide.txt" to ByteArray(0),
        "Été 2026/photo n°1 & co.jpg" to ByteArray(65_536) { it.toByte() },
        "Été 2026/sous dossier/gros.bin" to ByteArray(300_001) { (it * 7 % 253).toByte() },
        "seize-octets.txt" to "seize".toByteArray(),
        "日本語 🎉.txt" to "émoji".toByteArray(),
        "n".repeat(143) to ByteArray(17) { 1 },
    )

    private fun withFolder(block: suspend (File, CryptStorageClient, Rclone) -> Unit) {
        val base = Files.createTempDirectory("allsync-interop").toFile()
        val folder = File(base, "Coffre").apply { mkdirs() }
        try {
            Rclone(folder, password).use { rclone ->
                CryptStorageClient(LocalStorageClient(base) { true }, "/Coffre", CryptKeys.derive(password.toCharArray())).use {
                    runBlocking { block(folder, it, rclone) }
                }
            }
        } finally {
            base.deleteRecursively()
        }
    }

    @Test
    fun `rclone lit ce qu'AllSync ecrit`() = withFolder { _, client, rclone ->
        for ((path, content) in files) {
            client.mkdirs("/Coffre/$path".substringBeforeLast('/'))
            client.upload("/Coffre/$path", ByteArrayInputStream(content), content.size.toLong())
        }
        assertEquals(files.mapValues { hex(it.value) }, rclone.hashes())
    }

    @Test
    fun `AllSync lit ce que rclone ecrit`() = withFolder { _, client, rclone ->
        for ((path, content) in files) rclone.write(path, content)
        client.checkFolder()
        val found = HashMap<String, ByteArray>()
        suspend fun walk(dir: String) {
            for (e in client.list(dir)) {
                assertNull(e.skipped)
                if (e.isDirectory) walk(e.path) else {
                    val content = client.openRead(e.path).use { it.readBytes() }
                    assertEquals(content.size.toLong(), e.size)
                    found[e.path.removePrefix("/Coffre/")] = content
                }
            }
        }
        walk("/Coffre")
        assertEquals(files.mapValues { hex(it.value) }, found.mapValues { hex(it.value) })
    }

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsRclone() = Rclone.assumeInstalled()
    }
}

/** Débit du chiffrement, imprimé dans le rapport de test (pas une vérification). */
class CryptSpeedTest {
    @Test
    fun `debit de chiffrement et de dechiffrement`() {
        val clear = ByteArray(64 shl 20)
        lateinit var sealed: ByteArray
        repeat(3) {
            var t = System.nanoTime()
            sealed = EncryptingInputStream(ByteArrayInputStream(clear), KEYS).readBytes()
            val enc = 64e9 / (System.nanoTime() - t)
            t = System.nanoTime()
            val stream = DecryptingInputStream(ByteArrayInputStream(sealed, 32, sealed.size), KEYS, sealed.copyOfRange(8, 32), 0, "/x")
            val buf = ByteArray(256 * 1024)
            while (stream.read(buf) >= 0) Unit
            println("chiffrement ${enc.toInt()} Mio/s, déchiffrement ${(64e9 / (System.nanoTime() - t)).toInt()} Mio/s")
        }
        val t = System.nanoTime()
        CryptKeys.derive("x".toCharArray())
        println("scrypt ${(System.nanoTime() - t) / 1_000_000} ms")
    }
}
