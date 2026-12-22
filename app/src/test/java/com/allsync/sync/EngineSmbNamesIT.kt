package com.allsync.sync

import com.allsync.data.db.FileStateEntity
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageSecret
import com.allsync.storage.smb.SmbStorageClient
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test

/**
 * Le moteur contre un vrai Samba, pour les noms qu'il accepte puis montre sous un autre (« Vol. 2. » → « CSHOFG~F »).
 * Mêmes réglages que [com.allsync.storage.smb.SmbStorageClientIT] ; sauté sans eux.
 */
class EngineSmbNamesIT : EngineTestBase() {
    private fun setting(name: String): String? =
        System.getProperty("allsync.smb.$name") ?: System.getenv("ALLSYNC_SMB_${name.uppercase()}")

    private val t1 = 1_766_100_000_000L
    private val names = listOf("R.E.M./song.mp3", "Vol. 2.", "fin ", "CON", "nul.txt", "Com1.a.b/x/lpt4.jpg")
    private val base = "allsync-noms-" + System.nanoTime()
    private lateinit var nas: SmbStorageClient

    private fun client(share: String) = SmbStorageClient(
        Storage(
            id = 2, type = StorageType.SMB, name = "NAS", host = setting("host"), port = setting("port")?.toIntOrNull() ?: 445,
            username = setting("user"), share = share, auth = StorageAuth.Password,
        ),
        StorageSecret.Password(setting("password").orEmpty().toCharArray()),
    )

    @Before
    fun connect() {
        assumeTrue("Pas de serveur SMB configuré (ALLSYNC_SMB_HOST)", setting("host") != null)
        val share = setting("share") ?: "Photos"
        runBlocking { client(share).use { it.mkdirs("/$base/Backup") } }
        nas = client("$share/$base")
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient =
                if (storage.id == 1L) src.client() else client("$share/$base")
        }, { now }, listOf(0L, 0L))
    }

    @After
    fun clean() {
        if (!::nas.isInitialized) return
        runBlocking {
            nas.close()
            client(setting("share") ?: "Photos").use { c ->
                suspend fun remove(e: RemoteEntry) {
                    if (e.isDirectory) c.list(e.path).forEach { remove(it) }
                    c.delete(e.path)
                }
                remove(RemoteEntry("/$base", true))
            }
        }
    }

    private fun put(rel: String, content: String = "contenu $rel") = runBlocking {
        val path = "/Backup/$rel"
        nas.mkdirs(path.substringBeforeLast('/'))
        nas.upload(path, ByteArrayInputStream(content.toByteArray()), content.length.toLong(), false)
        nas.setModified(path, t1)
    }

    private fun remote(): Map<String, String> = runBlocking {
        val out = sortedMapOf<String, String>()
        suspend fun walk(dir: String) {
            for (e in nas.list(dir)) {
                if (e.name == ".allsync") continue
                if (e.isDirectory) walk(e.path) else out[e.path.removePrefix("/Backup/")] = nas.openRead(e.path).use { it.readBytes().decodeToString() }
            }
        }
        walk("/Backup")
        out
    }

    private fun local() = tree(src, "/Photos").toSortedMap()

    /** Ce que la version 0.4 enregistrait après avoir envoyé [rel]. */
    private fun sentByV04(id: Long, rel: String) {
        src.write("/Photos/$rel", "contenu $rel", t1)
        put(rel)
        val parts = rel.split('/')
        runBlocking {
            for (i in 1 until parts.size) parts.take(i).joinToString("/").let { dir ->
                db.fileStates().upsert(FileStateEntity(jobId = id, key = dir.lowercase(), path = dir, isDirectory = true, srcSize = 0, srcModified = null, dstSize = 0, dstModified = null, syncedAt = t1))
            }
            val size = "contenu $rel".length.toLong()
            db.fileStates().upsert(
                FileStateEntity(
                    jobId = id, key = rel.lowercase(), path = rel, isDirectory = false, srcSize = size, srcModified = t1,
                    dstSize = size, dstModified = t1, syncedAt = t1,
                ),
            )
        }
    }

    @Test
    fun `le client rend le vrai nom, et ne touche pas aux noms qui ressemblent`() = runBlocking {
        names.forEach { put(it) }
        put("ABCDEF~1.TXT")
        put("normal.txt")
        assertEquals((names + "ABCDEF~1.TXT" + "normal.txt").sorted(), remote().keys.toList())
        val shown = nas.list("/Backup").associate { it.name to it.alias }
        println("Samba : $shown")
        assertTrue(shown.filterValues { it != null }.keys.containsAll(names.map { it.substringBefore('/') }))
        assertEquals(null, shown.getValue("ABCDEF~1.TXT"))
        // Les noms refusés sont exactement ceux que ce serveur montre autrement.
        for (n in listOf("COM0", "COM5", "LPT5", "con1", "conin$", "clock$", "lock$", "a.b.c", ".cache", "..a", " debut", "PRN", "aux.c", "LPT1.a", "COM4")) put(n)
        for (e in nas.list("/Backup")) assertEquals(e.name, e.alias != null, nas.capabilities.isMangled(e.name))
    }

    @Test
    fun `envoi - refuses et signales, jamais envoyes, rien de supprime sur le telephone`() {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.SendMirror, SyncMethod.SendThenDelete, SyncMethod.TwoWay)) {
            src.files.clear()
            names.forEach { src.write("/Photos/$it", "x", t1) }
            val id = job(method)
            repeat(3) {
                val out = sync(id)
                assertEquals("$method", RunState.Partial, out.state)
                val failed = runBlocking { db.runs().failedItems(out.runId) }
                assertTrue(failed.toString(), failed.all { it.errorKind == FileErrorKind.NameNotAllowed.name })
                assertTrue(failed.map { it.path }.containsAll(names))
                assertEquals(names.toSet(), local().keys)
                assertEquals(emptySet<String>(), remote().keys)
            }
        }
    }

    @Test
    fun `deja envoyes par la version 0-4 - double sens et miroir ne suppriment ni ne doublent rien`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror, SyncMethod.SendOnly)) {
            val id = job(method)
            names.forEach { sentByV04(id, it) }
            src.write("/Photos/b.txt", "B", t1)
            put("b.txt", "B")
            val before = local() to remote()
            val plan = analyze(id)
            assertEquals("$method", 0, plan.toDelete + plan.toCopy)
            repeat(3) {
                val out = sync(id)
                assertEquals("$method", RunState.Success, out.state)
                assertEquals("$method", before, local() to remote())
            }
            // Modifié sur le téléphone : refusé, l'ancienne copie du NAS reste.
            src.write("/Photos/R.E.M./song.mp3", "nouveau", t1 + 60_000)
            val out = sync(id)
            assertEquals(RunState.Partial, out.state)
            assertEquals(before.second, remote())
            assertEquals("nouveau", src.read("/Photos/R.E.M./song.mp3"))
            assertEquals(0, run(out.runId).deleted)
        }
    }

    @Test
    fun `version 0-4 passee deux fois - la copie au faux nom sur le telephone est gardee et signalee`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.ReceiveMirror, SyncMethod.ReceiveOnly)) {
            src.files.clear()
            src.dirs.removeAll { it.startsWith("/Photos/") }
            val id = job(method)
            put("R.E.M./song.mp3")
            put("b.txt", "B")
            val alias = runBlocking { nas.list("/Backup") }.single { it.name == "R.E.M." }.alias!!
            src.write("/Photos/b.txt", "B", t1)
            src.write("/Photos/$alias/song.mp3", "contenu R.E.M./song.mp3", t1)
            val size = "contenu R.E.M./song.mp3".length.toLong()
            runBlocking {
                db.fileStates().upsert(FileStateEntity(jobId = id, key = alias.lowercase(), path = alias, isDirectory = true, srcSize = 0, srcModified = null, dstSize = 0, dstModified = null, syncedAt = t1))
                db.fileStates().upsert(
                    FileStateEntity(
                        jobId = id, key = "$alias/song.mp3".lowercase(), path = "$alias/song.mp3", isDirectory = false,
                        srcSize = size, srcModified = t1, dstSize = size, dstModified = t1, syncedAt = t1,
                    ),
                )
            }
            val before = local() to remote()
            assertEquals("$method", 0, analyze(id).let { it.toDelete + it.toCopy })
            repeat(2) {
                val out = sync(id)
                assertEquals("$method", RunState.Partial, out.state)
                assertEquals(alias, runBlocking { db.runs().failedItems(out.runId) }.single().path)
                assertEquals("$method", before, local() to remote())
            }
            // Renommé comme le signalement le demande : tout est de nouveau en ordre.
            src.files["/Photos/R.E.M./song.mp3"] = src.files.remove("/Photos/$alias/song.mp3")!!
            src.dirs.remove("/Photos/$alias")
            src.dirs += "/Photos/R.E.M."
            assertEquals("$method", RunState.Success, sync(id).state)
            assertEquals("$method", setOf("R.E.M./song.mp3", "b.txt"), local().keys)
            assertEquals("$method", before.second, remote())
        }
    }

    @Test
    fun `reception - un tel fichier du NAS arrive sous son vrai nom`() {
        put("R.E.M./song.mp3")
        put("Vol. 2.")
        val id = job(SyncMethod.TwoWay)
        repeat(2) { assertEquals(RunState.Success, sync(id).state) }
        assertEquals(setOf("R.E.M./song.mp3", "Vol. 2."), local().keys)
        assertEquals(local(), remote().toSortedMap())
    }
}
