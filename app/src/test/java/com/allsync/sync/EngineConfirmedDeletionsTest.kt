package com.allsync.sync

import com.allsync.data.db.DELETIONS_APPROVED
import com.allsync.data.db.DELETIONS_TO_REVIEW
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Suppressions confirmées depuis l'Analyse : une synchro coupée les finit sans les redemander, et rien d'autre. */
class EngineConfirmedDeletionsTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val hour = 3_600_000L
    private val dir: File = Files.createTempDirectory("confirmees").toFile()

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    /** Un nouveau processus : il ne reste que la base et les fichiers. */
    private fun newProcess() {
        engine = DefaultSyncEngine(
            db, HookedFactory(mapOf(1L to src, 2L to dst), hooks), { now }, listOf(0L, 0L), confirmations = ConfirmedDeletions(dir),
        )
    }

    private fun left() = tree(dst, "/Backup").size
    private fun lastSuccess(id: Long) = runBlocking { db.jobs().get(id)!!.lastSuccessAt }

    /** Miroir de 400 fichiers, dont 220 supprimés du téléphone. */
    private fun mirror(removed: Int = 220): Long {
        newProcess()
        repeat(400) { src.write("/Photos/f$it.txt", "x$it", t1) }
        val id = job(SyncMethod.SendMirror, keepVersions = 0)
        sync(id)
        repeat(removed) { src.files.remove("/Photos/f$it.txt") }
        return id
    }

    /** La synchro confirmée est coupée après 20 suppressions. */
    private fun confirmThenCut(id: Long, reason: StopReason = StopReason.System) {
        val control = RunControl()
        var deleted = 0
        hooks.delete = {
            if (deleted++ == 20) {
                control.requestStop(reason)
                throw CancellationException("coupé")
            }
        }
        runCatching { sync(id, plan = analyze(id).copy(deletionsConfirmed = true), control = control) }
        hooks.delete = null
        newProcess()
    }

    private fun refused(id: Long) {
        val before = left()
        val failure = sync(id, RunTrigger.Scheduled).failure
        assertTrue("$failure", failure is RunFailure.Unexpected && failure.message.startsWith(RunFailure.GUARD_MASS_DELETION))
        assertEquals(before, left())
    }

    @Test
    fun `coupee par le systeme - la reprise les finit`() {
        val id = mirror()
        confirmThenCut(id)
        assertEquals(380, left())
        assertEquals(RunState.Success, sync(id, RunTrigger.Resume).state)
        assertEquals(180, left())
        // Elles ne valaient que pour cette synchro-là.
        repeat(390) { src.files.remove("/Photos/f$it.txt") }
        refused(id)
    }

    @Test
    fun `coupee par le reseau, meme plusieurs fois et avant la connexion - la suivante les finit`() {
        val id = mirror()
        val plan = analyze(id).copy(deletionsConfirmed = true)
        dst.offline = true
        assertEquals(RunFailure.StorageUnreachable(2), sync(id, plan = plan).failure)
        dst.offline = false
        var deleted = 0
        hooks.delete = { if (deleted++ >= 20) throw StorageException(StorageError.Unreachable("coupure")) }
        newProcess()
        assertEquals(RunFailure.StorageUnreachable(2), sync(id, RunTrigger.Scheduled).failure)
        hooks.delete = null
        newProcess()
        assertEquals(RunState.Success, sync(id, RunTrigger.Scheduled).state)
        assertEquals(180, left())
    }

    @Test
    fun `d'autres suppressions apparues depuis passent toujours les garde-fous`() {
        val id = mirror()
        confirmThenCut(id)
        repeat(395) { src.files.remove("/Photos/f$it.txt") }
        refused(id)
        // Refusée, elle ne garde rien d'avance : l'Analyse montre tout.
        refused(id)
    }

    @Test
    fun `une suppression en plus n'est pas comptee avec celles deja confirmees`() {
        val id = mirror()
        confirmThenCut(id)
        src.files.remove("/Photos/f300.txt") // une seule : ordinaire pour un miroir
        assertEquals(RunState.Success, sync(id, RunTrigger.Resume).state)
        assertEquals(179, left())
    }

    @Test
    fun `fichiers modifies en face depuis la confirmation - redemandes`() {
        val id = mirror()
        confirmThenCut(id)
        repeat(220) { if ("/Backup/f$it.txt" in dst.files) dst.write("/Backup/f$it.txt", "modifié $it", t1 + hour) }
        refused(id)
    }

    @Test
    fun `arretee par l'utilisateur, trop vieille ou stockage change - redemandees`() {
        fun cut(reason: StopReason = StopReason.System): Long {
            dst.files.clear()
            return mirror().also { confirmThenCut(it, reason) }
        }
        refused(cut(StopReason.User))
        // Coupée, puis arrêtée pendant la pause.
        cut().let { id ->
            runBlocking { engine.abandon(id) }
            assertNull(runBlocking { db.runs().unfinishedForJob(id) })
            refused(id)
        }
        cut().let { id ->
            now += 25 * hour
            refused(id)
        }
        cut().let { id ->
            runBlocking { db.storages().upsert(db.storages().get(2)!!.copy(host = "autre-nas")) }
            refused(id)
        }
    }

    @Test
    fun `dossier vide confirme puis coupe - la reprise finit, sauf si autre chose est arrive`() {
        for (arrived in listOf(false, true)) {
            val id = mirror(removed = 400)
            confirmThenCut(id)
            if (arrived) dst.write("/Backup/arrive-apres.txt", "X", t1)
            val out = sync(id, RunTrigger.Resume)
            if (arrived) {
                assertEquals(RunFailure.FolderEmptied(1, "/Photos"), out.failure)
                assertEquals(381, left())
            } else {
                assertEquals(RunState.Success, out.state)
                assertEquals(0, left())
            }
        }
    }

    @Test
    fun `methode changee - seules les suppressions montrees se finissent a la reprise`() {
        for (another in listOf(false, true)) {
            val id = mirror(removed = 60)
            runBlocking { db.jobs().setLastSuccessAt(id, DELETIONS_TO_REVIEW) }
            confirmThenCut(id)
            assertEquals(DELETIONS_APPROVED, lastSuccess(id))
            if (another) src.files.remove("/Photos/f300.txt")
            if (another) {
                refused(id)
                assertEquals(DELETIONS_TO_REVIEW, lastSuccess(id))
                refused(id)
            } else {
                assertEquals(RunState.Success, sync(id, RunTrigger.Resume).state)
                assertEquals(340, left())
                assertEquals(now, lastSuccess(id))
            }
            dst.files.clear()
        }
    }

    @Test
    fun `methode changee, confirmation trop vieille ou perdue - tout est redemande`() {
        for (lost in listOf(false, true)) {
            val id = mirror(removed = 60)
            runBlocking { db.jobs().setLastSuccessAt(id, DELETIONS_TO_REVIEW) }
            confirmThenCut(id)
            if (lost) dir.deleteRecursively() else now += 25 * hour
            refused(id)
            assertEquals(DELETIONS_TO_REVIEW, lastSuccess(id))
            dst.files.clear()
        }
    }

    /** Sans aucune suppression à faire, une synchro qui n'a pas tout lu ne vaut pas la confirmation périmée. */
    @Test
    fun `methode changee, confirmation perdue et dossier illisible - ce qu'il cache reste a montrer`() {
        newProcess()
        src.write("/Photos/a.txt", "A", t1)
        repeat(3) { src.write("/Photos/d/f$it.txt", "x$it", t1) }
        val id = job(SyncMethod.SendMirror, keepVersions = 0)
        sync(id)
        runBlocking { db.jobs().setLastSuccessAt(id, DELETIONS_APPROVED) } // coupée, puis sa confirmation perdue
        src.files.remove("/Photos/d/f0.txt")
        dst.failNext["/Backup/d"] = StorageError.AccessDenied("/Backup/d")
        assertEquals(RunState.Partial, sync(id, RunTrigger.Scheduled).state)
        assertEquals(DELETIONS_TO_REVIEW, lastSuccess(id))
        refused(id)
    }
}
