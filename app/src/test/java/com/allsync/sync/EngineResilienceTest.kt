package com.allsync.sync

import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Coupures, pauses, modifications concurrentes, casse des dossiers, marques des temporaires. */
class EngineResilienceTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val t2 = t1 + 3_600_000
    private val t3 = t2 + 3_600_000
    private val big = (0 until 1000).joinToString("") { "%06d,".format(it) } // 7 000 octets, tous différents

    /** Moteur dont chaque client passe par [wrap] (stockage, client). */
    private fun wrapped(installId: String = "", pauseMs: Long = 20_000, wrap: (Long, StorageClient) -> StorageClient = { _, c -> c }) {
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?) = wrap(storage.id, inner.create(storage, secret))
        }, { now }, listOf(0L, 0L), installId, pauseMs)
    }

    /** L'envoi de [name] s'arrête après [bytes] octets sur [error] (une seule fois). */
    private fun cutUpload(name: String, bytes: Int, error: () -> Exception) {
        var done = false
        hooks.upload = { c, path, stream, length, append ->
            if (!done && path.substringAfterLast('/').startsWith(".$name")) {
                done = true
                c.upload(path, ByteArrayInputStream(stream.readNBytes(bytes)), bytes.toLong(), append)
                throw error()
            }
            c.upload(path, stream, length, append)
        }
    }

    private fun lost() = StorageException(StorageError.Unreachable("coupure"))

    // ---- Connexion perdue --------------------------------------------------------------------------------------------

    @Test
    fun `connexion perdue au milieu d'un fichier - la synchro suivante continue le temporaire, meme apres un echec de plus`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/big.bin", big, t1)
        rebuildEngine(transfers = 1) // a.txt finie quand big.bin est coupée ; à plusieurs : EngineParallelTest
        val id = job(SyncMethod.SendOnly)
        cutUpload("big.bin", 4000, ::lost)
        val first = sync(id)
        assertEquals(RunFailure.StorageUnreachable(2), first.failure)
        assertEquals(4000, dst.files["/Backup/.big.bin.allsync-part"]!!.bytes.size)
        // Toujours injoignable : les temporaires restent notés d'un échec à l'autre.
        dst.offline = true
        assertEquals(RunState.Failed, sync(id).state)
        dst.offline = false
        hooks.reads.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertFalse(out.runId == first.runId)
        assertTrue("/Photos/big.bin" to 4000L in hooks.reads)
        assertEquals(big, dst.read("/Backup/big.bin"))
        assertEquals(1, run(out.runId).sent)
        for (r in 1..out.runId) assertTrue(runBlocking { db.runs().items(r) }.isEmpty())
        assertTrue(dst.files.keys.none { "allsync" in it })
    }

    @Test
    fun `connexion perdue puis fichier modifie ou reglages changes - recommence depuis le debut`() {
        src.write("/Photos/big.bin", big, t1)
        val id = job(SyncMethod.SendOnly)
        cutUpload("big.bin", 4000, ::lost)
        sync(id)
        src.write("/Photos/big.bin", big.reversed(), t2)
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(listOf("/Photos/big.bin" to 0L), hooks.reads.toList())
        assertEquals(big.reversed(), dst.read("/Backup/big.bin"))
    }

    @Test
    fun `reprise - un temporaire de la bonne taille mais abime n'est pas continue`() {
        src.write("/Photos/big.bin", big, t1)
        val id = job(SyncMethod.SendThenDelete)
        cutUpload("big.bin", 4000, ::lost)
        sync(id)
        dst.write("/Backup/.big.bin.allsync-part", "0".repeat(4000), t1)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(big, dst.read("/Backup/big.bin"))
        assertNull(src.read("/Photos/big.bin"))
    }

    @Test
    fun `erreur passagere au milieu d'un fichier - le nouvel essai continue`() {
        src.write("/Photos/big.bin", big, t1)
        val id = job(SyncMethod.SendOnly)
        cutUpload("big.bin", 4000) { StorageException(StorageError.Io("bloc refusé")) }
        assertEquals(RunState.Success, sync(id).state)
        assertTrue("/Photos/big.bin" to 4000L in hooks.reads)
        assertEquals(big, dst.read("/Backup/big.bin"))
    }

    @Test
    fun `connexion perdue en lisant le distant - c'est le distant qui est nomme`() {
        dst.write("/Backup/a.txt", "A", t1)
        dst.write("/Backup/d/b.txt", "B", t1)
        for (method in listOf(SyncMethod.ReceiveOnly, SyncMethod.ReceiveMirror, SyncMethod.ReceiveThenDelete, SyncMethod.TwoWay)) {
            wrapped { storage, c ->
                if (storage == 1L) c else object : StorageClient by c {
                    override suspend fun openRead(path: String, offset: Long) = throw lost()
                }
            }
            assertEquals("$method", RunFailure.StorageUnreachable(2), sync(job(method)).failure)
        }
    }

    @Test
    fun `renommage final fait mais reponse perdue - compte comme fait, pas comme un conflit`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendThenDelete, SyncMethod.SendMirror)) {
            for (replaced in listOf(false, true)) {
                tearDownBase()
                setUpBase()
                src.write("/Photos/a.txt", "v2", t2)
                if (replaced) dst.write("/Backup/a.txt", "v1", t1)
                val id = job(method, ConflictPolicy.LocalWins, keepVersions = 0)
                var lostOnce = false
                wrapped { storage, c ->
                    if (storage == 1L) c else object : StorageClient by c {
                        override suspend fun rename(from: String, to: String, replace: Boolean) {
                            c.rename(from, to, replace)
                            if (to == "/Backup/a.txt" && !lostOnce) {
                                lostOnce = true
                                throw StorageException(StorageError.Io("réponse perdue"))
                            }
                        }
                    }
                }
                val out = sync(id)
                assertEquals("$method $replaced", RunState.Success, out.state)
                assertEquals("v2", dst.read("/Backup/a.txt"))
                assertEquals(1, run(out.runId).sent)
                assertEquals(method == SyncMethod.SendThenDelete, src.read("/Photos/a.txt") == null)
                assertTrue(dst.files.keys.none { "allsync" in it })
            }
        }
    }

    // ---- Pause -------------------------------------------------------------------------------------------------------

    @Test
    fun `longue pause au milieu d'un fichier - le transfert est ferme puis continue, sans erreur`() {
        val content = big.repeat(600) // 4,2 Mo : la pause est vue tous les 1 Mio
        for (resumeWrite in listOf(true, false)) {
            tearDownBase()
            setUpBase()
            if (!resumeWrite) dst = com.allsync.testing.MemoryStorage(destinationCaps().copy(resumeWrite = false)).also { mkdir(it, "/Backup") }
            src.write("/Photos/big.bin", content, t1)
            val control = RunControl()
            wrapped(pauseMs = 50)
            var open = 0
            hooks.upload = { c, path, stream, _, append ->
                open++
                if (open == 1) {
                    val half = stream.readNBytes(1_500_000)
                    c.upload(path, ByteArrayInputStream(half), append = append)
                    control.pause()
                    Thread {
                        Thread.sleep(400)
                        control.resume()
                    }.start()
                    stream.readAllBytes() // la pause ferme ici le transfert
                    fail("transfert laissé ouvert")
                }
                c.upload(path, stream, append = append)
            }
            hooks.reads.clear()
            val out = sync(job(SyncMethod.SendOnly), control = control)
            assertEquals(RunState.Success, out.state)
            assertEquals(0, run(out.runId).errors)
            assertEquals(content, dst.read("/Backup/big.bin"))
            assertEquals(if (resumeWrite) 1_500_000L else 0L, hooks.reads.last { it.first == "/Photos/big.bin" }.second)
        }
    }

    // ---- Place -------------------------------------------------------------------------------------------------------

    @Test
    fun `plus de place - le temporaire partiel est supprime`() {
        src.write("/Photos/big.bin", big, t1)
        cutUpload("big.bin", 4000) { StorageException(StorageError.NoSpace) }
        val out = sync(job(SyncMethod.SendOnly))
        assertEquals(RunState.Partial, out.state)
        assertTrue(dst.files.keys.none { "allsync" in it })
    }

    @Test
    fun `reception - les fichiers trop gros pour le telephone sont refuses sans rien ecrire, les petits passent`() {
        for (i in 1..4) dst.write("/Backup/a$i.bin", "x".repeat(20 shl 20), t1)
        dst.write("/Backup/z.txt", "Z", t1)
        src.space = SpaceInfo(freeBytes = 25L shl 20, totalBytes = 1L shl 30)
        hooks.upload = { c, path, stream, length, append ->
            assertTrue(path, "a" !in path.substringAfterLast("/.").substringBefore('.'))
            c.upload(path, stream, length, append)
        }
        val out = sync(job(SyncMethod.ReceiveOnly))
        assertEquals(RunState.Partial, out.state)
        assertEquals("Z", src.read("/Photos/z.txt"))
        assertEquals(List(4) { FileErrorKind.NoSpace.name }, runBlocking { db.runs().failedItems(out.runId) }.map { it.errorKind })
    }

    // ---- Dossiers dont la casse diffère --------------------------------------------------------------------------------

    /** Le téléphone est insensible à la casse, pas le NAS. */
    private fun phoneIgnoresCase() {
        src = com.allsync.testing.MemoryStorage(sourceCaps().copy(caseInsensitive = true))
        mkdir(src, "/photos")
        rebuildEngine()
    }

    @Test
    fun `nouveau fichier dans un dossier ecrit autrement en face - range dans le dossier existant`() {
        for (withPlan in listOf(false, true)) for (method in listOf(SyncMethod.SendOnly, SyncMethod.SendThenDelete, SyncMethod.TwoWay)) {
            tearDownBase()
            setUpBase()
            phoneIgnoresCase()
            dst.write("/Backup/Vacances/\u00C9t\u00E9/vieux.jpg", "V", t1)
            src.write("/photos/vacances/e\u0301t\u00E9/neuf.jpg", "N", t1) // autre casse, É décomposé
            src.write("/photos/vacances/e\u0301t\u00E9/sous/plus.jpg", "P", t1)
            val id = job(method, sourcePath = "/photos")
            val plan = if (withPlan) analyze(id) else null
            assertEquals("$method", RunState.Success, sync(id, plan = plan).state)
            assertEquals("N", dst.read("/Backup/Vacances/\u00C9t\u00E9/neuf.jpg"))
            assertEquals("P", dst.read("/Backup/Vacances/\u00C9t\u00E9/sous/plus.jpg"))
            assertEquals(setOf("Vacances"), dst.dirs.filter { it.startsWith("/Backup/") }.map { it.split('/')[2] }.toSet())
            assertEquals("$method", RunState.Success, sync(id).state)
        }
    }

    @Test
    fun `fichier modifie sur le distant entre l'analyse et la copie - le conflit porte le vrai nom et les deux versions`() {
        phoneIgnoresCase()
        dst.write("/Backup/DCIM/IMG_1.jpg", "v1", t1)
        val id = job(SyncMethod.TwoWay, sourcePath = "/photos")
        sync(id)
        dst.write("/Backup/DCIM/IMG_1.jpg", "v2", t2)
        val plan = analyze(id)
        dst.write("/Backup/DCIM/IMG_1.jpg", "v3 plus long", t3)
        src.write("/photos/dcim/img_1.jpg", "téléphone", t3)
        assertEquals(1, plan.toCopy)
        // CopyToSource : la source lue (distant) a changé, rien n'est touché. Puis l'envoi, avec la cible modifiée.
        sync(id, plan = plan)
        assertEquals("v3 plus long", dst.read("/Backup/DCIM/IMG_1.jpg"))
        assertEquals("téléphone", src.read("/photos/dcim/img_1.jpg"))
        assertEquals(RunState.Conflicts, sync(id).state)
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Local") }
        val send = analyze(id).let { p -> p.copy(actions = p.actions.map { it.copy(type = ActionType.CopyToDestination) }) }
        dst.write("/Backup/DCIM/IMG_1.jpg", "v4", t3 + 3_600_000)
        assertEquals(RunState.Conflicts, sync(id, plan = send).state)
        val c = conflicts(id).single()
        assertEquals("dcim/img_1.jpg", c.path)
        assertEquals(ConflictReason.ModifiedBothSides.name, c.reason)
        assertEquals(2L, c.dstSize)
        assertNull(c.choice)
    }

    @Test
    fun `un nouveau fichier du NAS au meme nom a la casse pres ne prend pas la place de celui deja synchronise`() {
        // Le NAS écrit comme le téléphone, ou avec sa propre casse depuis le début (l'intrus a alors le nom du téléphone).
        for ((synced, intruder) in listOf("photo.jpg" to "Photo.jpg", "photo.jpg" to "PHOTO.JPG", "Photo.jpg" to "photo.jpg")) {
            tearDownBase()
            setUpBase()
            phoneIgnoresCase()
            dst.write("/Backup/d/$synced", "ma photo", t1)
            val id = job(SyncMethod.TwoWay, sourcePath = "/photos")
            sync(id)
            dst.write("/Backup/d/$intruder", "rien à voir", t2)
            for (withPlan in listOf(true, false)) {
                val plan = analyze(id)
                assertEquals("$synced", 0, plan.toCopy)
                val out = sync(id, plan = plan.takeIf { withPlan })
                assertEquals("$synced", RunState.Partial, out.state)
                assertEquals("$synced", listOf("d/$intruder"), runBlocking { db.runs().failedItems(out.runId) }.map { it.path })
                assertEquals("$synced", "ma photo", src.read("/photos/d/photo.jpg"))
            }
            // Les suites du fichier synchronisé passent toujours, dans les deux sens.
            src.write("/photos/d/photo.jpg", "ma photo retouchée", t3)
            sync(id)
            assertEquals("$synced", "ma photo retouchée", dst.read("/Backup/d/$synced"))
            assertEquals("$synced", "rien à voir", dst.read("/Backup/d/$intruder"))
        }
    }

    @Test
    fun `deux noms a la casse pres, celui deja synchronise modifie sur le NAS - c'est lui qui est recu`() {
        phoneIgnoresCase()
        dst.write("/Backup/photo.jpg", "ma photo", t1)
        val id = job(SyncMethod.TwoWay, sourcePath = "/photos")
        sync(id)
        dst.write("/Backup/photo.jpg", "ma photo retouchée", t2)
        dst.write("/Backup/Photo.jpg", "rien à voir", t2)
        sync(id)
        assertEquals("ma photo retouchée", src.read("/photos/photo.jpg"))
    }

    // ---- Choix périmés -------------------------------------------------------------------------------------------------

    @Test
    fun `un choix ne s'applique pas a une situation que l'utilisateur n'a pas vue`() {
        src.write("/Photos/a.txt", "v1", t1)
        src.write("/Photos/autre.txt", "O", t1)
        val id = job(SyncMethod.TwoWay, keepVersions = 0)
        sync(id)
        src.write("/Photos/a.txt", "téléphone", t2)
        dst.write("/Backup/a.txt", "NAS", t2)
        assertEquals(RunState.Conflicts, sync(id).state)
        val plan = analyze(id)
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Remote") }
        dst.files.remove("/Backup/a.txt")
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("téléphone", src.read("/Photos/a.txt"))
        assertNull(conflicts(id).single().choice)

        // Même règle avec un plan d'analyse : le choix porte sur ce que montre maintenant la ligne, pas sur le plan.
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Remote") }
        sync(id, plan = plan)
        assertEquals("téléphone", src.read("/Photos/a.txt"))
        // Le même choix, sans changement depuis, est bien appliqué.
        assertEquals(RunState.Success, sync(id).state)
        assertNull(src.read("/Photos/a.txt"))
    }

    // ---- Plan de l'Analyse ---------------------------------------------------------------------------------------------

    @Test
    fun `plan de l'Analyse - un dossier illisible est aussi signale par la synchro`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/prive/b.txt", "B", t1)
        src.failNext["/Photos/prive"] = StorageError.AccessDenied("/Photos/prive")
        val id = job(SyncMethod.SendOnly)
        val out = sync(id, plan = analyze(id))
        assertEquals(RunState.Partial, out.state)
        assertEquals(listOf("prive"), runBlocking { db.runs().failedItems(out.runId) }.map { it.path })
    }

    @Test
    fun `suppressions confirmees - remplacent une execution interrompue au lieu d'etre refusees`() {
        repeat(150) { src.write("/Photos/f$it.txt", "x$it", t1) }
        val id = job(SyncMethod.SendMirror)
        sync(id)
        repeat(120) { src.files.remove("/Photos/f$it.txt") }
        src.write("/Photos/big.bin", big, t1)
        val control = RunControl()
        cutUpload("big.bin", 4000) {
            control.requestStop(StopReason.System)
            CancellationException("coupé")
        }
        runCatching { sync(id, plan = analyze(id).copy(deletionsConfirmed = true), control = control) }
        assertNotNull(runBlocking { db.runs().unfinishedForJob(id) })
        // Reprise automatique, confirmation perdue (ce moteur ne la garde pas) : le garde-fou reste, rien n'est supprimé.
        val plan = analyze(id).copy(deletionsConfirmed = true)
        assertEquals(RunState.Failed, sync(id, RunTrigger.Scheduled).state)
        assertEquals(150, tree(dst, "/Backup").keys.count { it.startsWith("f") })
        // Nouvelle interruption, puis plan confirmé alors qu'elle attend encore.
        cutUpload("big.bin", 4000) { CancellationException("coupé") }
        runCatching { sync(id, plan = plan) }
        assertNotNull(runBlocking { db.runs().unfinishedForJob(id) })
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id, plan = plan).state)
        assertTrue("le temporaire sert encore", "/Photos/big.bin" to 4000L in hooks.reads)
        assertEquals(31, tree(dst, "/Backup").size)
        assertNull(runBlocking { db.runs().unfinishedForJob(id) })
    }

    // ---- Temporaires des autres ------------------------------------------------------------------------------------------

    @Test
    fun `temporaires - les siens et les vieux sont nettoyes, pas ceux qu'un autre ecrit`() {
        wrapped(installId = "téléphone")
        src.write("/Photos/a.txt", "A", t1)
        dst.write("/Backup/recent.txt", "R", now)
        val id = job(SyncMethod.SendOnly)
        val tag = DefaultSyncEngine.ownerTag("téléphone", id)
        val day = 24 * 3_600_000L
        dst.write("/Backup/.moi.txt.$tag.allsync-part", "1", now)
        dst.write("/Backup/.autre.txt.0123abcd.allsync-part", "2", now - day)
        dst.write("/Backup/.vieux.txt.0123abcd.allsync-part", "3", now - 8 * day)
        dst.write("/Backup/.v04.txt.allsync-part", "4", now - day)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(
            setOf("/Backup/.autre.txt.0123abcd.allsync-part", "/Backup/.v04.txt.allsync-part"),
            dst.files.keys.filter { "allsync-part" in it }.toSet(),
        )
        assertFalse(DefaultSyncEngine.ownerTag("téléphone", id + 1) == tag)
        assertEquals(tag, DefaultSyncEngine.tempOwner(DefaultSyncEngine.tempName("x".repeat(300) + ".jpg", 255, tag)))
        assertEquals("a.b.jpg", DefaultSyncEngine.tempTarget(".a.b.jpg.$tag.allsync-part"))
    }

    @Test
    fun `echange d'un autre - remis seulement s'il manque encore apres l'attente, jamais pris pour une suppression`() {
        for (finished in listOf(true, false)) {
            tearDownBase()
            setUpBase()
            src.write("/Photos/a.txt", "v1", t1)
            src.write("/Photos/b.txt", "B", t1)
            val id = job(SyncMethod.TwoWay, ConflictPolicy.RemoteWins, keepVersions = 0)
            sync(id)
            dst.files["/Backup/.allsync-swap-0123abcd.1a2b-a.txt"] = dst.files.remove("/Backup/a.txt")!!
            var stats = 0
            wrapped(installId = "moi") { storage, c ->
                if (storage == 1L) c else object : StorageClient by c {
                    override suspend fun stat(path: String): RemoteEntry? {
                        // L'autre téléphone met son fichier en place pendant l'attente.
                        if (finished && path == "/Backup/a.txt" && ++stats == 2) dst.write(path, "v2 autre", t2)
                        return c.stat(path)
                    }
                }
            }
            assertEquals(RunState.Success, sync(id).state)
            assertEquals(if (finished) "v2 autre" else "v1", src.read("/Photos/a.txt"))
            assertEquals(finished, dst.files.keys.any { "allsync-swap" in it }) // laissé à son propriétaire
        }
    }

    @Test
    fun `analyse pendant l'echange d'un autre - le fichier remis entre-temps n'est pas compte supprime`() {
        src.write("/Photos/a.txt", "v1", t1)
        src.write("/Photos/b.txt", "B", t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        val file = dst.files.remove("/Backup/a.txt")!!
        dst.files["/Backup/.allsync-swap-0123abcd.1a2b-a.txt"] = file
        wrapped(installId = "moi") { storage, c ->
            if (storage == 1L) c else object : StorageClient by c {
                override suspend fun stat(path: String): RemoteEntry? {
                    if (path == "/Backup/a.txt") dst.files[path] = file
                    return c.stat(path)
                }
            }
        }
        assertEquals(0, analyze(id).toDelete)
    }

    @Test
    fun `reception puis suppression - la derniere copie possible d'un fichier n'est jamais nettoyee`() {
        // Coupure de courant : le renommage est perdu, le fichier du NAS déjà supprimé.
        dst.write("/Backup/autre.txt", "O", t1)
        src.write("/Photos/.video.mp4.allsync-part", "vidéo complète", t1)
        val id = job(SyncMethod.ReceiveThenDelete)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        assertEquals("vidéo complète", src.read("/Photos/.video.mp4.allsync-part"))
        assertEquals(".video.mp4.allsync-part", runBlocking { db.runs().failedItems(out.runId) }.single().path)
        // Le fichier existe encore d'un côté : le reste est un simple temporaire, nettoyé.
        src.write("/Photos/video.mp4", "vidéo complète", t1)
        assertEquals(RunState.Success, sync(id).state)
        assertNull(src.read("/Photos/.video.mp4.allsync-part"))
    }

    // ---- Parcours sans fin -----------------------------------------------------------------------------------------------

    @Test
    fun `arbre distant sans fond - la synchro echoue, rien n'est supprime`() {
        src.write("/Photos/a.txt", "A", t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        wrapped { storage, c ->
            if (storage == 1L) c else object : StorageClient by c {
                override suspend fun list(path: String) = listOf(RemoteEntry("$path/x", true))
            }
        }
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertTrue(out.failure.toString(), "parcours abandonné" in out.failure.toString())
        assertEquals("A", src.read("/Photos/a.txt"))
    }

    // ---- Noms longs mis de côté ------------------------------------------------------------------------------------------

    private val longNames = listOf("a".repeat(236) + ".txt", "é".repeat(118) + ".txt", "Phrase. " + "à".repeat(120))

    /** Le remplacement de [name] est coupé entre les deux renommages, et l'original ne peut pas être remis. */
    private fun cutBetweenRenames(target: Long, name: String) = wrapped { storage, c ->
        var cut = false
        if (storage != target) c else object : StorageClient by c {
            override suspend fun rename(from: String, to: String, replace: Boolean) {
                if (cut || to.endsWith("/$name") && "/.allsync-swap-" !in to) {
                    cut = true
                    throw lost()
                }
                c.rename(from, to, replace)
            }
        }
    }

    private fun noTraces(storage: com.allsync.testing.MemoryStorage) = assertTrue(
        storage.files.keys.toString(),
        storage.files.keys.none { "allsync-swap" in it || it.endsWith(".allsync-part") } && storage.dirs.none { "allsync-swap" in it },
    )

    private fun cutThenNextRun(method: SyncMethod, name: String, phoneSends: Boolean) {
        val (from, to) = if (phoneSends) src to dst else dst to src
        val (fromRoot, toRoot) = if (phoneSends) "/Photos" to "/Backup" else "/Backup" to "/Photos"
        from.write("$fromRoot/d/$name", "v1", t1)
        from.write("$fromRoot/b.txt", "B", t1)
        val id = job(method)
        rebuildEngine()
        assertEquals(RunState.Success, sync(id).state)
        from.write("$fromRoot/d/$name", "v2", t2)
        cutBetweenRenames(if (phoneSends) 2 else 1, name)
        assertEquals(RunState.Failed, sync(id).state)
        assertNull(to.read("$toRoot/d/$name"))
        assertTrue(to.files.any { (k, v) -> "allsync-swap" in k && k.endsWith("/$name") && v.bytes.decodeToString() == "v1" })

        rebuildEngine()
        val plan = analyze(id)
        assertEquals(0, plan.toDelete)
        assertTrue(plan.pendingRecovery)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(0, run(out.runId).deleted)
        assertEquals("v2", from.read("$fromRoot/d/$name"))
        assertEquals("v2", to.read("$toRoot/d/$name"))
        assertEquals(tree(from, fromRoot), tree(to, toRoot))
        assertEquals(1, versions(to, toRoot).size)
        noTraces(to)
        noTraces(from)
    }

    @Test
    fun `nom long coupe entre les deux renommages - double sens vers le NAS`() =
        longNames.forEach { reset(); cutThenNextRun(SyncMethod.TwoWay, it, true) }

    @Test
    fun `nom long coupe entre les deux renommages - double sens vers le telephone`() =
        longNames.forEach { reset(); cutThenNextRun(SyncMethod.TwoWay, it, false) }

    @Test
    fun `nom long coupe entre les deux renommages - miroir vers le NAS`() =
        longNames.forEach { reset(); cutThenNextRun(SyncMethod.SendMirror, it, true) }

    @Test
    fun `nom long coupe entre les deux renommages - miroir vers le telephone`() =
        longNames.forEach { reset(); cutThenNextRun(SyncMethod.ReceiveMirror, it, false) }

    private fun reset() {
        listOf(src to "/Photos", dst to "/Backup").forEach { (s, root) ->
            s.files.clear()
            s.dirs.removeAll { it.startsWith("$root/") }
        }
        runBlocking { db.jobs().all().forEach { db.jobs().delete(it.id) } }
    }

    /** Ce que la version 0.4 laissait : le nom d'échange raccourci, avec l'empreinte du nom entier. */
    private fun oldSwap(name: String) = DefaultSyncEngine.truncateName(".allsync-swap-1a2b3c4d-$name", 255)

    @Test
    fun `echange raccourci de la version 0-4 - remis sous son vrai nom`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror, SyncMethod.ReceiveMirror)) for (name in longNames) {
            reset()
            src.write("/Photos/$name", "v1", t1)
            src.write("/Photos/b.txt", "B", t1)
            dst.write("/Backup/$name", "v1", t1)
            dst.write("/Backup/b.txt", "B", t1)
            val id = job(method)
            assertEquals(RunState.Success, sync(id).state)
            val (s, root) = if (method == SyncMethod.ReceiveMirror) src to "/Photos" else dst to "/Backup"
            s.files["$root/${oldSwap(name)}"] = s.files.remove("$root/$name")!!
            assertEquals(0, analyze(id).toDelete)
            val out = sync(id)
            assertEquals(RunState.Success, out.state)
            assertEquals(0, run(out.runId).deleted)
            assertEquals("v1", src.read("/Photos/$name"))
            assertEquals("v1", dst.read("/Backup/$name"))
            noTraces(s)
        }
    }

    @Test
    fun `echange raccourci au nom incertain - laisse en place, signale, rien n'est copie ni supprime`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror, SyncMethod.ReceiveMirror)) {
            reset()
            val name = longNames[1]
            src.write("/Photos/$name", "v1", t1)
            src.write("/Photos/b.txt", "B", t1)
            dst.write("/Backup/b.txt", "B", t1)
            dst.write("/Backup/$name", "v1", t1)
            val id = job(method)
            assertEquals(RunState.Success, sync(id).state)
            // Même début, mais une autre fin que tous les fichiers connus.
            val swap = oldSwap("é".repeat(118) + "x.txt")
            val (s, root) = if (method == SyncMethod.ReceiveMirror) src to "/Photos" else dst to "/Backup"
            s.files["$root/$swap"] = s.files.remove("$root/$name")!!
            assertEquals(0, analyze(id).toDelete)
            val out = sync(id)
            assertEquals(RunState.Partial, out.state)
            assertEquals(swap, runBlocking { db.runs().failedItems(out.runId) }.single().path)
            assertEquals(0, run(out.runId).deleted)
            assertEquals("v1", s.read("$root/$swap"))
            assertNull(s.read("$root/$name"))
            val (other, otherRoot) = if (s === src) dst to "/Backup" else src to "/Photos"
            assertEquals("v1", other.read("$otherRoot/$name"))
        }
    }

    @Test
    fun `noms internes - toujours 255 octets au plus, meme accentues`() {
        val tag = DefaultSyncEngine.ownerTag("installation", 7)
        for (name in longNames + "é".repeat(127) + "😀".repeat(63) + ("x." + "é".repeat(126)) + "日".repeat(85)) {
            val temp = DefaultSyncEngine.tempName(name, 255, tag)
            assertTrue(temp, temp.toByteArray().size <= 255)
            assertTrue(GlobFilter.isInternal(temp))
            assertEquals(tag, DefaultSyncEngine.tempOwner(temp))
            assertFalse("�" in String(temp.toByteArray()) || "?" in String(temp.toByteArray()))
            // Le stockage de test refuse un nom de plus de 255 octets : temporaire, mise de côté et version passent.
            reset()
            src.write("/Photos/$name", "v1", t1)
            val id = job(SyncMethod.SendOnly)
            wrapped("installation")
            assertEquals(RunState.Success, sync(id).state)
            src.write("/Photos/$name", "v2", t2)
            assertEquals(RunState.Success, sync(id).state)
            assertEquals("v2", dst.read("/Backup/$name"))
            assertEquals(1, versions(dst, "/Backup").size)
            noTraces(dst)
        }
    }

    // ---- Blocs envoyés en avance ---------------------------------------------------------------------------------------

    @Test
    fun `temporaire troue apres une coupure - jamais continue d'apres sa seule taille`() {
        val block = 2 * 1024 * 1024
        val content = ByteArray(11 * block) { (it * 31 + it / 251).toByte() }
        src.files["/Photos/film.mp4"] = com.allsync.testing.MemoryStorage.File(content, t1)
        // Quatre blocs en vol, le premier jamais écrit : la taille le couvre pourtant.
        val holed = content.copyOf(10 * block).also { it.fill(0, 6 * block, 7 * block) }
        var done = false
        hooks.upload = { c, path, stream, length, append ->
            if (!done) {
                done = true
                stream.readNBytes(10 * block)
                c.upload(path, ByteArrayInputStream(holed), holed.size.toLong(), append)
                throw lost()
            }
            c.upload(path, stream, length, append)
        }
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Failed, sync(id).state)
        assertEquals(RunState.Success, sync(id).state)
        assertTrue(content.contentEquals(dst.files["/Backup/film.mp4"]!!.bytes))
    }

    // ---- Dossiers aux noms refusés ----------------------------------------------------------------------------------------

    @Test
    fun `dossier au nom refuse par l'autre cote - signale, jamais cree ailleurs ni supprime`() {
        dst = com.allsync.testing.MemoryStorage(com.allsync.storage.StorageCapabilities(atomicReplace = true, forbiddenNameChars = "\\:"))
        rebuildEngine()
        mkdir(dst, "/Backup/a")
        src.write("/Photos/a\\b/sous/f.txt", "F", t1)
        src.write("/Photos/ok.txt", "O", t1)
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror, SyncMethod.SendThenDelete)) {
            val id = job(method)
            repeat(2) {
                val out = sync(id)
                assertEquals("$method", RunState.Partial, out.state)
                val failed = runBlocking { db.runs().failedItems(out.runId) }
                assertTrue(failed.isNotEmpty() && failed.all { it.errorKind == FileErrorKind.NameNotAllowed.name })
                assertEquals("F", src.read("/Photos/a\\b/sous/f.txt"))
                assertTrue((dst.files.keys + dst.dirs).none { '\\' in it })
            }
        }
    }

    @Test
    fun `dossier au nom refuse deja dans l'etat - son absence en face n'est pas une suppression`() {
        dst = com.allsync.testing.MemoryStorage(com.allsync.storage.StorageCapabilities(atomicReplace = true))
        rebuildEngine()
        src.write("/Photos/a\\b/f.txt", "F", t1)
        src.write("/Photos/ok.txt", "O", t1)
        mkdir(dst, "/Backup")
        val id = job(SyncMethod.TwoWay)
        assertEquals(RunState.Success, sync(id).state)
        dst = com.allsync.testing.MemoryStorage(com.allsync.storage.StorageCapabilities(atomicReplace = true, forbiddenNameChars = "\\"))
        dst.write("/Backup/a/b/f.txt", "F", t1) // là où un serveur SMB l'avait vraiment mis
        dst.write("/Backup/ok.txt", "O", t1)
        rebuildEngine()
        assertEquals(0, analyze(id).toDelete)
        assertEquals(RunState.Partial, sync(id).state)
        assertEquals("F", src.read("/Photos/a\\b/f.txt"))
        assertEquals("F", dst.read("/Backup/a/b/f.txt"))
    }
}
