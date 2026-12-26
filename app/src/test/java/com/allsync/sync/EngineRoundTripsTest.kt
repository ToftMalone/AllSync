package com.allsync.sync

import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
    fun `fichier apparu a destination pendant l'envoi - conflit, rien n'est ecrase, meme sans versions`() {
        for (keep in listOf(0, 5)) {
            tearDownBase()
            setUpBase()
            src.write("/Photos/a.txt", "source", t1)
            val id = job(SyncMethod.SendOnly, keepVersions = keep)
            hooks.upload = { c, path, stream, _, _ ->
                dst.write("/Backup/a.txt", "apparu", t1 + 3_600_000) // créé par quelqu'un d'autre pendant l'envoi
                c.upload(path, stream)
            }
            val out = sync(id)
            assertEquals(RunState.Conflicts, out.state)
            assertEquals("apparu", dst.read("/Backup/a.txt"))
            assertEquals("a.txt", conflicts(id).single().path)
            assertTrue(dst.files.keys.none { "allsync" in it })
        }
    }

    @Test
    fun `fichier modifie a destination pendant l'envoi - conflit, sauf en Miroir ou l'autre version est gardee`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendOnly, SyncMethod.SendMirror)) {
            tearDownBase()
            setUpBase()
            hooks.upload = null
            src.write("/Photos/a.txt", "v1", t1)
            val id = job(method, keepVersions = if (method.isMirror) 5 else 0)
            sync(id)
            src.write("/Photos/a.txt", "v2", t1 + 3_600_000)
            hooks.upload = { c, path, stream, _, _ ->
                dst.write("/Backup/a.txt", "NAS", t1 + 7_200_000)
                c.upload(path, stream)
            }
            val out = sync(id)
            if (method.isMirror) {
                assertEquals(RunState.Success, out.state)
                assertEquals("v2", dst.read("/Backup/a.txt"))
                assertEquals("NAS", dst.read("/Backup/.allsync/versions/" + versions(dst, "/Backup").single()))
            } else {
                assertEquals(RunState.Conflicts, out.state)
                assertEquals("NAS", dst.read("/Backup/a.txt"))
                assertEquals("v2", src.read("/Photos/a.txt"))
            }
        }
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
        rebuildEngine(transfers = 1) // à plusieurs : EngineParallelTest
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

    @Test
    fun `les deux cotes sont parcourus en meme temps`() {
        src.write("/Photos/a.txt", "A", t1)
        dst.write("/Backup/b.txt", "B", t1)
        val id = job(SyncMethod.TwoWay)
        // Déjà synchronisé : sinon le dossier distant est listé une fois avant le parcours (est-il chiffré ?).
        runBlocking { db.jobs().setLastSuccessAt(id, t1) }
        val dstListed = CompletableDeferred<Unit>()
        val srcListed = CompletableDeferred<Unit>()
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        // Chaque côté attend que l'autre ait commencé son parcours : l'un après l'autre, ils ne finiraient jamais.
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                val d = inner.create(storage, secret)
                val mine = if (storage.id == 1L) srcListed else dstListed
                val other = if (storage.id == 1L) dstListed else srcListed
                return object : StorageClient by d {
                    override suspend fun list(path: String): List<RemoteEntry> {
                        mine.complete(Unit)
                        withTimeout(5_000) { other.await() }
                        return d.list(path)
                    }
                }
            }
        }, { now }, listOf(0L, 0L))
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("B", src.read("/Photos/b.txt"))
        assertEquals("A", dst.read("/Backup/a.txt"))
    }

    @Test
    fun `les deux cotes illisibles - l'erreur de la source est celle signalee`() {
        val id = job(SyncMethod.TwoWay)
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        // La destination échoue la première ; comme quand la source passait d'abord, c'est la source qui est nommée.
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                val d = inner.create(storage, secret)
                return object : StorageClient by d {
                    override suspend fun list(path: String): List<RemoteEntry> {
                        if (storage.id == 1L) delay(200)
                        throw StorageException(StorageError.AccessDenied(path))
                    }
                }
            }
        }, { now }, listOf(0L, 0L))
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        val failure = out.failure.toString()
        assertTrue(failure, "/Photos" in failure && "/Backup" !in failure)
    }
    @Test
    fun `envoyer puis supprimer - le fichier final est revu, la source reste s'il a change apres le renommage`() {
        src.write("/Photos/a.txt", "contenu complet", t1)
        val id = job(SyncMethod.SendThenDelete)
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        // Juste après la mise en place, un autre client du NAS tronque le fichier final.
        engine = DefaultSyncEngine(db, AfterRenameFactory(inner) { to ->
            if (to == "/Backup/a.txt") dst.write(to, "tronq", t1)
        }, { now }, listOf(0L, 0L))
        val out = sync(id)
        assertTrue(out.state != RunState.Success)
        assertEquals("contenu complet", src.read("/Photos/a.txt"))
    }

    @Test
    fun `envoyer puis supprimer - copie intacte, source supprimee`() {
        src.write("/Photos/a.txt", "contenu complet", t1)
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("contenu complet", dst.read("/Backup/a.txt"))
        assertEquals(null, src.read("/Photos/a.txt"))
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

/** Appelle [after] avec la destination de chaque renommage réussi. */
private class AfterRenameFactory(
    private val inner: StorageClientFactory,
    private val after: (String) -> Unit,
) : StorageClientFactory {
    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
        val d = inner.create(storage, secret)
        return object : StorageClient by d {
            override suspend fun rename(from: String, to: String, replace: Boolean) {
                d.rename(from, to, replace)
                after(to)
            }
        }
    }
}
