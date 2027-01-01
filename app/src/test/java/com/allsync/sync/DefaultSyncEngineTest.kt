package com.allsync.sync

import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.SyncMethod
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.ByteArrayInputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DefaultSyncEngineTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val t2 = t1 + 3_600_000
    private val t3 = t2 + 3_600_000

    // ---- Premier passage -------------------------------------------------------------------------------------------

    @Test
    fun `premiere synchro Envoyer uniquement copie tout, fixe les dates et enregistre l'etat`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        src.write("/Photos/2025/b.jpg", "BB", t2)
        mkdir(src, "/Photos/vide")
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "AAA", "2025/b.jpg" to "BB"), tree(dst, "/Backup"))
        assertEquals(t1, mtime(dst, "/Backup/a.jpg"))
        assertTrue("/Backup/vide" in dst.dirs)
        val r = run(out.runId)
        assertEquals(2, r.sent)
        assertEquals(5L, r.sentBytes)
        assertNotNull(r.endedAt)
        assertEquals(setOf("a.jpg", "2025", "2025/b.jpg", "vide"), states(id).map { it.key }.toSet())
        assertTrue(dst.files.keys.none { it.endsWith(".allsync-part") })
        assertEquals(out.runId, runBlocking { db.jobs().get(id)!!.lastRunId })
        assertTrue(runBlocking { db.runs().items(out.runId) }.isEmpty()) // seules les erreurs restent
    }

    @Test
    fun `deuxieme synchro sans changement ne transfere rien`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        src.write("/Photos/b.jpg", "B", t1)
        val id = job(SyncMethod.SendMirror)
        sync(id)
        hooks.reads.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertTrue(hooks.reads.isEmpty())
        val r = run(out.runId)
        assertEquals(0, r.sent)
        assertEquals(2, r.unchanged)
    }

    @Test
    fun `premiere synchro, fichiers identiques des deux cotes = etat enregistre sans copie`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        dst.write("/Backup/a.jpg", "AAA", t1 + 800) // dans la tolérance d'une seconde
        val id = job(SyncMethod.TwoWay)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertTrue(hooks.reads.isEmpty())
        assertEquals(listOf("a.jpg"), states(id).map { it.key })
    }

    @Test
    fun `premiere synchro a double sens = union, conflit si les deux different`() {
        src.write("/Photos/s.txt", "S", t1)
        dst.write("/Backup/d.txt", "D", t1)
        src.write("/Photos/x.txt", "S-x", t1)
        dst.write("/Backup/x.txt", "D-xx", t2)
        val id = job(SyncMethod.TwoWay)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals(mapOf("s.txt" to "S", "d.txt" to "D", "x.txt" to "S-x"), tree(src, "/Photos"))
        assertEquals(mapOf("s.txt" to "S", "d.txt" to "D", "x.txt" to "D-xx"), tree(dst, "/Backup"))
        val c = conflicts(id).single()
        assertEquals("x.txt", c.path)
        assertEquals(ConflictReason.ModifiedBothSides.name, c.reason)
        assertNull(c.choice)
        assertEquals(1, run(out.runId).conflicts)

        // L'utilisateur choisit le téléphone : la version NAS part dans .allsync/versions.
        runBlocking { db.conflicts().setChoice(c.id, "Local") }
        val again = sync(id)
        assertEquals(RunState.Success, again.state)
        assertEquals("S-x", dst.read("/Backup/x.txt"))
        assertEquals(1, versions(dst, "/Backup").size)
        assertTrue(versions(dst, "/Backup").single().startsWith("x.txt/x."))
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `la racine de destination est creee au premier passage seulement`() {
        src.write("/Photos/a.jpg", "A", t1)
        val id = job(SyncMethod.SendOnly, destinationPath = "/Nouveau/Dossier")
        val plan = analyze(id) // l'analyse n'écrit rien
        assertEquals(1, plan.toCopy)
        assertFalse("/Nouveau" in dst.dirs)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A", dst.read("/Nouveau/Dossier/a.jpg"))
        // Le dossier disparaît : on ne le recrée pas vide.
        dst.files.clear()
        dst.dirs.removeAll { it.startsWith("/Nouveau") }
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.FolderMissing(2, "/Nouveau/Dossier"), out.failure)
        assertFalse("/Nouveau" in dst.dirs)
    }

    @Test
    fun `racine source absente = dossier introuvable, rien n'est touche`() {
        dst.write("/Backup/a.jpg", "A", t1)
        val id = job(SyncMethod.SendMirror, sourcePath = "/Absent")
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.FolderMissing(1, "/Absent"), out.failure)
        assertEquals("A", dst.read("/Backup/a.jpg"))
        try {
            analyze(id)
            fail()
        } catch (e: StorageException) {
            assertTrue(e.error is StorageError.NotFound)
        }
    }

    // ---- Miroir ----------------------------------------------------------------------------------------------------

    private fun mirrorWithBase(): Long {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        src.write("/Photos/c.txt", "C", t1)
        val id = job(SyncMethod.SendMirror)
        assertEquals(RunState.Success, sync(id).state)
        return id
    }

    @Test
    fun `Envoi miroir propage creations, modifications et suppressions de la source`() {
        val id = mirrorWithBase()
        src.write("/Photos/new.txt", "N", t2)
        src.write("/Photos/a.txt", "A2", t2)
        src.files.remove("/Photos/b.txt")
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.txt" to "A2", "c.txt" to "C", "new.txt" to "N"), tree(dst, "/Backup"))
        assertEquals(1, run(out.runId).deleted)
        // Les versions écrasée (a) et supprimée (b) sont gardées.
        assertEquals(listOf("a.txt", "b.txt"), versions(dst, "/Backup").map { it.substringBefore('/') })
        assertFalse(states(id).any { it.key == "b.txt" })
    }

    @Test
    fun `Envoi miroir remplace une modification de la destination et supprime ce qu'elle seule a`() {
        val id = mirrorWithBase()
        dst.write("/Backup/a.txt", "modifié sur le NAS", t2)
        dst.write("/Backup/extra/x.txt", "X", t2)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.txt" to "A", "b.txt" to "B", "c.txt" to "C"), tree(dst, "/Backup"))
        assertFalse("/Backup/extra" in dst.dirs) // dossier supprimé après son contenu
        assertTrue(conflicts(id).isEmpty())
        assertEquals(2, versions(dst, "/Backup").size)
    }

    @Test
    fun `Envoi miroir recopie ce qui a ete supprime de la destination, et modifie des deux cotes = la source gagne`() {
        val id = mirrorWithBase()
        dst.files.remove("/Backup/b.txt")
        src.write("/Photos/c.txt", "C-src", t2)
        dst.write("/Backup/c.txt", "C-dst!", t3)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("B", dst.read("/Backup/b.txt"))
        assertEquals("C-src", dst.read("/Backup/c.txt"))
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `renommage ambigu, trois fichiers pareils = copie du nouveau nom et suppression de l'ancien`() {
        val id = mirrorWithBase()
        src.files.remove("/Photos/a.txt")
        src.write("/Photos/a-renomme.txt", "A", t1)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(setOf("a-renomme.txt", "b.txt", "c.txt"), tree(dst, "/Backup").keys)
    }

    // ---- Bidirectionnel --------------------------------------------------------------------------------------------

    private fun bidirWithBase(policy: ConflictPolicy = ConflictPolicy.Ask): Long {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        src.write("/Photos/c.txt", "C", t1)
        val id = job(SyncMethod.TwoWay, policy)
        assertEquals(RunState.Success, sync(id).state)
        return id
    }

    @Test
    fun `a double sens propage dans les deux sens, suppressions comprises`() {
        val id = bidirWithBase()
        src.write("/Photos/a.txt", "A-src", t2)
        dst.write("/Backup/b.txt", "B-dst", t2)
        dst.write("/Backup/nouveau.txt", "N", t2)
        src.files.remove("/Photos/c.txt")
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        val expected = mapOf("a.txt" to "A-src", "b.txt" to "B-dst", "nouveau.txt" to "N")
        assertEquals(expected, tree(src, "/Photos"))
        assertEquals(expected, tree(dst, "/Backup"))
        val r = run(out.runId)
        assertEquals(1, r.sent)
        assertEquals(2, r.received)
        assertEquals(1, r.deleted)
        // Supprimé côté destination → supprimé côté source, version gardée côté source.
        dst.files.remove("/Backup/a.txt")
        assertEquals(RunState.Success, sync(id).state)
        assertNull(src.read("/Photos/a.txt"))
        assertTrue(versions(src, "/Photos").any { it.startsWith("a.txt/") })
    }

    @Test
    fun `a double sens, conflit Me demander puis le plus recent gagne`() {
        val id = bidirWithBase()
        src.write("/Photos/a.txt", "A-src", t2)
        dst.write("/Backup/a.txt", "A-dst", t3)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("A-src", src.read("/Photos/a.txt"))
        assertEquals("A-dst", dst.read("/Backup/a.txt"))

        runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(conflictPolicy = ConflictPolicy.NewestWins.name)) }
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("A-dst", src.read("/Photos/a.txt"))
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `le plus recent gagne, dates egales = a trancher`() {
        val id = bidirWithBase(ConflictPolicy.NewestWins)
        src.write("/Photos/a.txt", "A-src", t2)
        dst.write("/Backup/a.txt", "A-dst!!", t2) // tailles différentes, même date
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals(1, conflicts(id).size)
    }

    @Test
    fun `Telephone gagne et Stockage gagne`() {
        val id = bidirWithBase(ConflictPolicy.LocalWins)
        src.write("/Photos/a.txt", "A-src", t2)
        dst.write("/Backup/a.txt", "A-dst", t3)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A-src", dst.read("/Backup/a.txt"))

        runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(conflictPolicy = ConflictPolicy.RemoteWins.name)) }
        src.write("/Photos/b.txt", "B-src", t3)
        dst.write("/Backup/b.txt", "B-dst", t2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("B-dst", src.read("/Photos/b.txt"))
    }

    @Test
    fun `Garder les deux renomme la version du stockage et la copie des deux cotes`() {
        val id = bidirWithBase(ConflictPolicy.KeepBoth)
        src.write("/Photos/a.txt", "A-src", t2)
        dst.write("/Backup/a.txt", "A-dst", t3)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        val renamed = tree(dst, "/Backup").keys.single { it.contains("conflit") }
        assertTrue(renamed, Regex("""a \(conflit \d{4}-\d{2}-\d{2} \d{4}\)\.txt""").matches(renamed))
        assertEquals("A-src", dst.read("/Backup/a.txt"))
        assertEquals("A-dst", dst.read("/Backup/$renamed"))
        assertEquals("A-dst", src.read("/Photos/$renamed"))
        assertEquals("A-src", src.read("/Photos/a.txt"))
        // Plus rien à faire ensuite.
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertTrue(hooks.reads.isEmpty())
    }

    @Test
    fun `supprime d'un cote et modifie de l'autre`() {
        val id = bidirWithBase()
        src.files.remove("/Photos/a.txt")
        dst.write("/Backup/a.txt", "A-dst", t2)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals(ConflictReason.DeletedOnOneSide.name, conflicts(id).single().reason)
        assertEquals("A-dst", dst.read("/Backup/a.txt"))

        // « Garder les deux » sur une suppression = on recopie la version restante.
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Both") }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A-dst", src.read("/Photos/a.txt"))

        // Téléphone gagne : la suppression côté téléphone est appliquée au NAS.
        runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(conflictPolicy = ConflictPolicy.LocalWins.name)) }
        src.files.remove("/Photos/b.txt")
        dst.write("/Backup/b.txt", "B-dst", t2)
        assertEquals(RunState.Success, sync(id).state)
        assertNull(dst.read("/Backup/b.txt"))
    }

    @Test
    fun `dossiers vides crees de chaque cote en a double sens, dossier fichier = conflit`() {
        val id = bidirWithBase()
        mkdir(src, "/Photos/vide-src")
        mkdir(dst, "/Backup/vide-dst")
        assertEquals(RunState.Success, sync(id).state)
        assertTrue("/Backup/vide-src" in dst.dirs)
        assertTrue("/Photos/vide-dst" in src.dirs)

        src.write("/Photos/z", "fichier", t2)
        dst.write("/Backup/z/dedans.txt", "D", t2)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("fichier", src.read("/Photos/z"))
        assertEquals("D", dst.read("/Backup/z/dedans.txt"))
        assertNull(src.read("/Photos/z/dedans.txt"))
    }

    @Test
    fun `disparu des deux cotes = etat oublie`() {
        val id = bidirWithBase()
        src.files.remove("/Photos/a.txt")
        dst.files.remove("/Backup/a.txt")
        assertEquals(RunState.Success, sync(id).state)
        assertFalse(states(id).any { it.key == "a.txt" })
    }

    // ---- Sauvegarde ------------------------------------------------------------------------------------------------

    @Test
    fun `Envoyer uniquement ne supprime jamais rien et n'ecrase pas une modification du stockage`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        src.write("/Photos/c.txt", "C", t1)
        val id = job(SyncMethod.SendOnly)
        sync(id)
        src.files.remove("/Photos/a.txt") // supprimé à la source
        dst.write("/Backup/b.txt", "B modifié sur le NAS", t2) // modifié à la destination seulement
        dst.write("/Backup/nas-seul.txt", "N", t2) // nouveau à la destination
        dst.files.remove("/Backup/c.txt") // supprimé à la destination
        val plan = analyze(id)
        assertTrue(plan.actions.none { it.type == ActionType.DeleteOnDestination || it.type == ActionType.DeleteOnSource })
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(
            mapOf("a.txt" to "A", "b.txt" to "B modifié sur le NAS", "nas-seul.txt" to "N", "c.txt" to "C"),
            tree(dst, "/Backup"),
        )
        assertEquals(mapOf("b.txt" to "B", "c.txt" to "C"), tree(src, "/Photos"))
        assertEquals(0, run(out.runId).deleted)
        assertFalse(states(id).any { it.key == "a.txt" })

        // La source change à son tour : modifié des deux côtés → à trancher, rien n'est écrasé.
        src.write("/Photos/b.txt", "B nouvelle", t3)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("B modifié sur le NAS", dst.read("/Backup/b.txt"))
        // Choix explicite « NAS » : copie vers le téléphone, même en Sauvegarde.
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Remote") }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("B modifié sur le NAS", src.read("/Photos/b.txt"))
    }

    @Test
    fun `copie seule - ce qui n'existe ou n'a change que du cote qui recoit n'est pas compte identique`() {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.ReceiveOnly)) {
            tearDownBase()
            setUpBase()
            for ((s, root) in listOf(src to "/Photos", dst to "/Backup")) {
                s.write("$root/pareil.txt", "P", t1)
                s.write("$root/b.txt", "B", t1)
            }
            val id = job(method)
            sync(id)
            val (receiver, root) = if (method == SyncMethod.SendOnly) dst to "/Backup" else src to "/Photos"
            receiver.write("$root/b.txt", "B modifié", t2)
            receiver.write("$root/seul.txt", "S", t1)
            val plan = analyze(id)
            assertEquals("$method", 1, plan.identical)
            assertEquals("$method", 3, plan.compared)
            val out = sync(id)
            assertEquals("$method", RunState.Success, out.state)
            assertEquals("$method", 1, run(out.runId).unchanged)
        }
    }

    @Test
    fun `Envoyer uniquement, Stockage gagne = rien`() {
        src.write("/Photos/b.txt", "B", t1)
        val id = job(SyncMethod.SendOnly, ConflictPolicy.RemoteWins)
        sync(id)
        src.write("/Photos/b.txt", "B-src", t2)
        dst.write("/Backup/b.txt", "B-dst", t3)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("B-src", src.read("/Photos/b.txt"))
        assertEquals("B-dst", dst.read("/Backup/b.txt"))
    }

    // ---- Filtres -----------------------------------------------------------------------------------------------------

    @Test
    fun `filtres - les fichiers filtres ne sont ni copies ni supprimes, meme en Envoi miroir`() {
        src.write("/Photos/a.jpg", "A", t1)
        src.write("/Photos/x.tmp", "T", t1)
        src.write("/Photos/cache/c.bin", "C", t1)
        src.write("/Photos/.allsync/versions/q.txt/q.1.txt", "autre job", t1)
        src.write("/Photos/.z.jpg.allsync-part", "partiel", t1)
        dst.write("/Backup/y.tmp", "Y", t1)
        dst.write("/Backup/cache/old.bin", "O", t1)
        val id = job(SyncMethod.SendMirror, exclude = "*.tmp\ncache/")
        val plan = analyze(id)
        assertEquals(1, plan.toCopy)
        assertEquals(0, plan.toDelete)
        // x.tmp, cache/ (source) ; y.tmp, cache/ (destination) : 3 clés
        assertEquals(mapOf("cache" to true, "x.tmp" to false, "y.tmp" to false), plan.ignoredFiles.associate { it.path to it.isDirectory })
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("a.jpg" to "A", "y.tmp" to "Y", "cache/old.bin" to "O"), tree(dst, "/Backup"))
        assertEquals("partiel", src.read("/Photos/.z.jpg.allsync-part")) // la source n'est pas écrite en Miroir
    }

    @Test
    fun `inclusion - seul ce qui correspond est synchronise`() {
        src.write("/Photos/2025/a.jpg", "A", t1)
        src.write("/Photos/2025/sous/b.jpg", "B", t1)
        src.write("/Photos/2024/c.jpg", "C", t1)
        src.write("/Photos/d.jpg", "D", t1)
        val id = job(SyncMethod.SendOnly, include = "2025/**")
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("2025/a.jpg" to "A", "2025/sous/b.jpg" to "B"), tree(dst, "/Backup"))
    }

    @Test
    fun `inclusion ajoutee apres coup - l'etat des fichiers encore synchronises reste, sous-dossiers compris`() {
        for (f in listOf("x/a.jpg", "x/b.jpg", "x/c.txt", "x/y/d.jpg")) src.write("/Photos/$f", f, t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(includeGlobs = "*.jpg")) }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(setOf("x/a.jpg", "x/b.jpg", "x/y/d.jpg"), states(id).map { it.key }.toSet())
        // Une suppression et une modification d'un seul côté passent comme avant : ni retour du fichier, ni conflit.
        src.files.remove("/Photos/x/a.jpg")
        src.write("/Photos/x/b.jpg", "retouchée", t2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("x/b.jpg" to "retouchée", "x/c.txt" to "x/c.txt", "x/y/d.jpg" to "x/y/d.jpg"), tree(dst, "/Backup"))
        assertNull(src.read("/Photos/x/a.jpg"))
    }

    // ---- Garde-fous ------------------------------------------------------------------------------------------------

    @Test
    fun `cote vide = dossier vide a confirmer, rien n'est supprime`() {
        val id = mirrorWithBase()
        src.files.clear()
        val out = sync(id, RunTrigger.Scheduled)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.FolderEmptied(1, "/Photos"), out.failure)
        assertEquals(3, tree(dst, "/Backup").size)
    }

    @Test
    fun `suppression massive refusee en automatique, acceptee depuis l'Analyse`() {
        repeat(150) { src.write("/Photos/f$it.txt", "x$it", t1) }
        val id = job(SyncMethod.SendMirror)
        assertEquals(RunState.Success, sync(id).state)
        repeat(120) { src.files.remove("/Photos/f$it.txt") }
        val auto = sync(id, RunTrigger.Scheduled)
        assertEquals(RunState.Failed, auto.state)
        assertTrue((auto.failure as RunFailure.Unexpected).message.startsWith("garde-fou"))
        assertEquals(150, tree(dst, "/Backup").size)
        // « Synchroniser » sans analyse : refusé aussi.
        assertEquals(RunState.Failed, sync(id, RunTrigger.Manual).state)
        val plan = analyze(id)
        assertEquals(120, plan.toDelete)
        // Plan gardé mais lancé ailleurs que depuis l'Analyse (bouton du Détail) : le garde-fou reste.
        assertEquals(RunState.Failed, sync(id, RunTrigger.Manual, plan).state)
        assertEquals(150, tree(dst, "/Backup").size)
        val confirmed = sync(id, RunTrigger.Manual, plan.copy(deletionsConfirmed = true))
        assertEquals(RunState.Success, confirmed.state)
        assertEquals(30, tree(dst, "/Backup").size)
        assertEquals(120, run(confirmed.runId).deleted)
    }

    @Test
    fun `Envoi miroir au premier passage sur un dossier deja rempli = refuse sans confirmation`() {
        src.write("/Photos/a.txt", "A", t1)
        dst.write("/Backup/autre1.txt", "1", t1)
        dst.write("/Backup/autre2.txt", "2", t1)
        val id = job(SyncMethod.SendMirror)
        assertEquals(RunState.Failed, sync(id).state)
        assertEquals(setOf("autre1.txt", "autre2.txt"), tree(dst, "/Backup").keys)
        val plan = analyze(id)
        assertEquals(2, plan.toDeleteOnRemote)
        assertEquals(RunState.Failed, sync(id, RunTrigger.Manual, plan).state)
        assertEquals(RunState.Success, sync(id, RunTrigger.Manual, plan.copy(deletionsConfirmed = true)).state)
        assertEquals(setOf("a.txt"), tree(dst, "/Backup").keys)
        assertEquals(2, versions(dst, "/Backup").size) // rien n'est perdu
    }

    @Test
    fun `un job invalide (deux dossiers sur le telephone) est refuse sans rien toucher`() {
        src.write("/Photos/a.txt", "A", t1)
        runBlocking {
            db.jobs().insert(
                com.allsync.data.db.JobEntity(
                    name = "Boucle", localStorageId = 1, localPath = "/Photos", remoteStorageId = 1,
                    remotePath = "/Photos/copie", method = "SendOnly", invalidReason = "BothOnPhone",
                ),
            )
        }.let { id ->
            val out = sync(id)
            assertEquals(RunState.Failed, out.state)
            assertEquals(com.allsync.data.model.RunFailure.Unexpected(com.allsync.data.model.RunFailure.JOB_INVALID), out.failure)
            assertEquals(0L, out.runId)
            assertEquals(setOf("a.txt"), tree(src, "/Photos").keys)
        }
    }

    // ---- Versions --------------------------------------------------------------------------------------------------

    @Test
    fun `on garde au plus N anciennes versions`() {
        src.write("/Photos/a.txt", "v0", t1)
        val id = job(SyncMethod.SendMirror, keepVersions = 2)
        sync(id)
        for (i in 1..4) {
            now += 60_000
            src.write("/Photos/a.txt", "v$i", t1 + i * 60_000)
            assertEquals(RunState.Success, sync(id).state)
        }
        assertEquals("v4", dst.read("/Backup/a.txt"))
        val kept = versions(dst, "/Backup")
        assertEquals(2, kept.size)
        assertEquals(setOf("v2", "v3"), kept.map { dst.read("/Backup/.allsync/versions/$it") }.toSet())
    }

    // ---- Empreintes et dates -----------------------------------------------------------------------------------------

    @Test
    fun `comparer par empreinte - meme contenu dates differentes = identiques, contenu different = conflit`() {
        src.write("/Photos/a.txt", "xyz", t1)
        dst.write("/Backup/a.txt", "xyz", t2)
        src.write("/Photos/b.txt", "abc", t1)
        dst.write("/Backup/b.txt", "abd", t1)
        val id = job(SyncMethod.TwoWay, compareByHash = true)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals(listOf("b.txt"), conflicts(id).map { it.path })
        assertNotNull(states(id).single { it.key == "a.txt" }.srcHash)
    }

    @Test
    fun `comparer par empreinte - copie verifiee et empreinte memorisee`() {
        src.write("/Photos/a.txt", "contenu", t1)
        val id = job(SyncMethod.SendOnly, compareByHash = true)
        assertEquals(RunState.Success, sync(id).state)
        val st = states(id).single()
        assertEquals(st.srcHash, st.dstHash)
        assertEquals(64, st.srcHash!!.length)
    }

    // ---- Reprise, arrêt, pause ---------------------------------------------------------------------------------------

    @Test
    fun `reprise apres coupure au milieu d'une copie, sans recopier`() {
        val big = "0123456789".repeat(1000)
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/big.bin", big, t1)
        rebuildEngine(transfers = 1) // a.txt finie quand big.bin est coupée
        val id = job(SyncMethod.SendOnly)
        val control = RunControl()
        hooks.upload = { c, path, stream, _, _ ->
            if (path.endsWith(".big.bin.allsync-part")) {
                val part = stream.readNBytes(4000)
                c.upload(path, ByteArrayInputStream(part))
                control.requestStop(StopReason.System)
                throw CancellationException("coupé")
            }
            c.upload(path, stream)
        }
        try {
            sync(id, control = control)
            fail("annulation attendue")
        } catch (e: CancellationException) {
            // attendu
        }
        val interrupted = runBlocking { db.runs().unfinishedForJob(id) }!!
        assertEquals(RunState.Interrupted.name, interrupted.state)
        assertEquals(4000, dst.files["/Backup/.big.bin.allsync-part"]!!.bytes.size)
        assertEquals("A", dst.read("/Backup/a.txt"))

        hooks.upload = null
        hooks.reads.clear()
        val out = sync(id)
        assertEquals(interrupted.id, out.runId)
        assertEquals(RunState.Success, out.state)
        assertEquals(big, dst.read("/Backup/big.bin"))
        // La fin du temporaire est comparée à la source, puis la copie continue après.
        assertEquals(
            listOf("/Photos/big.bin" to 0L, "/Backup/.big.bin.allsync-part" to 0L, "/Photos/big.bin" to 4000L),
            hooks.reads.toList(),
        )
        assertTrue(dst.files.keys.none { it.endsWith(".allsync-part") })
        val r = run(out.runId)
        assertEquals(2, r.sent)
        assertEquals(RunTrigger.Manual.name, r.trigger)
    }

    @Test
    fun `reprise - source modifiee depuis la coupure = copie refaite depuis le debut`() {
        src.write("/Photos/big.bin", "0".repeat(10_000), t1)
        val id = job(SyncMethod.SendOnly)
        val control = RunControl()
        hooks.upload = { c, path, stream, _, _ ->
            if (path.endsWith(".big.bin.allsync-part")) {
                c.upload(path, ByteArrayInputStream(stream.readNBytes(4000)))
                control.requestStop(StopReason.System)
                throw CancellationException("coupé")
            }
            c.upload(path, stream)
        }
        runCatching { sync(id, control = control) }
        assertEquals(4000, dst.files["/Backup/.big.bin.allsync-part"]!!.bytes.size)

        // Même taille, autre contenu, autre date : le début du temporaire ne correspond plus.
        src.write("/Photos/big.bin", "1".repeat(10_000), t2)
        hooks.upload = null
        hooks.reads.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("1".repeat(10_000), dst.read("/Backup/big.bin"))
        assertEquals(listOf("/Photos/big.bin" to 0L), hooks.reads.toList())
        assertTrue(dst.files.keys.none { it.endsWith(".allsync-part") })
    }

    @Test
    fun `arret par l'utilisateur = annulee, hors historique, deja copie garde`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        src.write("/Photos/c.txt", "C", t1)
        rebuildEngine(transfers = 1) // c.txt pas commencé
        val id = job(SyncMethod.SendOnly)
        val control = RunControl()
        hooks.upload = { c, path, stream, _, _ ->
            if (path.endsWith(".b.txt.allsync-part")) {
                control.requestStop(StopReason.User)
                throw CancellationException("arrêt")
            }
            c.upload(path, stream)
        }
        runCatching { sync(id, control = control) }
        val cancelled = run(1)
        assertEquals(RunState.Cancelled.name, cancelled.state)
        assertNotNull(cancelled.endedAt)
        assertNull(runBlocking { db.runs().unfinishedForJob(id) })
        assertEquals(mapOf("a.txt" to "A"), tree(dst, "/Backup"))
        hooks.upload = null
        hooks.reads.clear()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(setOf("/Photos/b.txt", "/Photos/c.txt"), hooks.reads.map { it.first }.toSet())
    }

    @Test
    fun `pause entre deux fichiers puis reprise`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        rebuildEngine(transfers = 1) // sinon le deuxième est déjà parti : voir EngineParallelTest
        val id = job(SyncMethod.SendOnly)
        val control = RunControl()
        val seen = CopyOnWriteArrayList<String>()
        val listener = SyncListener { p ->
            if (p.phase == SyncPhase.Transferring && p.doneFiles == 1 && !control.paused.value && seen.isEmpty()) {
                seen += "pause"
                control.pause()
                Thread {
                    Thread.sleep(300)
                    seen += runBlocking { db.runs().get(p.runId)!!.state }
                    control.resume()
                }.start()
            }
        }
        val out = sync(id, control = control, listener = listener)
        assertEquals(RunState.Success, out.state)
        assertEquals(listOf("pause", "Paused"), seen.toList())
        assertEquals(2, tree(dst, "/Backup").size)
    }

    @Test
    fun `avancement - fichiers, octets et activite`() {
        src.write("/Photos/a.txt", "AAAA", t1)
        src.write("/Photos/b.txt", "BB", t1)
        rebuildEngine(transfers = 1) // l'ordre de l'activité
        val id = job(SyncMethod.SendOnly)
        val events = CopyOnWriteArrayList<SyncProgress>()
        val out = sync(id, listener = { events += it })
        val last = events.last()
        assertEquals(out.runId, last.runId)
        assertEquals(2, last.totalFiles)
        assertEquals(2, last.doneFiles)
        assertEquals(6L, last.totalBytes)
        assertEquals(6L, last.doneBytes)
        assertEquals(listOf("b.txt", "a.txt"), last.recent.map { it.fileName })
        assertTrue(events.any { it.phase == SyncPhase.Scanning })
        assertTrue(events.any { it.phase == SyncPhase.Comparing })
    }

    // ---- Erreurs ---------------------------------------------------------------------------------------------------

    @Test
    fun `erreur sur un fichier = les autres passent, synchro partielle`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        dst.failNext["/Backup/.b.txt.allsync-part"] = StorageError.AccessDenied("/Backup/.b.txt.allsync-part")
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        assertEquals("A", dst.read("/Backup/a.txt"))
        val failed = runBlocking { db.runs().failedItems(out.runId) }.single()
        assertEquals("b.txt", failed.path)
        assertEquals(FileErrorKind.AccessDenied.name, failed.errorKind)
        assertEquals(FileErrorKind.AccessDenied.name, run(out.runId).mainErrorKind)
        assertEquals(RunState.Success, sync(id).state) // l'erreur ne revient pas
        assertEquals("B", dst.read("/Backup/b.txt"))
    }

    @Test
    fun `erreur passagere = nouvel essai`() {
        src.write("/Photos/a.txt", "A", t1)
        dst.failNext["/Backup/.a.txt.allsync-part"] = StorageError.Io("coupure")
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A", dst.read("/Backup/a.txt"))
    }

    @Test
    fun `certificat d'une autre adresse = echec a part, rien de transfere et stockage a verifier`() {
        src.write("/Photos/a.txt", "A", t1)
        val id = job(SyncMethod.SendOnly)
        dst.failNext["/"] = StorageError.TlsError(names = listOf("nas.exemple.fr"))
        assertEquals(RunFailure.CertificateMismatch(2, listOf("nas.exemple.fr")), sync(id).failure)
        assertEquals("IdentityUnknown", runBlocking { db.storages().get(2) }!!.status)
        assertNull(dst.read("/Backup/a.txt"))
    }

    @Test
    fun `stockage injoignable = echec et stockage hors ligne`() {
        src.write("/Photos/a.txt", "A", t1)
        dst.offline = true
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.StorageUnreachable(2), out.failure)
        val s = runBlocking { db.storages().get(2) }!!
        assertEquals("Offline", s.status)
        assertNotNull(s.offlineSince)
        assertNull(runBlocking { db.jobs().get(id) }!!.lastSuccessAt)
        try {
            analyze(id)
            fail()
        } catch (e: StorageException) {
            assertTrue(e.error is StorageError.Unreachable)
        }
        dst.offline = false
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("Online", runBlocking { db.storages().get(2) }!!.status)
    }

    @Test
    fun `plus de place trois fois de suite = arret`() {
        repeat(5) { src.write("/Photos/f$it.txt", "12345", t1) }
        dst.space = SpaceInfo(freeBytes = 2, totalBytes = 100)
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.NoSpace(2), out.failure)
        assertEquals(3, runBlocking { db.runs().failedItems(out.runId) }.size)
    }

    // ---- Analyse puis synchro ----------------------------------------------------------------------------------------

    @Test
    fun `choix fait apres l'analyse applique avec le plan de l'analyse`() {
        src.write("/Photos/a.txt", "S", t1)
        dst.write("/Backup/a.txt", "DD", t2)
        val id = job(SyncMethod.TwoWay)
        val plan = analyze(id)
        assertEquals(1, plan.conflicts.size)
        assertEquals(1, conflicts(id).size)
        assertEquals("DD", dst.read("/Backup/a.txt")) // l'analyse ne touche à rien
        runBlocking { db.conflicts().setChoice(plan.conflicts.single().id, "Both") }
        val out = sync(id, RunTrigger.Manual, plan)
        assertEquals(RunState.Success, out.state)
        assertEquals(2, tree(dst, "/Backup").size)
        assertEquals(2, tree(src, "/Photos").size)
    }

    @Test
    fun `fichier modifie entre l'analyse et la synchro = laisse tel quel et signale`() {
        src.write("/Photos/a.txt", "A", t1)
        val id = job(SyncMethod.SendOnly)
        sync(id)
        src.write("/Photos/a.txt", "A2", t2)
        val plan = analyze(id)
        assertEquals(1, plan.toCopy)
        dst.write("/Backup/a.txt", "modifié pendant ce temps", t3)
        val out = sync(id, RunTrigger.Manual, plan)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals("modifié pendant ce temps", dst.read("/Backup/a.txt"))
    }

    // ---- Restes d'une exécution précédente -----------------------------------------------------------------------------

    @Test
    fun `temporaire oublie supprime, echange interrompu remis en place`() {
        src.write("/Photos/a.txt", "S", t1)
        dst.write("/Backup/.vieux.txt.allsync-part", "partiel", t1)
        dst.write("/Backup/.allsync-swap-1a2b3c4d-a.txt", "original", t1)
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state) // l'original revenu diffère de la source
        assertEquals("original", dst.read("/Backup/a.txt"))
        assertTrue(dst.files.keys.none { it.contains("allsync-part") || it.contains("allsync-swap") })
    }

    // ---- Régressions (revue adverse) -----------------------------------------------------------------------------------

    @Test
    fun `remplacement coupe apres mise de cote de l'ancien = remis en place, rien n'est perdu`() {
        src.write("/Photos/a.txt", "v1", t1)
        val id = job(SyncMethod.TwoWay, policy = ConflictPolicy.LocalWins)
        sync(id)
        dst.write("/Backup/a.txt", "modif NAS", t2) // à copier vers le téléphone
        // Le temporaire est écrit, l'original du téléphone mis de côté, puis la connexion tombe avant la mise en place.
        val phone = src.client()
        var cut = false
        val failing = object : com.allsync.storage.StorageClient by phone {
            override suspend fun rename(from: String, to: String, replace: Boolean) {
                if (cut || from.endsWith(".a.txt.allsync-part")) {
                    cut = true
                    throw StorageException(StorageError.Unreachable("coupure"))
                }
                phone.rename(from, to, replace)
            }
        }
        engine = DefaultSyncEngine(db, object : com.allsync.storage.StorageClientFactory {
            override suspend fun create(storage: com.allsync.data.model.Storage, secret: com.allsync.storage.StorageSecret?) =
                if (storage.id == 1L) failing else dst.client()
        }, { now }, listOf(0L, 0L))
        assertEquals(RunState.Failed, sync(id).state)
        rebuildEngine()
        // Prochaine synchro : l'original revient, puis la modification du NAS est recopiée ; rien n'est supprimé.
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("modif NAS", src.read("/Photos/a.txt"))
        assertEquals("modif NAS", dst.read("/Backup/a.txt"))
        assertEquals(0, run(out.runId).deleted)
        assertTrue(src.files.keys.none { it.contains("allsync-swap") || it.endsWith(".allsync-part") })
    }

    @Test
    fun `echange interrompu - le plan de l'Analyse n'est pas reutilise et rien n'est supprime`() {
        src.write("/Photos/a.txt", "v1", t1)
        val id = job(SyncMethod.TwoWay, policy = ConflictPolicy.RemoteWins, keepVersions = 0)
        sync(id)
        // Modifié sur le téléphone, puis remplacement coupé côté NAS : l'original est en .allsync-swap-*, a.txt absent.
        src.write("/Photos/a.txt", "modif téléphone", t2)
        dst.files.remove("/Backup/a.txt")?.let { dst.files["/Backup/.allsync-swap-0badc0de-a.txt"] = it }
        dst.write("/Backup/.a.txt.allsync-part", "modif téléphone", t2)
        val plan = analyze(id)
        assertEquals(0, plan.toDelete) // l'original compte comme présent
        assertTrue(plan.pendingRecovery)
        val out = sync(id, RunTrigger.Manual, plan.copy(deletionsConfirmed = true))
        assertEquals(RunState.Success, out.state)
        assertEquals("modif téléphone", src.read("/Photos/a.txt"))
        assertEquals("modif téléphone", dst.read("/Backup/a.txt"))
    }

    @Test
    fun `fichier contre dossier - un choix ne le resout pas, il reste a trancher`() {
        src.write("/Photos/X", "fichier", t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        src.files.remove("/Photos/X")
        src.write("/Photos/X/p.jpg", "photo", t2)
        assertEquals(RunState.Conflicts, sync(id).state)
        val c = conflicts(id).single()
        runBlocking { db.conflicts().setChoice(c.id, "Local") }
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals(1, run(out.runId).conflicts)
        assertNull(conflicts(id).single().choice)
        // Même chose avec le plan d'une analyse, choix fait après coup.
        val plan = analyze(id)
        runBlocking { db.conflicts().setChoice(plan.conflicts.single().id, "Remote") }
        assertEquals(RunState.Conflicts, sync(id, RunTrigger.Manual, plan.copy(deletionsConfirmed = true)).state)
        assertNull(conflicts(id).single().choice)
    }

    @Test
    fun `anciennes versions - la plus recente est gardee meme dans la meme seconde`() {
        src.write("/Photos/a.txt", "v1", t1)
        val id = job(SyncMethod.SendMirror, keepVersions = 1)
        sync(id)
        src.write("/Photos/a.txt", "v2", t2)
        sync(id) // version « v1 »
        src.write("/Photos/a.txt", "v3", t3)
        sync(id) // version « v2 », même horodatage (horloge figée) : suffixe -2
        val kept = versions(dst, "/Backup")
        assertEquals(1, kept.size)
        assertEquals("v2", dst.read("/Backup/.allsync/versions/" + kept.single()))
    }

    @Test
    fun `sous-dossier illisible signale comme erreur de fichier`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/prive/b.txt", "B", t1)
        src.failNext["/Photos/prive"] = StorageError.AccessDenied("/Photos/prive")
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        val errors = runBlocking { db.runs().failedItems(out.runId) }
        assertEquals(listOf("prive"), errors.map { it.path })
        assertEquals(FileErrorKind.AccessDenied.name, errors.single().errorKind)
    }

    @Test
    fun `reglages du job changes pendant la synchro = arret sans ecrire l'ancien etat`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        rebuildEngine(transfers = 1) // b.txt pas commencé ; à plusieurs : EngineParallelTest
        val id = job(SyncMethod.TwoWay)
        hooks.upload = { c, path, stream, _, _ ->
            c.upload(path, stream)
            if (path.endsWith(".a.txt.allsync-part")) {
                // L'utilisateur choisit un autre dossier de destination pendant la copie.
                val j = db.jobs().get(id)!!
                db.jobs().upsert(j.copy(remotePath = "/Autre"))
                db.fileStates().clear(id)
            }
        }
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertTrue(states(id).none { it.key == "b.txt" })
        assertEquals(null, dst.read("/Backup/b.txt"))
    }
}
