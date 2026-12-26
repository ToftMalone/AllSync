package com.allsync.sync

import com.allsync.data.db.runState
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.SyncMethod
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.testing.MemoryStorage
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Plusieurs fichiers à la fois : clients séparés, barrières, coupures, pause, place, avancement. */
class EngineParallelTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val t2 = t1 + 3_600_000
    private val big = (0 until 1000).joinToString("") { "%06d,".format(it) } // 7 000 octets, tous différents

    private val created = AtomicInteger()
    private val closed = AtomicInteger()

    /** Écritures et suppressions reçues par les deux stockages : ne doit plus bouger une fois [sync] revenu. */
    private val writes = AtomicInteger()

    /** Clients de transfert en cours ; un client qui en a deux à la fois est une faute. */
    private val shared = AtomicInteger()

    /** Remplace [EngineTestBase.engine] : compte tout, et [create] peut refuser le n-ième client distant. */
    private fun watched(transfers: Int = 3, pauseMs: Long = 20_000, create: suspend (Int) -> Unit = {}) {
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        val remotes = AtomicInteger()
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                if (storage.id == 2L) create(remotes.incrementAndGet())
                created.incrementAndGet()
                val c = inner.create(storage, secret)
                return object : StorageClient by c {
                    private val busy = AtomicInteger()
                    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) {
                        if (busy.incrementAndGet() > 1) shared.incrementAndGet()
                        try {
                            writes.incrementAndGet()
                            c.upload(path, source, length, append, onProgress)
                        } finally {
                            busy.decrementAndGet()
                            writes.incrementAndGet()
                        }
                    }

                    override suspend fun rename(from: String, to: String, replace: Boolean) {
                        c.rename(from, to, replace)
                        writes.incrementAndGet()
                    }

                    override suspend fun delete(path: String) {
                        c.delete(path)
                        writes.incrementAndGet()
                    }

                    override fun close() {
                        c.close()
                        closed.incrementAndGet()
                    }
                }
            }
        }, { now }, listOf(0L, 0L), maxOpenPauseMs = pauseMs, maxTransfers = transfers)
    }

    /** Attend dans l'envoi que [n] envois soient en cours, puis laisse passer tout le monde. */
    private inner class Meeting(private val n: Int) {
        private val here = AtomicInteger()
        private val open = CompletableDeferred<Unit>()
        val most = AtomicInteger()
        private val live = AtomicInteger()

        suspend fun <T> join(block: suspend () -> T): T {
            most.accumulateAndGet(live.incrementAndGet(), ::maxOf)
            try {
                if (here.incrementAndGet() >= n) open.complete(Unit)
                withTimeout(5_000) { open.await() }
                return block()
            } finally {
                live.decrementAndGet()
            }
        }
    }

    private fun lost() = StorageException(StorageError.Unreachable("coupure"))

    private fun files(n: Int, storage: MemoryStorage = src, root: String = "/Photos") =
        repeat(n) { storage.write("$root/f$it.txt", "contenu $it", t1) }

    private fun assertQuiet(what: String = "") {
        val before = writes.get()
        Thread.sleep(150)
        assertEquals("$what : une copie écrit encore après la fin", before, writes.get())
        assertEquals("$what : clients pas tous fermés", created.get(), closed.get())
        assertEquals("$what : un client partagé entre deux transferts", 0, shared.get())
    }

    private fun noTraces() =
        assertEquals(emptyList<String>(), (src.files.keys + dst.files.keys).filter { it.endsWith("allsync-part") || "allsync-swap" in it })

    @Test
    fun `trois fichiers a la fois, chacun ses clients, tout arrive`() {
        files(12)
        watched()
        val m = Meeting(3)
        hooks.upload = { c, path, s, l, a -> m.join { c.upload(path, s, l, a) } }
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(3, m.most.get())
        assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))
        assertEquals(12, states(id).size)
        with(run(out.runId)) { assertEquals(listOf(12, 12, 12), listOf(sent, doneFiles, totalFiles)); assertEquals(totalBytes, doneBytes) }
        assertEquals("trois paires de clients", 6, created.get())
        assertQuiet()
        noTraces()
    }

    @Test
    fun `un seul fichier - pas de connexion de plus, et un seul a la fois en FTP`() {
        files(1)
        watched()
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(2, created.get())
        files(8)
        runBlocking { db.storages().upsert(db.storages().get(2)!!.copy(type = "FTP")) }
        val live = AtomicInteger()
        hooks.upload = { c, path, s, l, a ->
            assertEquals(1, live.incrementAndGet())
            delay(5)
            live.decrementAndGet()
            c.upload(path, s, l, a)
        }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(8, tree(dst, "/Backup").size)
        assertEquals(4, created.get())
    }

    @Test
    fun `les autres actions attendent les copies, et les copies les attendent`() {
        val id = job(SyncMethod.SendMirror, keepVersions = 0)
        repeat(4) { src.write("/Photos/vieux$it.txt", "v$it", t1) }
        watched()
        assertEquals(RunState.Success, sync(id).state)
        repeat(4) { src.files.remove("/Photos/vieux$it.txt") }
        mkdir(src, "/Photos/a-vide")
        repeat(6) { src.write("/Photos/neuf/n$it.txt", "nouveau $it", t2) }
        val live = AtomicInteger()
        var uploads = 0
        hooks.upload = { c, path, s, l, a ->
            assertTrue("dossiers d'abord", "/Backup/a-vide" in dst.dirs && "/Backup/neuf" in dst.dirs)
            live.incrementAndGet()
            delay(20)
            c.upload(path, s, l, a)
            synchronized(live) { uploads++ }
            live.decrementAndGet()
        }
        hooks.delete = { p ->
            if ("vieux" in p) {
                assertEquals("suppression pendant une copie", 0, live.get())
                assertEquals(6, uploads)
            }
        }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))
        assertQuiet()
    }

    @Test
    fun `connexion de plus refusee, ou qui n'aboutit pas - on continue avec moins, sans erreur`() {
        val refusals = listOf<suspend (Int) -> Unit>(
            { if (it > 1) throw StorageException(StorageError.AuthFailed) },
            { if (it > 2) throw StorageException(StorageError.Unreachable("trop de connexions")) },
            { if (it > 1) error("client cassé") },
            { if (it > 1) delay(60_000) }, // jamais prête : ne retarde pas la fin
        )
        for ((i, refuse) in refusals.withIndex()) {
            tearDownBase()
            setUpBase()
            files(10)
            created.set(0)
            closed.set(0)
            watched(create = refuse)
            hooks.upload = { c, path, s, l, a -> delay(5); c.upload(path, s, l, a) }
            val out = sync(job(SyncMethod.SendThenDelete))
            assertEquals("$i", RunState.Success, out.state)
            assertEquals("$i", 10, tree(dst, "/Backup").size)
            assertEquals("$i", emptyMap<String, String>(), tree(src, "/Photos"))
            assertEquals("$i", 0, run(out.runId).errors)
            assertEquals("$i", StorageStatus.Online.name, runBlocking { db.storages().get(2)!!.status })
        }
    }

    @Test
    fun `connexion perdue par une copie - les autres s'arretent, tout se reprend ou il en etait`() {
        val content = big.repeat(300) // 2,1 Mo
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.ReceiveOnly, SyncMethod.SendThenDelete, SyncMethod.TwoWay)) {
            tearDownBase()
            setUpBase()
            val receives = method == SyncMethod.ReceiveOnly
            val (from, root) = if (receives) dst to "/Backup" else src to "/Photos"
            val (to, toRoot) = if (receives) src to "/Photos" else dst to "/Backup"
            repeat(6) { from.write("$root/big$it.bin", "$it$content", t1) }
            watched()
            val m = Meeting(3)
            val n = AtomicInteger()
            val begun = AtomicInteger()
            val notStopped = AtomicInteger()
            hooks.upload = { c, path, s, _, a ->
                m.join {
                    val mine = n.incrementAndGet()
                    val part = s.readNBytes(3000 + mine)
                    c.upload(path, ByteArrayInputStream(part), part.size.toLong(), a)
                    begun.incrementAndGet()
                    if (mine == 1) {
                        while (begun.get() < 3) delay(5)
                        throw lost()
                    }
                    Thread.sleep(100)
                    s.readAllBytes() // arrêtée ici, au prochain contrôle (tous les 1 Mio)
                    notStopped.incrementAndGet()
                    throw lost()
                }
            }
            val id = job(method)
            val start = System.nanoTime()
            val first = sync(id)
            assertEquals("$method", RunFailure.StorageUnreachable(2), first.failure)
            assertEquals("$method", 0, notStopped.get())
            assertTrue("arrêtées d'elles-mêmes, sans attendre l'annulation", System.nanoTime() - start < 4_000_000_000)
            assertQuiet("$method")
            assertEquals("$method", emptyMap<String, String>(), tree(to, toRoot).filterKeys { "allsync-part" !in it })
            val temps = to.files.filterKeys { it.endsWith("allsync-part") }.mapValues { it.value.bytes.size.toLong() }
            assertEquals("$method", 3, temps.size)
            assertEquals("$method", 3, runBlocking { db.runs().items(first.runId) }.count { it.tempPath != null })

            hooks.upload = null
            hooks.reads.clear()
            val out = sync(id)
            assertEquals("$method", RunState.Success, out.state)
            assertEquals("$method", temps.values.toSet(), hooks.reads.filter { it.second > 0 && it.first.startsWith(root) }.map { it.second }.toSet())
            repeat(6) { assertEquals("$it$content", to.read("$toRoot/big$it.bin")) }
            assertEquals("$method", method == SyncMethod.SendThenDelete, src.read("/Photos/big0.bin") == null)
            assertQuiet("$method")
            noTraces()
        }
    }

    @Test
    fun `serveur qui coupe des la deuxieme connexion - la synchro suivante passe, un fichier a la fois`() {
        val busy = AtomicInteger()
        val most = AtomicInteger()
        hooks.upload = { c, path, s, size, a ->
            most.accumulateAndGet(busy.incrementAndGet(), ::maxOf)
            try {
                delay(30)
                if (busy.get() > 1) throw lost()
                c.upload(path, s, size, a)
            } finally {
                busy.decrementAndGet()
            }
        }
        val id = job(SyncMethod.SendOnly)
        repeat(3) { round ->
            repeat(4) { src.write("/Photos/$round-$it.jpg", "$round $it $big", t1) }
            most.set(0)
            // Après deux pertes, plus aucun essai à plusieurs.
            if (round < 2) assertEquals(RunFailure.StorageUnreachable(2), sync(id).failure)
            most.set(0)
            assertEquals(RunState.Success, sync(id).state)
            assertEquals(1, most.get())
        }
        assertEquals(12, tree(dst, "/Backup").size)

        // Le lendemain, plusieurs à la fois sont essayés à nouveau.
        now += 25 * 3_600_000L
        hooks.upload = { c, path, s, size, a ->
            most.accumulateAndGet(busy.incrementAndGet(), ::maxOf)
            delay(30)
            c.upload(path, s, size, a)
            busy.decrementAndGet()
        }
        repeat(4) { src.write("/Photos/demain-$it.jpg", "demain $it $big", t1) }
        assertEquals(RunState.Success, sync(id).state)
        assertTrue(most.get() > 1)
    }

    @Test
    fun `dossier supprime sous trois copies - recree une fois, les trois passent`() {
        mkdir(dst, "/Backup/2025")
        repeat(3) { src.write("/Photos/2025/f$it.txt", "contenu $it", t1) }
        watched()
        val m = Meeting(3)
        val removed = CompletableDeferred<Unit>()
        val n = AtomicInteger()
        val lateErrors = AtomicInteger()
        hooks.upload = { c, path, s, l, a ->
            val mine = n.incrementAndGet()
            if (mine <= 3) {
                m.join {
                    if (mine == 1) { dst.dirs -= "/Backup/2025"; removed.complete(Unit) }
                    removed.await()
                }
                // Le dossier manque pour les trois, mais les erreurs arrivent quand un voisin l'a déjà recréé.
                delay(lateErrors.getAndIncrement() * 40L)
                throw StorageException(StorageError.NotFound("/Backup/2025"))
            }
            c.upload(path, s, l, a)
        }
        val out = sync(job(SyncMethod.SendOnly))
        assertEquals(RunState.Success, out.state)
        assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))
        assertQuiet()
        noTraces()
    }

    @Test
    fun `une copie bloquee sur le serveur n'empeche pas la synchro de s'arreter apres l'erreur d'une autre`() {
        files(3)
        watched()
        val m = Meeting(3)
        val n = AtomicInteger()
        hooks.upload = { c, path, s, l, a ->
            m.join {
                if (n.incrementAndGet() == 1) throw lost()
                delay(60_000) // seule l'annulation la débloque
                c.upload(path, s, l, a)
            }
        }
        assertEquals(RunFailure.StorageUnreachable(2), sync(job(SyncMethod.SendOnly)).failure)
        assertQuiet()
        assertEquals(0, tree(dst, "/Backup").size)
    }

    @Test
    fun `une copie en train de se mettre en place finit et note son etat avant l'arret`() {
        files(3)
        dst.write("/Backup/f1.txt", "ancien", t1 - 1_000_000)
        watched()
        val id = job(SyncMethod.SendMirror)
        val placing = CompletableDeferred<Unit>()
        hooks.upload = { c, path, s, l, a ->
            if ("f0" in path) {
                withTimeout(5_000) { placing.await() }
                throw lost()
            }
            c.upload(path, s, l, a)
        }
        val inner = engine
        val slow = object : StorageClientFactory {
            val base = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                val c = base.create(storage, secret)
                return object : StorageClient by c {
                    override suspend fun rename(from: String, to: String, replace: Boolean) {
                        c.rename(from, to, replace)
                        if ("allsync-swap" in to) {
                            placing.complete(Unit)
                            delay(300)
                        }
                    }
                }
            }
        }
        engine = DefaultSyncEngine(db, slow, { now }, listOf(0L, 0L))
        assertEquals(RunFailure.StorageUnreachable(2), sync(id).failure)
        assertEquals("contenu 1", dst.read("/Backup/f1.txt"))
        assertTrue(states(id).any { it.key == "f1.txt" })
        assertEquals(1, versions(dst, "/Backup").size)
        assertTrue(dst.files.keys.none { "allsync-swap" in it })
        engine = inner
    }

    @Test
    fun `Arreter et coupure par Android pendant trois copies - etat garde, trois temporaires repris`() {
        for (reason in StopReason.entries) {
            tearDownBase()
            setUpBase()
            repeat(7) { src.write("/Photos/big$it.bin", "$it$big", t1) }
            watched()
            val control = RunControl()
            val m = Meeting(3)
            val n = AtomicInteger()
            val started = CompletableDeferred<Unit>()
            hooks.upload = { c, path, s, _, a ->
                m.join {
                    val part = s.readNBytes(3000)
                    c.upload(path, ByteArrayInputStream(part), part.size.toLong(), a)
                    if (n.incrementAndGet() == 3) started.complete(Unit)
                    delay(60_000)
                }
            }
            val id = job(SyncMethod.SendOnly)
            runBlocking {
                val j = launch(Dispatchers.IO) { engine.run(SyncRequest(id, RunTrigger.Manual), control) }
                withTimeout(5_000) { started.await() }
                control.requestStop(reason)
                j.cancel()
                withTimeout(5_000) { j.join() }
            }
            assertQuiet("$reason")
            assertTrue(states(id).isEmpty())
            val last = runBlocking { db.runs().get(1)!! }
            assertEquals(if (reason == StopReason.User) RunState.Cancelled else RunState.Interrupted, last.runState())
            hooks.upload = null
            hooks.reads.clear()
            val out = sync(id)
            assertEquals(RunState.Success, out.state)
            if (reason == StopReason.System) {
                assertEquals(1L, out.runId)
                assertEquals(3, hooks.reads.count { it.first.startsWith("/Photos") && it.second == 3000L })
            }
            assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))
            with(run(out.runId)) { assertEquals(7, sent); assertEquals(totalBytes, doneBytes) }
            noTraces()
        }
    }

    @Test
    fun `pause - les trois copies attendent, l'etat le dit, longue pause comprise`() {
        val content = big.repeat(600) // 4,2 Mo : la pause est vue tous les 1 Mio
        for (pauseMs in listOf(20_000L, 50L)) {
            tearDownBase()
            setUpBase()
            repeat(5) { src.write("/Photos/big$it.bin", "$it$content", t1) }
            watched(pauseMs = pauseMs)
            val control = RunControl()
            val pausedOnce = AtomicBoolean()
            val m = Meeting(3)
            hooks.upload = { c, path, s, _, a ->
                m.join {
                    val part = s.readNBytes(1_500_000)
                    c.upload(path, ByteArrayInputStream(part), part.size.toLong(), a)
                    if (pausedOnce.compareAndSet(false, true)) control.pause()
                    c.upload(path, s, append = true) // la suite attend la reprise, ou la longue pause ferme ici
                }
            }
            val id = job(SyncMethod.SendOnly)
            val progress = CopyOnWriteArrayList<SyncProgress>()
            runBlocking {
                val j = launch(Dispatchers.IO) { engine.run(SyncRequest(id, RunTrigger.Manual), control) { progress += it } }
                if (pauseMs == 50L) {
                    withTimeout(5_000) { while (db.runs().get(1)?.runState() != RunState.Paused) delay(10) }
                    hooks.upload = null
                } else {
                    withTimeout(5_000) { while (!control.paused.value) delay(10) }
                }
                delay(300)
                val before = writes.get()
                delay(200)
                assertEquals("rien ne s'écrit pendant la pause", before, writes.get())
                hooks.upload = null
                control.resume()
                withTimeout(10_000) { j.join() }
            }
            val r = run(1)
            assertEquals(RunState.Success, r.runState())
            assertEquals(listOf(5, 0), listOf(r.sent, r.errors))
            assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))
            assertProgress(progress)
            assertQuiet()
        }
    }

    @Test
    fun `reglages changes pendant trois copies - rien de plus, aucun etat pour l'ancien dossier`() {
        repeat(9) { src.write("/Photos/f$it.txt", "contenu $it", t1) }
        watched()
        val id = job(SyncMethod.SendThenDelete)
        val m = Meeting(3)
        val n = AtomicInteger()
        hooks.upload = { c, path, s, l, a ->
            m.join {
                if (n.incrementAndGet() == 1) {
                    db.jobs().upsert(db.jobs().get(id)!!.copy(remotePath = "/Autre"))
                    db.fileStates().clear(id)
                } else {
                    delay(300)
                }
                c.upload(path, s, l, a)
            }
        }
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertTrue(out.failure.toString(), "réglages du job modifiés" in out.failure.toString())
        assertQuiet()
        assertTrue("aucun état pour l'ancien dossier", states(id).isEmpty())
        assertTrue("aucune nouvelle copie après le changement : ${n.get()}", n.get() <= 3)
        // Rien de perdu : chaque fichier est encore d'un côté au moins.
        val left = tree(src, "/Photos") + tree(dst, "/Backup").filterKeys { "allsync" !in it }
        assertEquals(9, left.size)
    }

    // ---- Place -------------------------------------------------------------------------------------------------------

    @Test
    fun `stockage plein - trois echecs de suite arretent la synchro, sans essayer tous les fichiers`() {
        files(60)
        watched()
        val tried = AtomicInteger()
        hooks.upload = { c, path, s, _, a ->
            tried.incrementAndGet()
            c.upload(path, ByteArrayInputStream(s.readNBytes(2)), append = a)
            delay(5)
            throw StorageException(StorageError.NoSpace)
        }
        val out = sync(job(SyncMethod.SendOnly))
        assertEquals(RunFailure.NoSpace(2), out.failure)
        assertEquals(3, run(out.runId).errors)
        assertTrue("${tried.get()} envois", tried.get() <= 8)
        assertQuiet()
        noTraces()
    }

    @Test
    fun `presque plein - un echec du a la copie voisine ne compte pas, le fichier est refait seul`() {
        // 55 octets libres : « a » ne tiendra jamais, « b » tient dès que le temporaire de « a » n'est plus là.
        src.write("/Photos/a.bin", "a".repeat(60), t1)
        src.write("/Photos/b.bin", "b".repeat(50), t1)
        watched()
        val used = AtomicInteger()
        val halfway = CompletableDeferred<Unit>()
        val otherFailed = CompletableDeferred<Unit>()
        hooks.upload = { c, path, s, l, a ->
            val content = s.readAllBytes()
            val isA = "a.bin" in path
            if (!isA) withTimeout(5_000) { halfway.await() }
            var mine = 0
            for (chunk in content.toList().chunked(10)) {
                mine += chunk.size
                if (used.addAndGet(chunk.size) > 55) {
                    used.addAndGet(-mine)
                    if (!isA) otherFailed.complete(Unit)
                    throw StorageException(StorageError.NoSpace)
                }
                if (isA && mine == 30) {
                    halfway.complete(Unit)
                    withTimeout(5_000) { otherFailed.await() }
                }
            }
            c.upload(path, ByteArrayInputStream(content), l, a)
        }
        val out = sync(job(SyncMethod.SendOnly))
        assertEquals(RunState.Partial, out.state)
        assertEquals(listOf(1, 1), run(out.runId).let { listOf(it.sent, it.errors) })
        assertEquals("b".repeat(50), dst.read("/Backup/b.bin"))
        assertNull(dst.read("/Backup/a.bin"))
        noTraces()
    }

    @Test
    fun `place du telephone - les copies en cours comptent, deux gros fichiers ne prennent pas la meme`() {
        val mib = 1L shl 20
        for ((free, expected) in listOf(45 to 1, 58 to 2, 62 to 2, 200 to 4)) {
            tearDownBase()
            setUpBase()
            repeat(4) { dst.write("/Backup/g$it.bin", "x".repeat(20 shl 20), t1) }
            dst.write("/Backup/z.txt", "Z", t1)
            src.space = SpaceInfo(free * mib, 1L shl 30)
            watched()
            hooks.upload = { c, path, s, l, a ->
                delay(50) // la place n'est prise qu'à la fin : sans réserve, les autres croiraient l'avoir
                c.upload(path, s, l, a)
                synchronized(src) { src.space = SpaceInfo(src.space!!.freeBytes - l, 1L shl 30) }
            }
            val out = sync(job(SyncMethod.ReceiveOnly))
            assertEquals("$free", if (expected == 4) RunState.Success else RunState.Partial, out.state)
            assertEquals("$free", expected, tree(src, "/Photos").keys.count { it.startsWith("g") })
            assertEquals("Z", src.read("/Photos/z.txt"))
            assertTrue("il reste toujours la marge", src.space!!.freeBytes >= 0)
            assertTrue(runBlocking { db.runs().failedItems(out.runId) }.all { it.errorKind == FileErrorKind.NoSpace.name })
            assertQuiet()
        }
    }

    @Test
    fun `Les deux - une copie de retour ratee ne garde pas la place du telephone, les fichiers suivants passent`() {
        val mib = 1L shl 20
        // Deux fichiers à recevoir ensemble, un seul, puis deux l'un après l'autre (FTP).
        for ((files, type) in listOf(2 to "SMB", 1 to "SMB", 2 to "FTP")) {
            val what = "$files $type"
            tearDownBase()
            setUpBase()
            runBlocking { db.storages().upsert(db.storages().get(2)!!.copy(type = type)) }
            src.write("/Photos/a.bin", "tel", t1)
            dst.write("/Backup/a.bin", "x".repeat(30 shl 20), t2)
            repeat(files) { dst.write("/Backup/g$it.bin", "y".repeat(20 shl 20), t1) }
            src.space = SpaceInfo(60 * mib, 1L shl 30)
            watched()
            var failures = 0
            hooks.upload = { c, path, s, l, a ->
                if (path.startsWith("/Photos/") && "conflit" in path && failures++ == 0) throw StorageException(StorageError.Io("coupé"))
                c.upload(path, s, l, a)
            }
            val out = sync(job(SyncMethod.TwoWay, ConflictPolicy.KeepBoth))
            assertEquals(what, 1, failures)
            repeat(files) { assertEquals(what, 20 shl 20, src.files["/Photos/g$it.bin"]?.bytes?.size) }
            with(run(out.runId)) { assertEquals(what, listOf(files, 0, totalFiles), listOf(received, errors, doneFiles)) }
            assertQuiet(what)
        }
    }

    // ---- Avancement ----------------------------------------------------------------------------------------------------

    private fun assertProgress(all: List<SyncProgress>) {
        val seen = all.filter { it.phase == SyncPhase.Transferring }
        assertTrue(seen.isNotEmpty())
        for ((a, b) in seen.zipWithNext()) {
            assertTrue("${a.doneBytes} puis ${b.doneBytes}", b.doneBytes >= a.doneBytes)
            assertTrue(b.doneFiles >= a.doneFiles)
        }
        assertTrue(seen.all { it.doneBytes <= it.totalBytes && it.doneFiles <= it.totalFiles && it.bytesPerSecond >= 0 })
        assertEquals(seen.last().totalBytes, seen.last().doneBytes)
    }

    @Test
    fun `avancement - somme des copies en cours, jamais en arriere ni au-dela du total, malgre les nouveaux essais`() {
        repeat(20) { src.write("/Photos/big$it.bin", "$it$big", t1) }
        // Sans reprise : un nouvel essai recommence le fichier du début.
        dst = MemoryStorage(destinationCaps().copy(resumeWrite = false)).also { mkdir(it, "/Backup") }
        watched()
        val m = Meeting(3)
        val failedOnce = ConcurrentHashMap.newKeySet<String>()
        hooks.upload = { c, path, s, l, a ->
            m.join {
                now += 300 // chaque envoi est affiché
                if (failedOnce.add(path)) {
                    repeat(4) { s.readNBytes(1000); now += 300 }
                    throw StorageException(StorageError.Io("bloc refusé"))
                }
                val all = java.io.ByteArrayOutputStream()
                while (true) {
                    val b = s.readNBytes(1000)
                    if (b.isEmpty()) break
                    all.write(b)
                    now += 300
                }
                c.upload(path, ByteArrayInputStream(all.toByteArray()), l, a)
            }
        }
        val progress = CopyOnWriteArrayList<SyncProgress>()
        val out = sync(job(SyncMethod.SendOnly), listener = { progress += it })
        assertEquals(RunState.Success, out.state)
        assertEquals(0, run(out.runId).errors)
        assertProgress(progress)
        // Trois copies en cours comptent ensemble, avant qu'aucune ne soit finie.
        assertTrue(progress.filter { it.doneFiles == 0 }.maxOf { it.doneBytes } > 8_000)
        assertNull(progress.last().currentPath)
        assertEquals(20, progress.last().recent.size)
        assertEquals(20, progress.last().recent.map { it.id }.toSet().size)
    }

    @Test
    fun `avancement - la copie de retour de Les deux n'est comptee qu'une fois`() {
        src.write("/Photos/a.bin", "a".repeat(1_000), t1)
        dst.write("/Backup/a.bin", "b".repeat(50_000), t2)
        repeat(5) { src.write("/Photos/f$it.bin", "c".repeat(10_000), t1) }
        watched()
        hooks.upload = { c, path, s, l, a ->
            now += 300 // chaque envoi est affiché
            c.upload(path, s, l, a)
        }
        val progress = CopyOnWriteArrayList<SyncProgress>()
        val out = sync(job(SyncMethod.TwoWay, ConflictPolicy.KeepBoth), listener = { progress += it })
        assertEquals(RunState.Success, out.state)
        assertProgress(progress)
        val seen = progress.filter { it.phase == SyncPhase.Transferring }
        assertEquals(101_000L, seen.last().totalBytes)
        // Pendant la copie de retour : la première copie reste comptée, et le nom du fichier affiché.
        assertTrue(seen.any { it.doneFiles == 0 && it.doneBytes in 1_001L..51_000L && it.currentPath == "a.bin" })
        // Jamais plus que les fichiers finis et ceux en cours (trois au plus).
        for (p in seen.filter { it.doneFiles in 1..5 }) {
            val finished = 51_000L + (p.doneFiles - 1) * 10_000L
            assertTrue("${p.doneFiles} : ${p.doneBytes}", p.doneBytes in finished..minOf(101_000L, finished + 30_000L))
        }
        assertTrue(seen.any { it.doneFiles == 1 && it.doneBytes < 101_000L })
    }

    // ---- Tout ensemble ---------------------------------------------------------------------------------------------------

    @Test
    fun `au hasard - deux sens, versions, empreintes, erreurs passageres et coupures, aucun fichier perdu`() {
        for (seed in 1..12) {
            tearDownBase()
            setUpBase()
            val r = Random(seed)
            val fail = java.util.Random(seed.toLong())
            watched()
            hooks.upload = { c, path, s, l, a ->
                delay(fail.nextInt(3).toLong())
                when (fail.nextInt(14)) {
                    0 -> throw StorageException(StorageError.Io("passager"))
                    1 -> {
                        val part = s.readNBytes(20)
                        c.upload(path, ByteArrayInputStream(part), part.size.toLong(), a)
                        throw if (fail.nextInt(3) == 0) lost() else StorageException(StorageError.Busy(path))
                    }
                    else -> c.upload(path, s, l, a)
                }
            }
            val method = listOf(SyncMethod.TwoWay, SyncMethod.SendMirror, SyncMethod.SendThenDelete, SyncMethod.ReceiveThenDelete)[seed % 4]
            val expected = HashMap<String, String>()
            repeat(40) {
                val name = "d${r.nextInt(4)}/${if (r.nextBoolean()) "s/" else ""}f$it.txt"
                val text = "contenu $it ".repeat(1 + r.nextInt(20))
                expected[name] = text
                val phone = method != SyncMethod.ReceiveThenDelete && (method != SyncMethod.TwoWay || r.nextBoolean())
                if (phone) src.write("/Photos/$name", text, t1 + it * 10_000) else dst.write("/Backup/$name", text, t1 + it * 10_000)
            }
            val id = job(method, compareByHash = seed % 3 == 0)
            var state = RunState.Failed
            for (i in 1..60) {
                state = sync(id).state
                assertQuiet("graine $seed")
                val phone = tree(src, "/Photos")
                val nas = tree(dst, "/Backup")
                for ((name, text) in expected) assertTrue("graine $seed : $name perdu", phone[name] == text || nas[name] == text)
                if (state == RunState.Success) break
            }
            assertEquals("graine $seed", RunState.Success, state)
            val (sideA, sideB) = tree(src, "/Photos") to tree(dst, "/Backup")
            when (method) {
                SyncMethod.SendThenDelete -> { assertEquals(expected, sideB); assertTrue(sideA.isEmpty()) }
                SyncMethod.ReceiveThenDelete -> { assertEquals(expected, sideA); assertTrue(sideB.isEmpty()) }
                else -> {
                    assertEquals(expected, sideA)
                    assertEquals(expected, sideB)
                    assertEquals(expected.keys, states(id).filter { !it.isDirectory }.map { it.path }.toSet())
                }
            }
            noTraces()
            assertFalse(conflicts(id).any())
        }
    }
}
