package com.allsync.sync

import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageSecret
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nombre d'appels au stockage par fichier copié : chaque appel coûte au moins un aller-retour réseau (3 pour un `stat`
 * SMB), c'est ce qui rend lente la copie de nombreux petits fichiers. Les garde-fous (source et destination revues
 * juste avant la copie, taille du temporaire vérifiée) restent ; ce qui doublait disparaît.
 */
class EngineRoundTripsTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L

    /** Appels par stockage (1 = téléphone, 2 = NAS) et par opération. */
    private val calls = ConcurrentHashMap<String, AtomicInteger>()

    private fun count(storage: Long, op: String) = calls[storage.toString() + op]?.get() ?: 0

    private fun counted() {
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        engine = DefaultSyncEngine(db, CountingFactory(inner, calls), { now }, listOf(0L, 0L))
    }

    @Test
    fun `nouveaux fichiers dans un dossier existant - aucun mkdirs, deux stat par fichier`() {
        mkdir(dst, "/Backup/2025")
        for (i in 1..5) src.write("/Photos/2025/p$i.jpg", "photo $i", t1)
        val id = job(SyncMethod.SendOnly)
        counted()
        calls.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(5, run(out.runId).sent)
        // Avant : 1 mkdirs par fichier ; le dossier a été vu au parcours.
        assertEquals(0, count(2, "mkdirs"))
        assertEquals(5, count(2, "upload"))
        // Avant : 4 stat par fichier (destination, temporaire, destination revue, fichier final).
        // Après : 2 (destination revue avant la copie ; temporaire, qui donne taille et date enregistrée).
        val rootStat = 1 // racine du job, à l'analyse
        assertEquals(rootStat + 5 * 2, count(2, "stat"))
        assertEquals(5, count(2, "rename"))
        assertEquals(5, count(2, "setModified"))
        // La date posée est bien celle de la source, et l'état enregistré la reprend.
        assertEquals(t1, mtime(dst, "/Backup/2025/p3.jpg"))
        val st = states(id).single { it.key == "2025/p3.jpg" }
        assertEquals(t1, st.dstModified)
        assertEquals(7L, st.dstSize)
    }

    @Test
    fun `fichier remplace - la destination est revue juste avant la mise en place`() {
        src.write("/Photos/a.txt", "v1", t1)
        val id = job(SyncMethod.SendOnly, keepVersions = 0)
        sync(id)
        src.write("/Photos/a.txt", "v2", t1 + 3_600_000)
        counted()
        calls.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("v2", dst.read("/Backup/a.txt"))
        // Avant : 1 + 4 stat ; après : 1 + 3 (destination avant la copie, temporaire, destination juste avant le
        // remplacement : l'échange et les versions en dépendent).
        assertEquals(1 + 3, count(2, "stat"))
        assertEquals(1, count(2, "rename"))
        assertEquals(t1 + 3_600_000, states(id).single().dstModified)
    }

    @Test
    fun `fichier apparu a destination pendant l'envoi - mis de cote en version, jamais ecrase`() {
        src.write("/Photos/a.txt", "source", t1)
        val id = job(SyncMethod.SendOnly, keepVersions = 5)
        hooks.upload = { c, path, stream, _, _ ->
            dst.write("/Backup/a.txt", "apparu", t1 + 1) // créé par quelqu'un d'autre pendant l'envoi
            c.upload(path, stream)
        }
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("source", dst.read("/Backup/a.txt"))
        val kept = versions(dst, "/Backup")
        assertEquals(1, kept.size)
        assertEquals("apparu", dst.files["/Backup/.allsync/versions/" + kept.single()]!!.bytes.decodeToString())
        assertTrue(dst.files.keys.none { it.endsWith(".allsync-part") || "allsync-swap" in it })
    }

    @Test
    fun `dossier apparu a la place du fichier pendant l'envoi - rien n'est ecrase`() {
        src.write("/Photos/a.txt", "source", t1)
        val id = job(SyncMethod.SendOnly)
        hooks.upload = { c, path, stream, _, _ ->
            mkdir(dst, "/Backup/a.txt")
            c.upload(path, stream)
        }
        val out = sync(id)
        assertTrue("/Backup/a.txt" in dst.dirs)
        assertEquals(0, run(out.runId).sent)
    }

    @Test
    fun `nouveau dossier - un seul mkdirs pour tous ses fichiers`() {
        for (i in 1..5) src.write("/Photos/neuf/sous/p$i.jpg", "photo $i", t1)
        val id = job(SyncMethod.SendOnly)
        counted()
        calls.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(5, run(out.runId).sent)
        // Avant : 2 (actions « dossier » du plan) + 5 (une par copie) ; les copies n'en refont plus.
        assertEquals(2, count(2, "mkdirs"))
        assertEquals(5, tree(dst, "/Backup").keys.count { it.startsWith("neuf/sous/") })
    }

    @Test
    fun `dossier supprime par quelqu'un d'autre pendant l'execution - recree, copie reussie`() {
        mkdir(dst, "/Backup/2025")
        src.write("/Photos/2025/a.jpg", "AAA", t1)
        src.write("/Photos/2025/b.jpg", "BB", t1)
        val id = job(SyncMethod.SendOnly)
        var removed = false
        hooks.upload = { c, path, stream, _, _ ->
            if (!removed) {
                removed = true
                dst.dirs -= "/Backup/2025" // vu au parcours, disparu avant le premier envoi
            }
            c.upload(path, stream)
        }
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("2025/a.jpg" to "AAA", "2025/b.jpg" to "BB"), tree(dst, "/Backup"))
        assertEquals(0, run(out.runId).errors)
        assertTrue(dst.files.keys.none { it.endsWith(".allsync-part") })
    }
}

/** Compte les appels de chaque client, par stockage et par opération. */
private class CountingFactory(
    private val inner: StorageClientFactory,
    private val calls: ConcurrentHashMap<String, AtomicInteger>,
) : StorageClientFactory {
    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient =
        Counting(inner.create(storage, secret)) { op -> calls.getOrPut(storage.id.toString() + op) { AtomicInteger() }.incrementAndGet() }
}

private class Counting(private val d: StorageClient, private val hit: (String) -> Unit) : StorageClient by d {
    override suspend fun stat(path: String) = hit("stat").let { d.stat(path) }
    override suspend fun list(path: String) = hit("list").let { d.list(path) }
    override suspend fun mkdirs(path: String) = hit("mkdirs").let { d.mkdirs(path) }
    override suspend fun rename(from: String, to: String, replace: Boolean) = hit("rename").let { d.rename(from, to, replace) }
    override suspend fun setModified(path: String, modifiedAt: Long) = hit("setModified").let { d.setModified(path, modifiedAt) }
    override suspend fun upload(
        path: String,
        source: java.io.InputStream,
        length: Long,
        append: Boolean,
        onProgress: (Long) -> Unit,
    ) = hit("upload").let { d.upload(path, source, length, append, onProgress) }
    override suspend fun openRead(path: String, offset: Long) = hit("openRead").let { d.openRead(path, offset) }
    override suspend fun delete(path: String) = hit("delete").let { d.delete(path) }
}
