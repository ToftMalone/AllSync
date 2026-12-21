package com.allsync.storage.smb

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.net.ServerSocket
import kotlin.random.Random

/**
 * Client SMB contre un vrai serveur (Samba), à la main : pas de serveur SMB dans la JVM. Sauté sauf si
 * `ALLSYNC_SMB_HOST` (variable d'environnement) ou `-Dallsync.smb.host` est donné. Autres réglages, même forme :
 * `ALLSYNC_SMB_PORT` (445), `ALLSYNC_SMB_SHARE` (Photos), `ALLSYNC_SMB_USER`, `ALLSYNC_SMB_PASSWORD`,
 * `ALLSYNC_SMB_GUEST` (true si le partage accepte les invités), `ALLSYNC_SMB_ENCRYPTED` (true ou false : ce que le
 * serveur doit négocier, à essayer aussi avec `server smb encrypt = off`).
 *
 * Exemple (Samba dans un dossier à part, port 4450) :
 * ```
 * ALLSYNC_SMB_HOST=127.0.0.1 ALLSYNC_SMB_PORT=4450 ALLSYNC_SMB_USER=allsynctest ALLSYNC_SMB_PASSWORD=… \
 *   ./gradlew :app:testDebugUnitTest --tests 'com.allsync.storage.smb.SmbStorageClientIT'
 * ```
 * Chaque essai travaille dans un sous-dossier neuf du partage, supprimé à la fin.
 */
class SmbStorageClientIT {
    private fun setting(name: String): String? =
        System.getProperty("allsync.smb.$name") ?: System.getenv("ALLSYNC_SMB_${name.uppercase()}")

    private val host = setting("host")
    private val port = setting("port")?.toIntOrNull() ?: 445
    private val shareName = setting("share") ?: "Photos"
    private val user = setting("user")
    private val password = setting("password").orEmpty()
    private val clients = mutableListOf<SmbStorageClient>()
    private val base = "allsync-it-" + System.nanoTime()

    private fun storage(
        share: String? = "$shareName/$base",
        auth: StorageAuth = StorageAuth.Password,
        port: Int = this.port,
    ) = Storage(
        id = 3, type = StorageType.SMB, name = "NAS", host = host, port = port, username = user, share = share,
        auth = auth,
    )

    private fun client(
        storage: Storage = storage(),
        secret: StorageSecret? = StorageSecret.Password(password.toCharArray()),
    ) = SmbStorageClient(storage, secret).also { clients += it }

    private suspend fun expectError(block: suspend () -> Unit): StorageError {
        try {
            block()
        } catch (e: StorageException) {
            return e.error
        }
        fail("StorageException attendue")
        error("inaccessible")
    }

    @Before
    fun setUp() = runBlocking {
        assumeTrue("Pas de serveur SMB configuré (ALLSYNC_SMB_HOST)", host != null)
        client(storage(share = shareName)).mkdirs("/$base")
    }

    @After
    fun tearDown() = runBlocking {
        if (host == null) return@runBlocking
        val root = client(storage(share = shareName))
        suspend fun rm(path: String) {
            val e = root.stat(path) ?: return
            if (e.isDirectory) root.list(path).forEach { rm(it.path) }
            root.delete(path)
        }
        runCatching { rm("/$base") }
        clients.forEach { it.close() }
    }

    @Test
    fun `connexion, espace et dialecte`() = runBlocking {
        val info = client().testConnection()
        assertTrue(info.serverInfo.orEmpty(), info.serverInfo.orEmpty().startsWith("SMB "))
        val space = assertNotNullAndGet(info.space)
        assertTrue(space.freeBytes > 0)
        assertTrue((space.totalBytes ?: 0) >= space.freeBytes)
    }

    @Test
    fun `identification refusee, partage absent, port ferme`() = runBlocking {
        if (user != null) {
            assertEquals(
                StorageError.AuthFailed,
                expectError { client(secret = StorageSecret.Password("faux-mot-de-passe".toCharArray())).testConnection() },
            )
        }
        assertEquals(
            StorageError.ShareNotFound("PartageInexistant"),
            expectError { client(storage(share = "PartageInexistant")).testConnection() },
        )
        assertEquals(StorageError.SecretMissing, expectError { client(secret = null).testConnection() })
        val free = ServerSocket(0).use { it.localPort }
        assertTrue(expectError { client(storage(port = free)).testConnection() } is StorageError.Unreachable)
    }

    @Test
    fun `chiffrement annonce tel qu'il est negocie`() = runBlocking {
        val expected = setting("encrypted")
        assumeTrue(expected != null)
        assertEquals(expected == "true", client().testConnection().encrypted)
    }

    /** Avec `map to guest = Bad User`, le serveur répond « succès, invité » à un nom inconnu. */
    @Test
    fun `nom inconnu, jamais une session invitee`() = runBlocking {
        val e = expectError { client(storage().copy(username = "inconnu-allsync")).testConnection() }
        assertEquals(StorageError.AuthFailed, e)
    }

    @Test
    fun `invite si le partage l'accepte`() = runBlocking {
        assumeTrue(setting("guest") == "true")
        client(storage(auth = StorageAuth.None), null).testConnection()
        Unit
    }

    @Test
    fun `envoi, lecture, reprise, date`() = runBlocking {
        val c = client()
        c.mkdirs("/DCIM/Camera")
        c.mkdirs("/DCIM/Camera")
        val data = Random(1).nextBytes(3_500_000)
        val progress = mutableListOf<Long>()
        c.upload("/DCIM/Camera/.a.jpg.allsync-part", ByteArrayInputStream(data), data.size.toLong()) { progress += it }
        assertEquals(data.size.toLong(), progress.last())
        assertTrue(progress.size >= 2)
        val e = c.stat("/DCIM/Camera/.a.jpg.allsync-part")!!
        assertEquals(data.size.toLong(), e.size)
        assertFalse(e.isDirectory)

        val back = withContext(Dispatchers.IO) { c.openRead("/DCIM/Camera/.a.jpg.allsync-part").use { it.readBytes() } }
        assertArrayEquals(data, back)
        val tail = withContext(Dispatchers.IO) { c.openRead("/DCIM/Camera/.a.jpg.allsync-part", 3_000_000).use { it.readBytes() } }
        assertArrayEquals(data.copyOfRange(3_000_000, data.size), tail)

        c.upload("/DCIM/Camera/b", ByteArrayInputStream(data.copyOfRange(0, 1000)))
        c.upload("/DCIM/Camera/b", ByteArrayInputStream(data.copyOfRange(1000, 5000)), append = true)
        assertArrayEquals(
            data.copyOfRange(0, 5000),
            withContext(Dispatchers.IO) { c.openRead("/DCIM/Camera/b").use { it.readBytes() } },
        )
        c.upload("/DCIM/Camera/b", ByteArrayInputStream(byteArrayOf(7)))
        assertEquals(1L, c.stat("/DCIM/Camera/b")!!.size)

        val t = 1_600_000_000_000L
        assertTrue(c.setModified("/DCIM/Camera/b", t))
        val m = c.stat("/DCIM/Camera/b")!!.modifiedAt!!
        assertTrue("$m", kotlin.math.abs(m - t) <= c.capabilities.mtimeToleranceMs)
        // Les dossiers aussi.
        assertTrue(c.setModified("/DCIM", t))
    }

    @Test
    fun `gros fichier en plusieurs blocs en vol, reprise, et source interrompue`() = runBlocking {
        val c = client()
        val data = Random(3).nextBytes(9 * 1024 * 1024 + 123)
        c.upload("/gros", ByteArrayInputStream(data), data.size.toLong())
        assertEquals(data.size.toLong(), c.stat("/gros")!!.size)
        assertArrayEquals(data, withContext(Dispatchers.IO) { c.openRead("/gros").use { it.readBytes() } })
        val from = 5L * 1024 * 1024 + 7
        assertArrayEquals(
            data.copyOfRange(from.toInt(), data.size),
            withContext(Dispatchers.IO) { c.openRead("/gros", from).use { it.readBytes() } },
        )

        // Source coupée en route (arrêt, réseau du téléphone…) : le temporaire est un préfixe exact, d'un seul tenant.
        val cut = 6 * 1024 * 1024 + 5
        val failing = object : java.io.InputStream() {
            private val inner = ByteArrayInputStream(data, 0, cut)
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = inner.read(b, off, len)
                if (n < 0) throw java.io.IOException("source coupée")
                return n
            }
        }
        val e = runCatching { c.upload("/part", failing, data.size.toLong()) }.exceptionOrNull()
        assertNotNull(e)
        val written = c.stat("/part")!!.size
        assertTrue("$written", written in 0..cut.toLong())
        assertArrayEquals(
            data.copyOf(written.toInt()),
            withContext(Dispatchers.IO) { c.openRead("/part").use { it.readBytes() } },
        )
        // Reprise en ajout depuis la taille relue, comme le moteur.
        c.upload("/part", ByteArrayInputStream(data, written.toInt(), data.size - written.toInt()), append = true)
        assertArrayEquals(data, withContext(Dispatchers.IO) { c.openRead("/part").use { it.readBytes() } })

        // Flux fermé avant la fin, lectures d'avance en vol : le client reste utilisable.
        withContext(Dispatchers.IO) { c.openRead("/gros").use { it.read(ByteArray(1000)) } }
        assertEquals(data.size.toLong(), c.stat("/gros")!!.size)
    }

    @Test
    fun `liste et erreurs de chemin`() = runBlocking {
        val c = client()
        c.mkdirs("/d/sous")
        c.upload("/d/f.txt", ByteArrayInputStream("abc".toByteArray()))
        val list = c.list("/d").sortedBy { it.path }
        assertEquals(listOf("/d/f.txt", "/d/sous"), list.map { it.path })
        assertEquals(3L, list[0].size)
        assertNotNull(list[0].modifiedAt)
        assertTrue(list[1].isDirectory)
        assertEquals(listOf("/d"), c.list("/").map { it.path })
        assertNull(c.stat("/absent"))
        assertNull(c.stat("/absent/sous/x"))
        assertTrue(c.stat("/")!!.isDirectory)
        assertEquals(StorageError.NotFound("/absent"), expectError { c.list("/absent") })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.list("/d/f.txt") })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.mkdirs("/d/f.txt/x") })
        assertEquals(StorageError.NotFound("/nulle"), expectError { c.upload("/nulle/f", ByteArrayInputStream(byteArrayOf(1))) })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.upload("/d/f.txt/g", ByteArrayInputStream(byteArrayOf(1))) })
        assertEquals(StorageError.NotADirectory("/d/f.txt"), expectError { c.mkdirs("/d/f.txt") })
        c.mkdirs("/p/q/r/s")
        assertTrue(c.stat("/p/q/r/s")!!.isDirectory)
        c.mkdirs("/p/q/r/s/t")
        assertTrue(c.stat("/p/q/r/s/t")!!.isDirectory)
        assertTrue(expectError { c.openRead("/absent") } is StorageError.NotFound)
        assertEquals(StorageError.IsADirectory("/d"), expectError { c.openRead("/d") })
        assertEquals(StorageError.IsADirectory("/d"), expectError { c.upload("/d", ByteArrayInputStream(byteArrayOf(1))) })
        // Insensible à la casse.
        assertNotNull(c.stat("/D/F.TXT"))
    }

    @Test
    fun `renommer - jamais d'ecrasement sans replace, remplacement atomique avec`() = runBlocking {
        val c = client()
        c.upload("/a", ByteArrayInputStream("A".toByteArray()))
        c.upload("/b", ByteArrayInputStream("B".toByteArray()))
        c.mkdirs("/dir")
        assertEquals(StorageError.AlreadyExists("/b"), expectError { c.rename("/a", "/b") })
        assertEquals("B", read(c, "/b"))
        assertEquals(StorageError.NotFound("/absent"), expectError { c.rename("/absent", "/c") })
        assertEquals(StorageError.NotFound("/nulle"), expectError { c.rename("/a", "/nulle/c") })
        assertEquals(StorageError.NotADirectory("/b"), expectError { c.rename("/a", "/b/c") })
        assertEquals(StorageError.IsADirectory("/dir"), expectError { c.rename("/a", "/dir", replace = true) })
        assertEquals(StorageError.AlreadyExists("/b"), expectError { c.rename("/dir", "/b", replace = true) })
        assertEquals(StorageError.AlreadyExists("/dir"), expectError { c.rename("/a", "/dir") })
        assertEquals(StorageError.NotFound("/absent"), expectError { c.rename("/absent", "/b", replace = true) })

        c.rename("/a", "/b", replace = true)
        assertNull(c.stat("/a"))
        assertEquals("A", read(c, "/b"))

        c.rename("/b", "/dir/c")
        assertEquals("A", read(c, "/dir/c"))
        c.rename("/dir", "/dir2")
        assertNotNull(c.stat("/dir2/c"))
        // Changement de casse seulement.
        c.rename("/dir2/c", "/dir2/C")
        assertEquals(listOf("C"), c.list("/dir2").map { it.name })
    }

    @Test
    fun `supprimer`() = runBlocking {
        val c = client()
        c.mkdirs("/plein/x")
        c.mkdirs("/vide")
        c.upload("/f", ByteArrayInputStream(byteArrayOf(1)))
        c.delete("/f")
        assertNull(c.stat("/f"))
        c.delete("/vide")
        assertNull(c.stat("/vide"))
        c.delete("/absent")
        assertEquals(StorageError.DirectoryNotEmpty("/plein"), expectError { c.delete("/plein") })
        assertNotNull(c.stat("/plein/x"))
        assertTrue(expectError { c.delete("/") } is StorageError.AccessDenied)
    }

    @Test
    fun `lecture en cours et autres operations en parallele, puis close`() = runBlocking {
        val c = client()
        val data = Random(2).nextBytes(2_000_000)
        c.upload("/gros", ByteArrayInputStream(data))
        withContext(Dispatchers.IO) {
            c.openRead("/gros").use { input ->
                val head = ByteArray(1000)
                var n = 0
                while (n < head.size) n += input.read(head, n, head.size - n)
                assertEquals(2_000_000L, c.stat("/gros")!!.size)
                c.mkdirs("/x")
                assertArrayEquals(data, head + input.readBytes())
            }
        }
        c.close()
        c.close()
        assertTrue(expectError { c.stat("/") } is StorageError.Io)
    }

    private suspend fun read(c: SmbStorageClient, path: String) =
        withContext(Dispatchers.IO) { c.openRead(path).use { String(it.readBytes()) } }

    private fun <T : Any> assertNotNullAndGet(v: T?): T {
        assertNotNull(v)
        return v!!
    }
}
