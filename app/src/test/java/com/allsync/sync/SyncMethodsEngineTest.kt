package com.allsync.sync

import com.allsync.data.db.JobEntity
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.RunFailure
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Le moteur avec les méthodes ajoutées en v2 : « Envoyer puis supprimer », « Réception uniquement »,
 * « Réception puis suppression », « Réception miroir » (docs/spec/etape2.md §5). `src` = le téléphone (/Photos),
 * `dst` = le distant (/Backup).
 */
class SyncMethodsEngineTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val t2 = t1 + 3_600_000
    private val t3 = t2 + 3_600_000

    private fun exists(storage: com.allsync.testing.MemoryStorage, path: String) = path in storage.files || path in storage.dirs

    /** Coupure (arrêt par le système) au moment de supprimer [path], après sa copie. */
    private fun cutOnDelete(id: Long, path: String) {
        val control = RunControl()
        hooks.delete = { p ->
            if (p == path) {
                control.requestStop(StopReason.System)
                throw CancellationException("coupé")
            }
        }
        try {
            sync(id, control = control)
            fail("annulation attendue")
        } catch (_: CancellationException) {
        }
        assertEquals(RunState.Interrupted.name, runBlocking { db.runs().unfinishedForJob(id) }!!.state)
    }

    // ---- Envoyer puis supprimer ------------------------------------------------------------------------------------

    @Test
    fun `envoyer puis supprimer - premier passage, sous-dossiers vides retires, racine gardee`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        src.write("/Photos/2025/b.jpg", "BB", t1)
        src.write("/Photos/2025/12/c.jpg", "C", t1)
        mkdir(src, "/Photos/vide")
        runBlocking { dst.client().delete("/Backup") } // la racine distante est créée au premier passage
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "AAA", "2025/b.jpg" to "BB", "2025/12/c.jpg" to "C"), tree(dst, "/Backup"))
        assertEquals(t1, mtime(dst, "/Backup/2025/12/c.jpg"))
        assertEquals(emptyMap<String, String>(), tree(src, "/Photos"))
        assertFalse("vidé par le déplacement", exists(src, "/Photos/2025/12"))
        assertFalse(exists(src, "/Photos/2025"))
        assertTrue("jamais la racine du job", "/Photos" in src.dirs)
        assertTrue("un dossier déjà vide n'est pas touché", "/Photos/vide" in src.dirs)
        assertEquals(3, run(out.runId).sent)
        assertEquals("trois fichiers déplacés", 3, run(out.runId).moved)
        assertTrue("rien n'est gardé : les fichiers ne sont plus sur le téléphone", states(id).none { !it.isDirectory })

        // Rien de plus à faire, et ce qui n'est que sur le distant n'est jamais rapatrié.
        dst.write("/Backup/distant.txt", "D", t2)
        val again = sync(id)
        assertEquals(RunState.Success, again.state)
        assertEquals(0, run(again.runId).sent + run(again.runId).received)
        assertFalse(exists(src, "/Photos/distant.txt"))
        assertEquals("D", dst.read("/Backup/distant.txt"))
    }

    @Test
    fun `envoyer puis supprimer - racine distante absente apres un premier succes = dossier introuvable`() {
        src.write("/Photos/a.jpg", "A", t1)
        val id = job(SyncMethod.SendThenDelete)
        assertEquals(RunState.Success, sync(id).state)
        runBlocking { dst.client().delete("/Backup/a.jpg"); dst.client().delete("/Backup") }
        src.write("/Photos/b.jpg", "B", t2)
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals("B", src.read("/Photos/b.jpg"))
        assertFalse("/Backup" in dst.dirs)
    }

    @Test
    fun `envoyer puis supprimer - le distant a une autre version = conflit, rien n'est supprime`() {
        src.write("/Photos/a.jpg", "version téléphone", t2)
        dst.write("/Backup/a.jpg", "version NAS", t1)
        src.write("/Photos/b.jpg", "B", t1)
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals(RunState.Conflicts, out.state)
        assertEquals("version téléphone", src.read("/Photos/a.jpg"))
        assertEquals("version NAS", dst.read("/Backup/a.jpg"))
        assertNull("b.jpg déplacé", src.read("/Photos/b.jpg"))
        assertEquals("a.jpg", conflicts(id).single().path)

        // Trancher « Téléphone » : la version du NAS est mise de côté, celle du téléphone part puis est supprimée.
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Local") }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("version téléphone", dst.read("/Backup/a.jpg"))
        assertNull(src.read("/Photos/a.jpg"))
        assertEquals(1, versions(dst, "/Backup").size)
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `envoyer puis supprimer - fichier vide contre autre version, choix Telephone applique`() {
        src.write("/Photos/a.txt", "", t2)
        dst.write("/Backup/a.txt", "NAS content", t1)
        val id = job(SyncMethod.SendThenDelete)
        assertEquals(RunState.Conflicts, sync(id).state)
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Local") }
        // Le plan de l'écran Analyse (choix relus) et l'exécution appliquent le choix : copie réelle, pas « déjà copié ».
        assertTrue(analyze(id).actions.single { it.key == "a.txt" }.let { !it.alreadyCopied })
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("", dst.read("/Backup/a.txt"))
        assertNull("supprimé du téléphone après la copie vérifiée", src.read("/Photos/a.txt"))
        assertEquals(1, versions(dst, "/Backup").size)
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `envoyer puis supprimer - fichier vide et politique Telephone gagne = envoye puis supprime`() {
        src.write("/Photos/a.txt", "", t2)
        dst.write("/Backup/a.txt", "NAS content", t1)
        val id = job(SyncMethod.SendThenDelete, ConflictPolicy.LocalWins)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals("", dst.read("/Backup/a.txt"))
        assertNull(src.read("/Photos/a.txt"))
        assertEquals(1, run(out.runId).sent)
    }

    @Test
    fun `envoyer puis supprimer - fichier vide identique des deux cotes = supprime sans recopier`() {
        src.write("/Photos/a.txt", "", t1)
        dst.write("/Backup/a.txt", "", t1)
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertNull(src.read("/Photos/a.txt"))
        assertEquals("", dst.read("/Backup/a.txt"))
        assertEquals("pas compté comme envoyé", 0, run(out.runId).sent)
        assertEquals("mais compté comme déplacé : il a bien été supprimé du téléphone", 1, run(out.runId).moved)
    }

    @Test
    fun `reception puis suppression - fichier distant vide, choix Distant applique`() {
        dst.write("/Backup/a.txt", "", t2)
        src.write("/Photos/a.txt", "téléphone", t1)
        val id = job(SyncMethod.ReceiveThenDelete)
        assertEquals(RunState.Conflicts, sync(id).state)
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Remote") }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("", src.read("/Photos/a.txt"))
        assertNull("supprimé du distant après la copie vérifiée", dst.read("/Backup/a.txt"))
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `envoyer puis supprimer - Garder les deux`() {
        src.write("/Photos/a.jpg", "téléphone", t2)
        dst.write("/Backup/a.jpg", "NAS", t1)
        val id = job(SyncMethod.SendThenDelete, ConflictPolicy.KeepBoth)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("téléphone", dst.read("/Backup/a.jpg"))
        val kept = tree(dst, "/Backup").filterKeys { it.startsWith("a (conflit ") }
        assertEquals(listOf("NAS"), kept.values.toList())
        assertEquals("rien ne reste sur le téléphone", emptyMap<String, String>(), tree(src, "/Photos"))
    }

    @Test
    fun `envoyer puis supprimer - modifie sur le distant apres une copie coupee = conflit`() {
        src.write("/Photos/a.jpg", "A", t1)
        val id = job(SyncMethod.SendThenDelete)
        hooks.delete = { path -> if (path == "/Photos/a.jpg") throw StorageException(StorageError.AccessDenied(path)) }
        assertEquals(RunState.Partial, sync(id).state)
        assertEquals("A", src.read("/Photos/a.jpg"))
        hooks.delete = null
        dst.write("/Backup/a.jpg", "modifié sur le NAS", t2)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("A", src.read("/Photos/a.jpg"))
        assertEquals("modifié sur le NAS", dst.read("/Backup/a.jpg"))
    }

    @Test
    fun `envoyer puis supprimer - deja present et identique = verifie puis supprime sans recopier`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        dst.write("/Backup/a.jpg", "AAA", t1)
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertTrue("rien n'est relu sans l'option empreinte", hooks.reads.isEmpty())
        assertNull(src.read("/Photos/a.jpg"))
        assertEquals("AAA", dst.read("/Backup/a.jpg"))
        assertEquals("pas compté comme envoyé", 0, run(out.runId).sent)
    }

    @Test
    fun `envoyer puis supprimer - avec empreinte, meme taille et date mais contenu different = conflit`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        dst.write("/Backup/a.jpg", "BBB", t1)
        val id = job(SyncMethod.SendThenDelete, compareByHash = true)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("AAA", src.read("/Photos/a.jpg"))
        assertEquals("BBB", dst.read("/Backup/a.jpg"))
    }

    @Test
    fun `envoyer puis supprimer - avec empreinte, copie verifiee des deux cotes avant suppression`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        src.write("/Photos/b.jpg", "BB", t1)
        dst.write("/Backup/b.jpg", "BB", t1)
        val id = job(SyncMethod.SendThenDelete, compareByHash = true)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("a.jpg" to "AAA", "b.jpg" to "BB"), tree(dst, "/Backup"))
        assertEquals(emptyMap<String, String>(), tree(src, "/Photos"))
        assertTrue("les deux b.jpg relus pour l'empreinte", hooks.reads.any { it.first == "/Backup/b.jpg" })
    }

    @Test
    fun `envoyer puis supprimer - coupure entre la copie et la suppression = reprise sans recopier`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        src.write("/Photos/b.jpg", "BB", t1)
        val id = job(SyncMethod.SendThenDelete)
        cutOnDelete(id, "/Photos/a.jpg")
        assertEquals("AAA", dst.read("/Backup/a.jpg"))
        assertEquals("pas encore supprimé", "AAA", src.read("/Photos/a.jpg"))

        hooks.delete = null
        hooks.reads.clear()
        rebuildEngine()
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "AAA", "b.jpg" to "BB"), tree(dst, "/Backup"))
        assertEquals(emptyMap<String, String>(), tree(src, "/Photos"))
        assertTrue("a.jpg n'est pas recopié : ${hooks.reads}", hooks.reads.none { it.first == "/Photos/a.jpg" })
    }

    @Test
    fun `envoyer puis supprimer - suppression refusee = reessayee a la prochaine synchro, sans recopier`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        val id = job(SyncMethod.SendThenDelete)
        hooks.delete = { path -> if (path == "/Photos/a.jpg") throw StorageException(StorageError.AccessDenied(path)) }
        assertEquals(RunState.Partial, sync(id).state)
        assertEquals("AAA", src.read("/Photos/a.jpg"))
        assertEquals("AAA", dst.read("/Backup/a.jpg"))
        hooks.delete = null
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertNull(src.read("/Photos/a.jpg"))
        assertTrue(hooks.reads.isEmpty())
    }

    @Test
    fun `envoyer puis supprimer - modifie pendant l'envoi = garde, conflit ensuite`() {
        src.write("/Photos/a.jpg", "AAA", t1)
        val id = job(SyncMethod.SendThenDelete)
        hooks.upload = { c, path, stream, _, _ ->
            c.upload(path, stream)
            if (path.contains("a.jpg")) src.write("/Photos/a.jpg", "AAA modifié", t2)
        }
        sync(id)
        hooks.upload = null
        assertEquals("AAA modifié", src.read("/Photos/a.jpg"))
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("AAA modifié", src.read("/Photos/a.jpg"))
    }

    @Test
    fun `envoyer puis supprimer - le garde-fou des suppressions massives ne bloque pas les deplacements`() {
        repeat(150) { i -> src.write("/Photos/f$i.jpg", "x$i", t1) }
        val id = job(SyncMethod.SendThenDelete)
        val out = sync(id)
        assertEquals("${run(out.runId).failureDetail}", RunState.Success, out.state)
        assertEquals(150, tree(dst, "/Backup").size)
        assertEquals(emptyMap<String, String>(), tree(src, "/Photos"))
        // Et un téléphone vide ensuite (tout a été déplacé) n'est pas un « côté vide » suspect.
        assertEquals(RunState.Success, sync(id).state)
    }

    // ---- Réception uniquement --------------------------------------------------------------------------------------

    @Test
    fun `reception uniquement - recoit tout, ne supprime jamais, n'ecrase pas une modification du telephone`() {
        dst.write("/Backup/a.jpg", "A", t1)
        dst.write("/Backup/2025/b.jpg", "B", t1)
        runBlocking { src.client().delete("/Photos") } // la racine locale est créée au premier passage
        val id = job(SyncMethod.ReceiveOnly)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "A", "2025/b.jpg" to "B"), tree(src, "/Photos"))
        assertEquals(2, run(out.runId).received)
        assertEquals(0, run(out.runId).sent)

        src.write("/Photos/a.jpg", "A modifié sur le téléphone", t2)
        src.write("/Photos/local.txt", "L", t2)
        runBlocking { dst.client().delete("/Backup/2025/b.jpg") }
        dst.write("/Backup/c.jpg", "C", t2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A modifié sur le téléphone", src.read("/Photos/a.jpg"))
        assertEquals("B", src.read("/Photos/2025/b.jpg"))
        assertEquals("C", src.read("/Photos/c.jpg"))
        assertEquals("rien ne part vers le distant", mapOf("a.jpg" to "A", "c.jpg" to "C"), tree(dst, "/Backup"))

        // Modifié des deux côtés : à trancher.
        dst.write("/Backup/a.jpg", "A modifié sur le NAS", t3)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("A modifié sur le téléphone", src.read("/Photos/a.jpg"))
    }

    @Test
    fun `reception uniquement - Stockage gagne remplace la version du telephone, Telephone gagne = rien`() {
        dst.write("/Backup/a.jpg", "A", t1)
        val id = job(SyncMethod.ReceiveOnly, ConflictPolicy.RemoteWins)
        sync(id)
        src.write("/Photos/a.jpg", "téléphone", t2)
        dst.write("/Backup/a.jpg", "NAS", t3)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("NAS", src.read("/Photos/a.jpg"))
        assertEquals(1, versions(src, "/Photos").size)

        val other = job(SyncMethod.ReceiveOnly, ConflictPolicy.LocalWins, sourcePath = "/Autre", destinationPath = "/Backup")
        mkdir(src, "/Autre")
        src.write("/Autre/a.jpg", "téléphone", t2)
        assertEquals(RunState.Success, sync(other).state)
        assertEquals("téléphone", src.read("/Autre/a.jpg"))
        assertEquals("NAS", dst.read("/Backup/a.jpg"))
    }

    @Test
    fun `reception - racine distante absente = dossier introuvable, rien n'est touche`() {
        src.write("/Photos/a.jpg", "A", t1)
        runBlocking { dst.client().delete("/Backup") }
        val id = job(SyncMethod.ReceiveMirror)
        assertEquals(RunState.Failed, sync(id).state)
        assertEquals("A", src.read("/Photos/a.jpg"))
    }

    // ---- Réception puis suppression --------------------------------------------------------------------------------

    @Test
    fun `reception puis suppression - recu puis supprime du distant, sous-dossiers vides retires, racine gardee`() {
        dst.write("/Backup/a.jpg", "AAA", t1)
        dst.write("/Backup/2025/b.jpg", "BB", t1)
        src.write("/Photos/local.jpg", "L", t1)
        val id = job(SyncMethod.ReceiveThenDelete)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "AAA", "2025/b.jpg" to "BB", "local.jpg" to "L"), tree(src, "/Photos"))
        assertEquals(emptyMap<String, String>(), tree(dst, "/Backup"))
        assertFalse(exists(dst, "/Backup/2025"))
        assertTrue("/Backup" in dst.dirs)
        assertEquals(2, run(out.runId).received)
        assertEquals("rien ne part du téléphone", 0, run(out.runId).sent)
    }

    @Test
    fun `reception puis suppression - le telephone a une autre version = conflit, rien n'est supprime`() {
        dst.write("/Backup/a.jpg", "NAS", t2)
        src.write("/Photos/a.jpg", "téléphone", t1)
        val id = job(SyncMethod.ReceiveThenDelete)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("NAS", dst.read("/Backup/a.jpg"))
        assertEquals("téléphone", src.read("/Photos/a.jpg"))
        // « Stockage » : la version du téléphone est mise de côté (sur le téléphone), celle du NAS arrive puis part du NAS.
        runBlocking { db.conflicts().setChoice(conflicts(id).single().id, "Remote") }
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("NAS", src.read("/Photos/a.jpg"))
        assertNull(dst.read("/Backup/a.jpg"))
        assertEquals(1, versions(src, "/Photos").size)
    }

    @Test
    fun `reception puis suppression - coupure entre la copie et la suppression = reprise sans recopier`() {
        dst.write("/Backup/a.jpg", "AAA", t1)
        val id = job(SyncMethod.ReceiveThenDelete, compareByHash = true)
        cutOnDelete(id, "/Backup/a.jpg")
        assertEquals("AAA", src.read("/Photos/a.jpg"))
        assertEquals("AAA", dst.read("/Backup/a.jpg"))
        hooks.delete = null
        rebuildEngine()
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertNull(dst.read("/Backup/a.jpg"))
        assertEquals("AAA", src.read("/Photos/a.jpg"))
        // Avec l'option empreinte, les deux côtés sont relus pour vérifier, mais rien n'est réécrit.
        assertTrue(src.files.keys.none { it.endsWith(".allsync-part") })
    }

    @Test
    fun `reception puis suppression - le garde-fou ne bloque pas, meme pour tout le distant`() {
        repeat(150) { i -> dst.write("/Backup/f$i.jpg", "x$i", t1) }
        val id = job(SyncMethod.ReceiveThenDelete)
        val out = sync(id)
        assertEquals("${run(out.runId).failureDetail}", RunState.Success, out.state)
        assertEquals(150, tree(src, "/Photos").size)
        assertEquals(emptyMap<String, String>(), tree(dst, "/Backup"))
    }

    // ---- Réception miroir ------------------------------------------------------------------------------------------

    @Test
    fun `reception miroir - le telephone devient identique au distant, versions gardees sur le telephone`() {
        dst.write("/Backup/a.jpg", "A", t1)
        dst.write("/Backup/b.jpg", "B", t1)
        dst.write("/Backup/c.jpg", "C", t1)
        val id = job(SyncMethod.ReceiveMirror)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("a.jpg" to "A", "b.jpg" to "B", "c.jpg" to "C"), tree(src, "/Photos"))

        runBlocking { dst.client().delete("/Backup/b.jpg") }
        src.write("/Photos/a.jpg", "modifié sur le téléphone", t2)
        src.write("/Photos/x.jpg", "ajouté sur le téléphone", t2)
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(mapOf("a.jpg" to "A", "c.jpg" to "C"), tree(src, "/Photos"))
        assertEquals("le distant n'est jamais touché", mapOf("a.jpg" to "A", "c.jpg" to "C"), tree(dst, "/Backup"))
        assertEquals(3, versions(src, "/Photos").size)
        assertEquals(2, run(out.runId).deleted)
        assertTrue(conflicts(id).isEmpty())
    }

    @Test
    fun `reception miroir - suppression massive sur le telephone refusee sans confirmation`() {
        repeat(120) { i -> src.write("/Photos/f$i.jpg", "x$i", t1) }
        dst.write("/Backup/seul.jpg", "S", t1)
        val id = job(SyncMethod.ReceiveMirror)
        // Premier passage sur un téléphone déjà rempli : refusé sans confirmation (comme l'Envoi miroir).
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertTrue("${out.failure}", (out.failure as RunFailure.Unexpected).message.contains("téléphone"))
        assertEquals(120, tree(src, "/Photos").size)
        val plan = analyze(id)
        assertEquals(120, plan.toDeleteOnLocal)
        assertEquals(0, plan.toDeleteOnRemote)
        assertEquals(RunState.Success, sync(id, plan = plan.copy(deletionsConfirmed = true)).state)
        assertEquals(mapOf("seul.jpg" to "S"), tree(src, "/Photos"))
    }

    // ---- Garde-fous communs ----------------------------------------------------------------------------------------

    @Test
    fun `un job dont le dossier local n'est pas sur le telephone est refuse`() {
        dst.write("/Backup/a.jpg", "A", t1)
        val id = runBlocking {
            db.jobs().insert(
                JobEntity(
                    name = "Inversé", localStorageId = 2, localPath = "/Backup", remoteStorageId = 1, remotePath = "/Photos",
                    method = SyncMethod.SendMirror.name,
                ),
            )
        }
        val out = sync(id)
        assertEquals(RunState.Failed, out.state)
        assertEquals(RunFailure.Unexpected(RunFailure.JOB_INVALID), out.failure)
        assertEquals("A", dst.read("/Backup/a.jpg"))
    }

    @Test
    fun `changer de methode garde l'etat de synchro (cote local et distant fixes)`() {
        src.write("/Photos/a.jpg", "A", t1)
        val id = job(SyncMethod.SendOnly)
        sync(id)
        val before = states(id)
        runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(method = SyncMethod.ReceiveMirror.name)) }
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(0, run(out.runId).sent + run(out.runId).received + run(out.runId).deleted)
        assertEquals(before.map { it.key }, states(id).map { it.key })
    }
}
