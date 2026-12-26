package com.allsync.storage.contract

import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit

/**
 * Le contrat de [StorageClient] (docs/spec/etape2.md §4.1), éprouvé de la même façon sur chaque protocole : une
 * sous-classe fournit un client neuf sur un stockage vide ([newClient]). Réutilisable par les autres lots.
 */
abstract class StorageClientContract {
    protected lateinit var client: StorageClient

    /** Un client sur un stockage vide (appelé avant chaque test). */
    protected abstract fun newClient(): StorageClient

    /** Un autre client du même stockage que [client] ; null si le moteur n'en ouvre jamais plusieurs (FTP). */
    protected open fun anotherClient(): StorageClient? = null

    /**
     * Noms accentués : le disque de la JVM de test ne les écrit correctement qu'avec `sun.jnu.encoding` = UTF-8 (sur
     * Android, toujours). Sinon on se rabat sur de l'ASCII avec espaces et signes.
     */
    protected open val unicodeNames: Boolean = System.getProperty("sun.jnu.encoding").equals("UTF-8", ignoreCase = true)
    private val accentDir get() = if (unicodeNames) "/Été 2026" else "/Ete 2026"
    private val photoName get() = if (unicodeNames) "photo n°1 & co.jpg" else "photo n#1 & co.jpg"

    /** Vrai si ce serveur de test applique forcément [StorageClient.setModified]. */
    protected open val setModifiedMustWork: Boolean get() = client.capabilities.setModified

    /** Nettoyage du serveur après chaque test. */
    protected open fun cleanup() {}

    @Before
    fun openClient() {
        client = newClient()
    }

    @After
    fun closeClient() {
        client.close()
        client.close() // idempotent
        cleanup()
    }

    protected fun put(path: String, content: String) = runBlocking {
        val bytes = content.toByteArray()
        client.upload(path, ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    protected fun read(path: String, offset: Long = 0): String = runBlocking {
        client.openRead(path, offset).use { it.readBytes().decodeToString() }
    }

    protected inline fun <reified E : StorageError> expect(block: () -> Unit): E {
        try {
            block()
        } catch (e: StorageException) {
            if (e.error is E) return e.error as E
            fail("Attendu ${E::class.simpleName}, reçu ${e.error}")
        }
        fail("Attendu ${E::class.simpleName}, aucune erreur")
        throw AssertionError()
    }

    /** Ce que font les copies simultanées du moteur : chacune son client, les mêmes dossiers à créer. */
    @Test
    fun severalClientsAtOnce(): Unit = runBlocking {
        val clients = listOf(client) + List(2) { anotherClient() ?: return@runBlocking }
        fun bytes(i: Int, n: Int) = ByteArray(300_000 + n) { (it * 7 + i * 31 + n).toByte() }
        try {
            clients.map { launch(Dispatchers.IO) { it.testConnection() } }.joinAll()
            repeat(6) { n ->
                val dir = "/commun/$n/sous"
                val ready = CyclicBarrier(clients.size)
                clients.mapIndexed { i, c ->
                    launch(Dispatchers.IO) {
                        ready.await(20, TimeUnit.SECONDS)
                        c.mkdirs(dir)
                        c.upload("$dir/.f$i.part", ByteArrayInputStream(bytes(i, n)), bytes(i, n).size.toLong())
                        if (c.capabilities.setModified) c.setModified("$dir/.f$i.part", 1_700_000_000_000 + i * 60_000)
                        c.rename("$dir/.f$i.part", "$dir/f$i.bin")
                        assertTrue(c.openRead("$dir/f$i.bin").use { it.readBytes() }.contentEquals(bytes(i, n)))
                    }
                }.joinAll()
                assertEquals(clients.indices.map { "f$it.bin" }, client.list(dir).map { it.name }.sorted())
            }
        } finally {
            clients.drop(1).forEach { it.close() }
        }
    }

    @Test
    fun connectsAndStatsRoot(): Unit = runBlocking {
        client.testConnection()
        val root = client.stat("/")
        assertNotNull(root)
        assertTrue(root!!.isDirectory)
    }

    @Test
    fun writesReadsAndStatsAFile(): Unit = runBlocking {
        client.mkdirs("$accentDir/sous dossier")
        client.mkdirs("$accentDir/sous dossier") // sans effet s'il existe
        var progress = 0L
        val bytes = ByteArray(700_000) { (it % 251).toByte() }
        client.upload("$accentDir/sous dossier/$photoName", ByteArrayInputStream(bytes), bytes.size.toLong()) { progress = it }
        assertEquals(bytes.size.toLong(), progress)
        val e = client.stat("$accentDir/sous dossier/$photoName")!!
        assertFalse(e.isDirectory)
        assertEquals(bytes.size.toLong(), e.size)
        assertEquals(photoName, e.name)
        assertNotNull(e.modifiedAt)
        val back = client.openRead("$accentDir/sous dossier/$photoName").use { it.readBytes() }
        assertTrue(bytes.contentEquals(back))
        if (client.capabilities.resumeRead) {
            val tail = client.openRead("$accentDir/sous dossier/$photoName", 699_990).use { it.readBytes() }
            assertTrue(bytes.copyOfRange(699_990, 700_000).contentEquals(tail))
        }
    }

    @Test
    fun overwritesWithUploadAndAppends(): Unit = runBlocking {
        put("/a.txt", "ancien contenu long")
        put("/a.txt", "neuf")
        assertEquals("neuf", read("/a.txt"))
        if (client.capabilities.resumeWrite) {
            client.upload("/a.txt", ByteArrayInputStream(" et suite".toByteArray()), append = true)
            assertEquals("neuf et suite", read("/a.txt"))
        } else {
            expect<StorageError.Unsupported> {
                runBlocking { client.upload("/a.txt", ByteArrayInputStream("x".toByteArray()), append = true) }
            }
            assertEquals("neuf", read("/a.txt"))
        }
    }

    @Test
    fun listsDirectChildrenIncludingHiddenFiles(): Unit = runBlocking {
        client.mkdirs("/d/sub")
        put("/d/f1.txt", "1")
        put("/d/.photo.jpg.allsync-part", "temp")
        put("/d/sub/deep.txt", "x")
        val children = client.list("/d").associateBy { it.name }
        assertEquals(setOf("sub", "f1.txt", ".photo.jpg.allsync-part"), children.keys)
        assertTrue(children.getValue("sub").isDirectory)
        assertEquals("/d/f1.txt", children.getValue("f1.txt").path)
        assertEquals(1L, children.getValue("f1.txt").size)
        assertTrue(client.list("/").any { it.path == "/d" && it.isDirectory })
        assertEquals(emptyList<Any>(), client.list("/d/sub").filter { it.isDirectory })
    }

    @Test
    fun missingThingsAreReported(): Unit = runBlocking {
        assertNull(client.stat("/absent.txt"))
        assertNull(client.stat("/absent/plus/loin.txt"))
        expect<StorageError.NotFound> { runBlocking { client.list("/absent") } }
        expect<StorageError.NotFound> { runBlocking { client.openRead("/absent.txt").close() } }
        expect<StorageError.NotFound> { runBlocking { client.upload("/absent/x.txt", ByteArrayInputStream(ByteArray(1))) } }
        put("/fichier.txt", "x")
        expect<StorageError.NotADirectory> { runBlocking { client.list("/fichier.txt") } }
        expect<StorageError.NotADirectory> { runBlocking { client.mkdirs("/fichier.txt/sous") } }
    }

    @Test
    fun renameNeverOverwritesSilently(): Unit = runBlocking {
        put("/.b.txt.allsync-part", "nouveau")
        put("/b.txt", "ancien")
        expect<StorageError.AlreadyExists> { runBlocking { client.rename("/.b.txt.allsync-part", "/b.txt") } }
        assertEquals("ancien", read("/b.txt"))
        assertEquals("nouveau", read("/.b.txt.allsync-part"))
        if (client.capabilities.atomicReplace) {
            client.rename("/.b.txt.allsync-part", "/b.txt", replace = true)
            assertEquals("nouveau", read("/b.txt"))
            assertNull(client.stat("/.b.txt.allsync-part"))
        } else {
            expect<StorageError.Unsupported> { runBlocking { client.rename("/.b.txt.allsync-part", "/b.txt", replace = true) } }
            assertEquals("ancien", read("/b.txt"))
        }
        put("/c.txt", "c")
        client.mkdirs("/versions")
        client.rename("/c.txt", "/versions/c.1.txt")
        assertNull(client.stat("/c.txt"))
        assertEquals("c", read("/versions/c.1.txt"))
        expect<StorageError.NotFound> { runBlocking { client.rename("/absent.txt", "/z.txt") } }
    }

    @Test
    fun renameReplaceNeverRemovesADirectory(): Unit = runBlocking {
        if (!client.capabilities.atomicReplace) return@runBlocking
        client.mkdirs("/dossier")
        put("/dossier/precieux.txt", "garde-moi")
        put("/f.txt", "f")
        try {
            client.rename("/f.txt", "/dossier", replace = true)
            fail("Un dossier ne doit jamais être remplacé")
        } catch (_: StorageException) {
        }
        assertEquals("garde-moi", read("/dossier/precieux.txt"))
    }

    @Test
    fun renamesDirectories(): Unit = runBlocking {
        client.mkdirs("/old/inner")
        put("/old/inner/x.txt", "x")
        client.rename("/old", "/new")
        assertNull(client.stat("/old"))
        assertEquals("x", read("/new/inner/x.txt"))
    }

    @Test
    fun deleteIsNeverRecursive(): Unit = runBlocking {
        client.mkdirs("/del/sub")
        put("/del/sub/keep.txt", "k")
        expect<StorageError.DirectoryNotEmpty> { runBlocking { client.delete("/del/sub") } }
        assertEquals("k", read("/del/sub/keep.txt"))
        client.delete("/del/sub/keep.txt")
        assertNull(client.stat("/del/sub/keep.txt"))
        client.delete("/del/sub/keep.txt") // déjà absent : sans effet
        client.delete("/del/sub")
        assertNull(client.stat("/del/sub"))
        assertNotNull(client.stat("/del"))
    }

    @Test
    fun setsModificationTime(): Unit = runBlocking {
        put("/m.txt", "m")
        val target = 1_700_000_000_000L // 14/11/2023
        val ok = client.setModified("/m.txt", target)
        if (setModifiedMustWork) assertTrue("setModified a échoué", ok)
        if (ok) {
            val got = client.stat("/m.txt")!!.modifiedAt!!
            assertTrue("$got ≠ $target", kotlin.math.abs(got - target) <= client.capabilities.mtimeToleranceMs)
            val listed = client.list("/").first { it.name == "m.txt" }.modifiedAt!!
            assertTrue(kotlin.math.abs(listed - target) <= client.capabilities.mtimeToleranceMs)
        }
        expect<StorageError.NotFound> { runBlocking { client.setModified("/absent.txt", target) } }
    }

    @Test
    fun partialReadThenOtherOperationsStillWork(): Unit = runBlocking {
        val bytes = ByteArray(2_000_000) { 7 }
        client.upload("/big.bin", ByteArrayInputStream(bytes), bytes.size.toLong())
        client.openRead("/big.bin").use { it.read(ByteArray(1000)) } // abandon en cours de route
        put("/after.txt", "ok")
        assertEquals("ok", read("/after.txt"))
        assertEquals(2_000_000L, client.stat("/big.bin")!!.size)
    }

    @Test
    fun sourceErrorDuringUploadIsPropagated(): Unit = runBlocking {
        val failing = object : java.io.InputStream() {
            var n = 0
            override fun read(): Int = if (n++ < 10) 1 else throw StorageException(StorageError.Unreachable("source coupée"))
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (n > 300_000) throw StorageException(StorageError.Unreachable("source coupée"))
                val k = minOf(len, 100_000); n += k; b.fill(1, off, off + k); return k
            }
        }
        val e = expect<StorageError.Unreachable> { runBlocking { client.upload("/.cut.allsync-part", failing) } }
        assertEquals("source coupée", e.detail)
        // Le client reste utilisable (reconnexion si besoin).
        put("/after-cut.txt", "ok")
        assertEquals("ok", read("/after-cut.txt"))
    }
}
