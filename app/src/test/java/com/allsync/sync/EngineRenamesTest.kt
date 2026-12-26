package com.allsync.sync

import com.allsync.data.db.DELETIONS_TO_REVIEW
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.testing.MemoryStorage
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val T1 = 1_766_100_000_000L
private const val HOUR = 3_600_000L

/** Outils des tests de renommage : déplacer un fichier, et intervenir sur les renommages du moteur. */
abstract class RenameTestBase : EngineTestBase() {
    protected fun move(storage: MemoryStorage, from: String, to: String) = runBlocking {
        storage.client().run {
            mkdirs(to.substringBeforeLast('/'))
            rename(from, to)
        }
    }

    /** Fichiers envoyés, des deux côtés, pendant [block]. */
    protected fun uploads(block: () -> Unit): Int {
        var n = 0
        hooks.upload = { c, path, stream, length, append -> n++; c.upload(path, stream, length, append) }
        block()
        hooks.upload = null
        return n
    }

    /** [rename] remplace le renommage des clients (stockage, client, ancien, nouveau). */
    protected fun onRename(
        confirmations: ConfirmedDeletions? = null,
        rename: suspend (Long, StorageClient, String, String) -> Unit,
    ) {
        val inner = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                val c = inner.create(storage, secret)
                return object : StorageClient by c {
                    override suspend fun rename(from: String, to: String, replace: Boolean) =
                        if (replace || "allsync" in from + to) c.rename(from, to, replace) else rename(storage.id, c, from, to)
                }
            }
        }, { now }, listOf(0L, 0L), confirmations = confirmations)
    }

    /** Tout est à jour : plus rien à faire, aucun conflit, l'état connaît exactement [paths]. */
    protected fun settled(id: Long, vararg paths: String) {
        val plan = analyze(id)
        assertEquals("${plan.actions}", 0, plan.actions.count { it.type != ActionType.RecordState })
        assertTrue(plan.conflicts.isEmpty())
        assertEquals(paths.toSet(), states(id).filter { !it.isDirectory }.map { it.path }.toSet())
        assertTrue((src.files.keys + dst.files.keys).none { "allsync-" in it })
    }
}

/** Renommages reconnus d'un côté et refaits de l'autre, sans recopie. */
class EngineRenamesTest : RenameTestBase() {
    /** Trois fichiers, déjà synchronisés. */
    private fun synced(method: SyncMethod, hash: Boolean = false, keepVersions: Int = 5): Long {
        val from = if (method == SyncMethod.ReceiveMirror) dst to "/Backup" else src to "/Photos"
        from.first.write("${from.second}/a.jpg", "contenu A", T1)
        from.first.write("${from.second}/b.jpg", "contenu B plus long", T1 + HOUR)
        from.first.write("${from.second}/Album/c.jpg", "contenu C encore plus long", T1 + 2 * HOUR)
        val id = job(method, compareByHash = hash, keepVersions = keepVersions)
        assertEquals(RunState.Success, sync(id).state)
        return id
    }

    private fun same() = assertEquals(tree(src, "/Photos"), tree(dst, "/Backup"))

    // ---- Les trois méthodes, les deux sens ----------------------------------------------------------------------------

    private fun renamedFrom(phone: Boolean, method: SyncMethod, hash: Boolean = false) {
        val id = synced(method, hash)
        val (storage, root) = if (phone) src to "/Photos" else dst to "/Backup"
        move(storage, "$root/a.jpg", "$root/Vacances/été.jpg")
        val plan = analyze(id)
        assertEquals(if (phone) 1 to 0 else 0 to 1, plan.toRenameOnRemote to plan.toRenameOnLocal)
        assertEquals(0, plan.toCopy)
        assertEquals(0, plan.toDelete)
        assertEquals(0L, plan.bytesToTransfer)
        var out: SyncOutcome? = null
        assertEquals(0, uploads { out = sync(id) })
        assertEquals(RunState.Success, out!!.state)
        val run = run(out!!.runId)
        assertEquals(1, run.renamed)
        assertEquals(listOf(0, 0, 0, 0), listOf(run.sent, run.received, run.deleted, run.errors))
        assertEquals(setOf("Vacances/été.jpg", "b.jpg", "Album/c.jpg"), tree(src, "/Photos").keys)
        same()
        assertEquals("contenu A", dst.read("/Backup/Vacances/été.jpg"))
        assertEquals(T1, mtime(if (phone) dst else src, if (phone) "/Backup/Vacances/été.jpg" else "/Photos/Vacances/été.jpg"))
        assertTrue(versions(dst, "/Backup").isEmpty() && versions(src, "/Photos").isEmpty())
        settled(id, "Vacances/été.jpg", "b.jpg", "Album/c.jpg")
    }

    @Test fun `double sens - renomme et deplace sur le telephone`() = renamedFrom(phone = true, SyncMethod.TwoWay)
    @Test fun `double sens - renomme et deplace sur le stockage`() = renamedFrom(phone = false, SyncMethod.TwoWay)
    @Test fun `envoi miroir - renomme et deplace sur le telephone`() = renamedFrom(phone = true, SyncMethod.SendMirror)
    @Test fun `reception miroir - renomme et deplace sur le stockage`() = renamedFrom(phone = false, SyncMethod.ReceiveMirror)
    @Test fun `avec l'empreinte - telephone`() = renamedFrom(phone = true, SyncMethod.TwoWay, hash = true)
    @Test fun `avec l'empreinte - stockage`() = renamedFrom(phone = false, SyncMethod.ReceiveMirror, hash = true)

    @Test
    fun `apres un renommage, l'empreinte reste connue - un second est encore reconnu`() {
        val id = synced(SyncMethod.TwoWay, hash = true)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        sync(id)
        assertTrue(states(id).filter { !it.isDirectory }.all { it.srcHash != null && it.srcHash == it.dstHash })
        move(dst, "/Backup/a2.jpg", "/Backup/a3.jpg")
        assertEquals(1, run(sync(id).runId).renamed)
        same()
    }

    @Test
    fun `le cote qui recoit un miroir - un fichier renomme la revient a son nom, comme avant`() {
        val id = synced(SyncMethod.SendMirror)
        move(dst, "/Backup/a.jpg", "/Backup/autre.jpg")
        assertEquals(0, analyze(id).toRename())
        sync(id)
        assertEquals(setOf("a.jpg", "b.jpg", "Album/c.jpg"), tree(dst, "/Backup").keys)
        assertTrue("Album/c.jpg" in tree(src, "/Photos"))
    }

    @Test
    fun `copie seule et puis supprimer - jamais de renommage, les anciens fichiers ne sont pas touches`() {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.SendThenDelete, SyncMethod.ReceiveOnly, SyncMethod.ReceiveThenDelete)) {
            src.files.clear()
            dst.files.clear()
            val sends = method == SyncMethod.SendOnly || method == SyncMethod.SendThenDelete
            val (from, root) = if (sends) src to "/Photos" else dst to "/Backup"
            from.write("$root/a.jpg", "contenu A", T1)
            val id = job(method)
            sync(id)
            from.files.remove("$root/a.jpg")
            from.write("$root/z.jpg", "contenu A", T1)
            assertEquals("$method", 0, analyze(id).toRename())
            assertEquals("$method", 0, run(sync(id).runId).renamed)
            val received = if (sends) tree(dst, "/Backup") else tree(src, "/Photos")
            assertEquals("$method", setOf("a.jpg", "z.jpg"), received.keys)
        }
    }

    // ---- Dossiers -----------------------------------------------------------------------------------------------------

    @Test
    fun `dossier renomme - ses fichiers sont renommes, l'ancien dossier s'en va sans compter comme suppression`() {
        for (phone in listOf(true, false)) {
            src.files.clear(); dst.files.clear()
            val (storage, root) = if (phone) src to "/Photos" else dst to "/Backup"
            // Une rafale : même taille, même date ; chacun retrouve le sien par son nom.
            repeat(5) { src.write("/Photos/Été/sous/r$it.jpg", "rafale $it", T1) }
            src.write("/Photos/Été/x.jpg", "autre", T1 + HOUR)
            val id = job(SyncMethod.TwoWay)
            sync(id)
            move(storage, "$root/Été", "$root/Vacances 2026")
            var out: SyncOutcome? = null
            assertEquals(0, uploads { out = sync(id) })
            assertEquals(6, run(out!!.runId).renamed)
            assertEquals(0, run(out!!.runId).deleted)
            same()
            assertEquals("rafale 3", dst.read("/Backup/Vacances 2026/sous/r3.jpg"))
            assertEquals("rafale 3", src.read("/Photos/Vacances 2026/sous/r3.jpg"))
            assertTrue((src.dirs + dst.dirs).none { "Été" in it })
            settled(id, *(0..4).map { "Vacances 2026/sous/r$it.jpg" }.toTypedArray(), "Vacances 2026/x.jpg")
            runBlocking { db.jobs().delete(id) }
            src.dirs.removeAll { "Vacances" in it }; dst.dirs.removeAll { "Vacances" in it }
        }
    }

    @Test
    fun `dossier renomme avec un fichier filtre dedans - l'ancien dossier reste avec lui`() {
        src.write("/Photos/D/a.jpg", "contenu A", T1)
        val id = job(SyncMethod.SendMirror, exclude = "*.tmp")
        sync(id)
        dst.write("/Backup/D/garde.tmp", "T", T1)
        move(src, "/Photos/D", "/Photos/E")
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(setOf("E/a.jpg", "D/garde.tmp"), tree(dst, "/Backup").keys)
    }

    @Test
    fun `inclusion par extension - le dossier du nouveau nom, absent du plan, est cree`() {
        src.write("/Photos/a.jpg", "contenu A", T1)
        val id = job(SyncMethod.TwoWay, include = "*.jpg")
        sync(id)
        move(src, "/Photos/a.jpg", "/Photos/X/Y/a.jpg")
        assertEquals(1, run(sync(id).runId).renamed)
        assertEquals(setOf("X/Y/a.jpg"), tree(dst, "/Backup").keys)
    }

    // ---- Au moindre doute : copie et suppression ------------------------------------------------------------------------

    private fun notRenamed(id: Long) {
        assertEquals(0, analyze(id).toRename())
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(0, run(out.runId).renamed)
        same()
    }

    @Test
    fun `echange a et b, et rotation a vers b vers c - chaque nom a le bon contenu`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/t.jpg")
        move(src, "/Photos/b.jpg", "/Photos/a.jpg")
        move(src, "/Photos/t.jpg", "/Photos/b.jpg")
        notRenamed(id)
        assertEquals("contenu B plus long", dst.read("/Backup/a.jpg"))
        assertEquals("contenu A", dst.read("/Backup/b.jpg"))
        // b (contenu A) devient d, a (contenu B) devient b : d n'est pas le fichier supprimé (a).
        move(src, "/Photos/b.jpg", "/Photos/d.jpg")
        move(src, "/Photos/a.jpg", "/Photos/b.jpg")
        notRenamed(id)
        assertEquals("contenu A", dst.read("/Backup/d.jpg"))
        assertEquals("contenu B plus long", dst.read("/Backup/b.jpg"))
    }

    @Test
    fun `echange de deux fichiers de meme taille et de meme date - rien n'est renomme`() {
        src.write("/Photos/1/f.jpg", "un", T1)
        src.write("/Photos/2/f.jpg", "2.", T1 + HOUR)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        move(src, "/Photos/1", "/Photos/t")
        move(src, "/Photos/2", "/Photos/1")
        move(src, "/Photos/t", "/Photos/2")
        notRenamed(id)
        assertEquals("un", dst.read("/Backup/2/f.jpg"))
    }

    @Test
    fun `plusieurs anciens ou plusieurs nouveaux pareils - seul le meme nom de fichier les departage`() {
        src.write("/Photos/1/x.jpg", "x1", T1)
        src.write("/Photos/1/y.jpg", "y1", T1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        // x garde son nom ; y en change : rien ne dit que z est y plutôt que x.
        move(src, "/Photos/1/x.jpg", "/Photos/2/x.jpg")
        move(src, "/Photos/1/y.jpg", "/Photos/2/z.jpg")
        val plan = analyze(id)
        assertEquals(listOf("2/x.jpg"), plan.actions.filter { it.old != null }.map { it.path })
        assertEquals(1, plan.toCopy)
        assertEquals(1, plan.toDeleteOnRemote)
        sync(id)
        same()
        assertEquals("y1", dst.read("/Backup/2/z.jpg"))
    }

    @Test
    fun `deux fichiers de meme nom dans deux dossiers, meme taille et date - pas de paire`() {
        src.write("/Photos/1/x.jpg", "x1", T1)
        src.write("/Photos/2/x.jpg", "x2", T1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        move(src, "/Photos/1", "/Photos/3")
        move(src, "/Photos/2", "/Photos/4")
        notRenamed(id)
        assertEquals("x1", dst.read("/Backup/3/x.jpg"))
    }

    @Test
    fun `le nouveau est la copie d'un fichier toujours la - l'ancien, pareil, est vraiment supprime`() {
        src.write("/Photos/a.jpg", "AA", T1)
        src.write("/Photos/b.jpg", "BB", T1)
        val id = job(SyncMethod.SendMirror)
        sync(id)
        src.files.remove("/Photos/a.jpg")
        src.write("/Photos/copie de b.jpg", "BB", T1)
        notRenamed(id)
        assertEquals("BB", dst.read("/Backup/copie de b.jpg"))
    }

    @Test
    fun `taille ou date differente, fichier vide - pas de paire`() {
        src.write("/Photos/a.jpg", "AAA", T1)
        src.write("/Photos/b.jpg", "BBBB", T1 + HOUR)
        src.write("/Photos/vide.jpg", "", T1 + 2 * HOUR)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        src.files.keys.removeAll { it.startsWith("/Photos/") }
        src.write("/Photos/a2.jpg", "AAA!", T1)
        src.write("/Photos/b2.jpg", "BBBB", T1 + HOUR + 1_500)
        src.write("/Photos/vide2.jpg", "", T1 + 2 * HOUR)
        src.write("/Photos/garde.jpg", "x", T1)
        notRenamed(id)
    }

    @Test
    fun `date inconnue d'un cote - pas de paire`() {
        val id = synced(SyncMethod.TwoWay)
        runBlocking {
            db.fileStates().upsertAll(states(id).map { it.copy(srcModified = null) })
        }
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        assertEquals(0, analyze(id).toRename())
    }

    @Test
    fun `avec l'empreinte - contenu different ou empreinte jamais notee, pas de paire`() {
        val id = synced(SyncMethod.TwoWay, hash = true)
        src.files.remove("/Photos/a.jpg")
        src.write("/Photos/a2.jpg", "CONTENU !", T1) // même taille, même date
        notRenamed(id)
        assertEquals("CONTENU !", dst.read("/Backup/a2.jpg"))
        runBlocking { db.fileStates().upsertAll(states(id).map { it.copy(srcHash = null) }) }
        move(src, "/Photos/b.jpg", "/Photos/b2.jpg")
        notRenamed(id)
    }

    @Test
    fun `renomme vers un nom filtre, ou l'ancien nom filtre depuis - pas de paire`() {
        src.write("/Photos/a.jpg", "contenu A", T1)
        src.write("/Photos/b.jpg", "x", T1)
        val id = job(SyncMethod.SendMirror, exclude = "*.tmp")
        sync(id)
        move(src, "/Photos/a.jpg", "/Photos/a.tmp")
        val plan = analyze(id)
        assertEquals(0, plan.toRename())
        assertEquals(1, plan.toDeleteOnRemote)
    }

    // ---- Conflits --------------------------------------------------------------------------------------------------------

    @Test
    fun `renomme d'un cote et modifie de l'autre - conflit, aucune version perdue`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        dst.write("/Backup/a.jpg", "A modifié sur le NAS", T1 + 5 * HOUR)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals(0, run(out.runId).renamed)
        assertEquals(ConflictReason.DeletedOnOneSide.name, conflicts(id).single().reason)
        assertEquals("A modifié sur le NAS", dst.read("/Backup/a.jpg"))
        assertEquals("contenu A", dst.read("/Backup/a2.jpg"))
    }

    @Test
    fun `renomme differemment des deux cotes - les deux noms sont gardes partout`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/tel.jpg")
        move(dst, "/Backup/a.jpg", "/Backup/nas.jpg")
        notRenamed(id)
        assertTrue(tree(src, "/Photos").keys.containsAll(setOf("tel.jpg", "nas.jpg")))
    }

    @Test
    fun `renomme pareil des deux cotes - seul l'etat change`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        move(dst, "/Backup/a.jpg", "/Backup/a2.jpg")
        assertEquals(0, uploads { assertEquals(RunState.Success, sync(id).state) })
        settled(id, "a2.jpg", "b.jpg", "Album/c.jpg")
    }

    @Test
    fun `le nouveau nom existe deja en face avec un autre contenu - conflit, l'ancien suit la regle d'avant`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        dst.write("/Backup/a2.jpg", "à quelqu'un d'autre", T1 + 9 * HOUR)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals("a2.jpg", conflicts(id).single().path)
        assertEquals("à quelqu'un d'autre", dst.read("/Backup/a2.jpg"))
        assertEquals("contenu A", src.read("/Photos/a2.jpg"))
    }

    @Test
    fun `un renommage et un conflit tranche dans la meme synchro confirmee`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        src.write("/Photos/b.jpg", "téléphone", T1 + 5 * HOUR)
        dst.write("/Backup/b.jpg", "stockage", T1 + 6 * HOUR)
        val plan = analyze(id).copy(deletionsConfirmed = true)
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, ConflictChoice.Local.name) }
        val out = sync(id, plan = plan)
        assertEquals(RunState.Success, out.state)
        assertEquals(1, run(out.runId).renamed)
        assertEquals("téléphone", dst.read("/Backup/b.jpg"))
        same()
    }

    // ---- Changements entre l'analyse et la synchro -----------------------------------------------------------------------

    @Test
    fun `plan confirme - l'ancien modifie en face depuis l'analyse n'est pas renomme ni supprime`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        val plan = analyze(id).copy(deletionsConfirmed = true)
        dst.write("/Backup/a.jpg", "modifié depuis", T1 + 7 * HOUR)
        val out = sync(id, plan = plan)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals("modifié depuis", dst.read("/Backup/a.jpg"))
        assertEquals("contenu A", dst.read("/Backup/a2.jpg"))
        assertEquals("a.jpg", conflicts(id).single().path)
    }

    @Test
    fun `plan confirme - nouveau fichier disparu, modifie, ou nom pris en face - l'ancien reste`() {
        val id = synced(SyncMethod.TwoWay)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        val plan = analyze(id).copy(deletionsConfirmed = true)
        src.files.remove("/Photos/a2.jpg")
        assertEquals(0, run(sync(id, plan = plan).runId).deleted)
        assertEquals("contenu A", dst.read("/Backup/a.jpg"))
        src.write("/Photos/a2.jpg", "modifié", T1 + 8 * HOUR)
        assertEquals(0, run(sync(id, plan = plan).runId).deleted)
        assertEquals("contenu A", dst.read("/Backup/a.jpg"))
        src.write("/Photos/a2.jpg", "contenu A", T1)
        dst.write("/Backup/a2.jpg", "à quelqu'un d'autre", T1 + 9 * HOUR)
        assertEquals(RunState.Conflicts, sync(id, plan = plan).state)
        assertEquals("contenu A", dst.read("/Backup/a.jpg"))
        assertEquals("à quelqu'un d'autre", dst.read("/Backup/a2.jpg"))
    }

    // ---- Renommage refusé par le stockage --------------------------------------------------------------------------------

    @Test
    fun `renommage refuse par le stockage - copie verifiee puis suppression, l'ancienne version gardee`() {
        val id = synced(SyncMethod.SendMirror)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        var asked = 0
        onRename { _, _, from, _ -> asked++; throw StorageException(StorageError.Unsupported("rename $from")) }
        var last: SyncProgress? = null
        val out = sync(id, listener = { p ->
            assertTrue("${p.doneBytes}/${p.totalBytes}", p.doneBytes <= p.totalBytes && p.doneFiles <= p.totalFiles)
            last = p
        })
        assertEquals(RunState.Success, out.state)
        assertEquals(1, asked)
        val run = run(out.runId)
        assertEquals(listOf(0, 1, 1), listOf(run.renamed, run.sent, run.deleted))
        assertEquals(run.totalFiles, run.doneFiles)
        assertEquals(run.totalBytes, run.doneBytes)
        assertEquals(last!!.totalFiles, last!!.doneFiles)
        same()
        settled(id, "a2.jpg", "b.jpg", "Album/c.jpg")
    }

    @Test
    fun `renommage et copie refuses - l'ancien n'est pas supprime`() {
        val id = synced(SyncMethod.SendMirror)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        onRename { _, _, from, _ -> throw StorageException(StorageError.AccessDenied(from)) }
        hooks.upload = { _, path, _, _, _ -> throw StorageException(StorageError.AccessDenied(path)) }
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        assertEquals(0, run(out.runId).deleted)
        assertEquals("contenu A", dst.read("/Backup/a.jpg"))
        hooks.upload = null
        rebuildEngine()
        assertEquals(1, run(sync(id).runId).renamed)
        same()
    }

    // ---- Coupures et réponses perdues ------------------------------------------------------------------------------------

    @Test
    fun `reponse perdue - erreur passagere, definitive ou coupure apres un renommage fait`() {
        val errors = listOf(
            StorageError.Io("réponse perdue"), StorageError.NotFound("/x"), StorageError.Unreachable("coupure"),
        )
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror)) for (error in errors) {
            src.files.clear(); dst.files.clear()
            rebuildEngine()
            val id = synced(method)
            move(src, "/Photos/a.jpg", "/Photos/N/a2.jpg")
            var lost = false
            onRename { storage, c, from, to ->
                c.rename(from, to)
                if (storage == 2L && !lost) { lost = true; throw StorageException(error) }
            }
            val sent = uploads {
                val out = sync(id)
                if (error.connectionLevel) {
                    assertEquals(RunFailure.StorageUnreachable(2), out.failure)
                    assertEquals(RunState.Success, sync(id).state)
                } else {
                    assertEquals("$error", RunState.Success, out.state)
                    assertEquals(1, run(out.runId).renamed)
                }
            }
            assertTrue(lost)
            assertEquals("$method $error", 0, sent)
            same()
            settled(id, "N/a2.jpg", "b.jpg", "Album/c.jpg")
        }
    }

    @Test
    fun `renommage pas fait, erreur passagere - refait, coupure avant - refait a la synchro suivante`() {
        for (error in listOf(StorageError.Io("occupé"), StorageError.Unreachable("coupure"))) {
            src.files.clear(); dst.files.clear()
            rebuildEngine()
            val id = synced(SyncMethod.TwoWay)
            move(dst, "/Backup/a.jpg", "/Backup/a2.jpg")
            var failed = false
            onRename { _, c, from, to ->
                if (!failed) { failed = true; throw StorageException(error) }
                c.rename(from, to)
            }
            var out = sync(id)
            if (error.connectionLevel) {
                assertEquals("contenu A", src.read("/Photos/a.jpg"))
                out = sync(id)
            }
            assertEquals(RunState.Success, out.state)
            assertEquals(1, run(out.runId).renamed)
            same()
        }
    }

    @Test
    fun `arret du systeme a chaque etape d'un dossier renomme - la reprise finit, sans rien recopier ni perdre`() {
        for (cutAfter in 0..7) for (done in listOf(true, false)) {
            src.files.clear(); dst.files.clear(); src.dirs.removeAll { it.length > 8 }; dst.dirs.removeAll { it.length > 8 }
            rebuildEngine()
            repeat(6) { src.write("/Photos/D/f$it.jpg", "contenu $it", T1 + it * HOUR) }
            val id = job(SyncMethod.TwoWay)
            sync(id)
            move(src, "/Photos/D", "/Photos/Nouveau")
            val control = RunControl()
            var n = 0
            fun cut(): Nothing {
                control.requestStop(StopReason.System)
                throw CancellationException("coupé")
            }
            onRename { _, c, from, to ->
                if (n++ == cutAfter && !done) cut()
                c.rename(from, to)
                if (n - 1 == cutAfter) cut()
            }
            if (cutAfter >= 6) hooks.delete = { hooks.delete = null; cut() }
            runCatching { sync(id, control = control) }
            hooks.delete = null
            // Rien de perdu : chaque contenu est encore une fois sur le stockage.
            assertEquals((0..5).map { "contenu $it" }.toSet(), tree(dst, "/Backup").values.toSet())
            rebuildEngine()
            assertEquals("$cutAfter $done", 0, uploads { assertEquals(RunState.Success, sync(id, RunTrigger.Resume).state) })
            same()
            assertFalse("/Backup/D" in dst.dirs)
            settled(id, *(0..5).map { "Nouveau/f$it.jpg" }.toTypedArray())
        }
    }

    @Test
    fun `renommage refuse, copie coupee puis reprise - l'ancien n'est supprime qu'apres la copie`() {
        val big = (0 until 1000).joinToString("") { "%06d,".format(it) }
        src.write("/Photos/big.bin", big, T1)
        src.write("/Photos/b.jpg", "x", T1)
        val id = job(SyncMethod.SendMirror)
        sync(id)
        move(src, "/Photos/big.bin", "/Photos/gros.bin")
        val refuse: suspend (Long, StorageClient, String, String) -> Unit = { _, c, from, to ->
            if (from.endsWith("big.bin")) throw StorageException(StorageError.Unsupported("rename"))
            c.rename(from, to)
        }
        onRename(rename = refuse)
        var cut = false
        hooks.upload = { c, path, stream, length, append ->
            if (!cut) {
                cut = true
                c.upload(path, stream.readNBytes(4000).inputStream(), 4000, append)
                throw StorageException(StorageError.Unreachable("coupure"))
            }
            c.upload(path, stream, length, append)
        }
        assertEquals(RunFailure.StorageUnreachable(2), sync(id).failure)
        assertEquals(big, dst.read("/Backup/big.bin"))
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertTrue("reprise du temporaire", "/Photos/gros.bin" to 4000L in hooks.reads)
        assertEquals(setOf("gros.bin", "b.jpg"), tree(dst, "/Backup").keys)
        assertEquals(big, dst.read("/Backup/gros.bin"))
    }

    // ---- Garde-fous des suppressions --------------------------------------------------------------------------------------

    private fun many(n: Int): Long {
        repeat(n) { src.write("/Photos/f$it.txt", "contenu ${"x".repeat(it)}", T1 + it * 10_000L) }
        val id = job(SyncMethod.SendMirror, keepVersions = 0)
        sync(id)
        return id
    }

    @Test
    fun `tout renommer n'est pas une suppression massive`() {
        val id = many(150)
        repeat(150) { move(src, "/Photos/f$it.txt", "/Photos/Rangé/g$it.txt") }
        val out = sync(id, RunTrigger.Scheduled)
        assertEquals(RunState.Success, out.state)
        assertEquals(150, run(out.runId).renamed)
        same()
    }

    @Test
    fun `des renommages ne cachent pas une suppression massive`() {
        val id = many(210)
        repeat(110) { src.files.remove("/Photos/f$it.txt") }
        repeat(5) { move(src, "/Photos/f${200 + it}.txt", "/Photos/g$it.txt") }
        val out = sync(id, RunTrigger.Scheduled)
        assertTrue("${out.failure}", (out.failure as RunFailure.Unexpected).message.startsWith(RunFailure.GUARD_MASS_DELETION))
        assertEquals(210, tree(dst, "/Backup").size)
        assertEquals(110, analyze(id).toDeleteOnRemote)
    }

    @Test
    fun `methode changee - un renommage passe, la moindre vraie suppression demande l'Analyse`() {
        val id = synced(SyncMethod.SendMirror)
        runBlocking { db.jobs().setLastSuccessAt(id, DELETIONS_TO_REVIEW) }
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        src.files.remove("/Photos/b.jpg")
        assertTrue((sync(id).failure as RunFailure.Unexpected).message.startsWith(RunFailure.GUARD_MASS_DELETION))
        assertEquals("contenu A", dst.read("/Backup/a.jpg"))
        src.write("/Photos/b.jpg", "contenu B plus long", T1 + HOUR)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(1, run(out.runId).renamed)
        same()
    }

    @Test
    fun `cote vide - pas de renommage, la confirmation est toujours demandee`() {
        val id = synced(SyncMethod.TwoWay)
        src.files.clear()
        assertEquals(RunFailure.FolderEmptied(1, "/Photos"), sync(id).failure)
        assertEquals(3, tree(dst, "/Backup").size)
    }

    @Test
    fun `synchro confirmee coupee - un renommage qui redevient une suppression n'a pas ete confirme`() {
        val dir: File = Files.createTempDirectory("confirmees").toFile()
        try {
            val id = many(300)
            repeat(140) { src.files.remove("/Photos/f$it.txt") }
            repeat(110) { move(src, "/Photos/f${150 + it}.txt", "/Photos/g$it.txt") }
            val control = RunControl()
            onRename(ConfirmedDeletions(dir)) { _, _, _, _ ->
                control.requestStop(StopReason.System)
                throw CancellationException("coupé")
            }
            runCatching { sync(id, plan = analyze(id).copy(deletionsConfirmed = true), control = control) }
            repeat(110) { src.files.remove("/Photos/g$it.txt") }
            onRename(ConfirmedDeletions(dir)) { _, c, from, to -> c.rename(from, to) }
            // 140 confirmées, 110 autres sur les 160 qui restent : à revoir.
            val failure = sync(id, RunTrigger.Resume).failure
            assertTrue("$failure", failure is RunFailure.Unexpected && "110" in failure.message)
            assertEquals(300, tree(dst, "/Backup").size)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun SyncPlan.toRename() = toRenameOnRemote + toRenameOnLocal
}

/** Stockage distant sans date réglable et aux dates grossières (FTP sans MLSD). */
class EngineRenamesCoarseTest : RenameTestBase() {
    override fun destinationCaps() =
        StorageCapabilities(mtimeToleranceMs = 60_000, setModified = false, atomicReplace = false, resumeWrite = false)

    private fun synced(): Long {
        dst.now = T1 + 7 * HOUR
        src.write("/Photos/a.jpg", "contenu A", T1)
        src.write("/Photos/b.jpg", "x", T1)
        return job(SyncMethod.TwoWay).also { assertEquals(RunState.Success, sync(it).state) }
    }

    @Test
    fun `renomme sur le telephone - refait en FTP, meme si la reponse se perd avec la connexion`() {
        val id = synced()
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        var lost = false
        onRename { _, c, from, to ->
            c.rename(from, to)
            if (!lost) { lost = true; throw StorageException(StorageError.Unreachable("coupure")) }
        }
        assertEquals(RunState.Failed, sync(id).state)
        assertEquals("ni conflit ni recopie", 0, uploads { assertEquals(RunState.Success, sync(id).state) })
        assertTrue(conflicts(id).isEmpty())
        settled(id, "a2.jpg", "b.jpg")
    }

    @Test
    fun `renomme sur un stockage aux dates grossieres - copie et suppression, comme avant`() {
        val id = synced()
        move(dst, "/Backup/a.jpg", "/Backup/a2.jpg")
        val plan = analyze(id)
        assertEquals(0, plan.toRenameOnLocal)
        assertEquals(1 to 1, plan.toCopy to plan.toDeleteOnLocal)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(tree(dst, "/Backup"), tree(src, "/Photos"))
    }
}

/** Stockage distant insensible à la casse, qui refuse certains noms (SMB). */
class EngineRenamesCaseTest : RenameTestBase() {
    override fun destinationCaps() =
        StorageCapabilities(atomicReplace = true, caseInsensitive = true, forbiddenNameChars = ":", mtimeToleranceMs = 2_000)

    private fun synced(): Long {
        src.write("/Photos/Img.JPG", "contenu A", T1)
        src.write("/Photos/Album/b.jpg", "x", T1)
        return job(SyncMethod.TwoWay).also { assertEquals(RunState.Success, sync(it).state) }
    }

    @Test
    fun `renomme dans un dossier ecrit autrement - va dans le dossier qui existe`() {
        val id = synced()
        src.files.remove("/Photos/Img.JPG")
        src.write("/Photos/ALBUM/Neuf.JPG", "contenu A", T1)
        val asked = ArrayList<Pair<String, String>>()
        onRename { _, c, from, to -> asked += from to to; c.rename(from, to) }
        assertEquals(1, run(sync(id).runId).renamed)
        assertEquals(listOf("/Backup/img.jpg" to "/Backup/album/Neuf.JPG"), asked)
        assertEquals("contenu A", dst.read("/Backup/album/neuf.jpg"))
    }

    @Test
    fun `seule la casse change - meme cle, rien n'est renomme, copie ni supprime`() {
        val id = synced()
        move(src, "/Photos/Img.JPG", "/Photos/IMG.jpg")
        assertEquals(0, analyze(id).toRenameOnRemote)
        assertEquals(0, uploads { assertEquals(RunState.Success, sync(id).state) })
        assertEquals("contenu A", dst.read("/Backup/img.jpg"))
        assertEquals("contenu A", src.read("/Photos/IMG.jpg"))
    }

    @Test
    fun `nouveau nom refuse par le stockage - signale, l'ancien y reste jusqu'a un nom permis`() {
        val id = synced()
        move(src, "/Photos/Img.JPG", "/Photos/12:30.jpg")
        repeat(2) {
            val out = sync(id)
            assertEquals(RunState.Partial, out.state)
            val error = runBlocking { db.runs().failedItems(out.runId) }.single()
            assertEquals("12:30.jpg" to FileErrorKind.NameNotAllowed.name, error.path to error.errorKind)
            assertNotNull(dst.read("/Backup/img.jpg"))
        }
        move(src, "/Photos/12:30.jpg", "/Photos/12h30.jpg")
        assertEquals(1, run(sync(id).runId).renamed)
        assertNull(dst.read("/Backup/img.jpg"))
        settled(id, "12h30.jpg", "Album/b.jpg")
    }
}

/** Stockage distant avec ETag (WebDAV) : l'ETag peut changer avec le renommage. */
class EngineRenamesEtagTest : RenameTestBase() {
    @Test
    fun `l'etat garde l'ETag du nouveau nom`() {
        fun RemoteEntry.tagged() = copy(etag = "tag:$path")
        val factory = HookedFactory(mapOf(1L to src, 2L to dst), hooks)
        engine = DefaultSyncEngine(db, object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                val c = factory.create(storage, secret)
                return if (storage.id == 1L) c else object : StorageClient by c {
                    override suspend fun stat(path: String) = c.stat(path)?.tagged()
                    override suspend fun list(path: String) = c.list(path).map { it.tagged() }
                }
            }
        }, { now }, listOf(0L, 0L))
        src.write("/Photos/a.jpg", "contenu A", T1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        move(src, "/Photos/a.jpg", "/Photos/a2.jpg")
        assertEquals(1, run(sync(id).runId).renamed)
        assertEquals("tag:/Backup/a2.jpg", states(id).single().dstEtag)
    }
}
