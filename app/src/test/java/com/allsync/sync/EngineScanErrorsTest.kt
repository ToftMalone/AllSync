package com.allsync.sync

import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Sous-dossiers que le parcours n'arrive pas à lire : nouvel essai, bonne raison dans le bilan, jamais pris pour supprimés. */
class EngineScanErrorsTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val listed = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** [error] pour les [times] premières lectures de [path]. */
    private fun failList(path: String, times: Int = Int.MAX_VALUE, error: StorageError) {
        listed.clear()
        hooks.list = {
            val n = listed.merge(it, 1, Int::plus)!!
            if (it == path && n <= times) throw StorageException(error)
        }
    }

    private fun synced(method: SyncMethod): Long {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/d/b.txt", "B", t1)
        val id = job(method)
        assertEquals(RunState.Success, sync(id).state)
        return id
    }

    private fun failures(out: SyncOutcome) = runBlocking { db.runs().failedItems(out.runId) }.map { it.path to it.errorKind }

    @Test
    fun `erreur passagere en listant un sous-dossier - nouvel essai, rien n'est saute`() {
        for (error in listOf(StorageError.Protocol("HTTP 500"), StorageError.Busy("/Backup/d"), StorageError.Io("coupure"))) {
            tearDownBase()
            setUpBase()
            val id = synced(SyncMethod.TwoWay)
            dst.write("/Backup/d/neuf.txt", "N", t1)
            failList("/Backup/d", times = 2, error)
            val out = sync(id)
            assertEquals("$error", RunState.Success, out.state)
            assertEquals("$error", "N", src.read("/Photos/d/neuf.txt"))
        }
    }

    @Test
    fun `sous-dossier toujours en erreur - signale avec la vraie raison, rien n'est touche dedans`() {
        for ((error, kind) in listOf(
            StorageError.Protocol("HTTP 500") to FileErrorKind.Network,
            StorageError.Busy("/Backup/d") to FileErrorKind.Other,
            StorageError.AccessDenied("/Backup/d") to FileErrorKind.AccessDenied,
        )) {
            tearDownBase()
            setUpBase()
            val id = synced(SyncMethod.TwoWay)
            failList("/Backup/d", error = error)
            val out = sync(id)
            assertEquals("$error", RunState.Partial, out.state)
            assertEquals(listOf("d" to kind.name), failures(out))
            assertEquals("$error", if (error.transient) 3 else 1, listed["/Backup/d"])
            assertEquals("B", src.read("/Photos/d/b.txt"))
            assertTrue(states(id).any { it.key == "d/b.txt" })
        }
    }

    @Test
    fun `sous-dossier supprime pendant le parcours - inconnu cette fois, sans erreur, puis supprime en face`() {
        val id = synced(SyncMethod.TwoWay)
        hooks.list = {
            if (it == "/Backup/d") {
                dst.files.remove("/Backup/d/b.txt")
                dst.dirs -= "/Backup/d"
            }
        }
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(0, run(out.runId).errors)
        assertEquals("B", src.read("/Photos/d/b.txt"))
        assertTrue(states(id).any { it.key == "d/b.txt" })
        hooks.list = null
        assertEquals(RunState.Success, sync(id).state)
        assertNull(src.read("/Photos/d/b.txt"))
    }

    @Test
    fun `racine du job disparue pendant le parcours - echec, pas une reussite qui n'a rien vu`() {
        for (reached in listOf("/Backup/d", "/Backup/d/e")) {
            tearDownBase()
            setUpBase()
            src.write("/Photos/d/e/c.txt", "C", t1)
            val id = synced(SyncMethod.TwoWay)
            hooks.list = {
                if (it == reached) {
                    dst.files.clear()
                    dst.dirs.removeAll { d -> d != "/" }
                }
            }
            assertEquals(reached, RunFailure.FolderMissing(2, "/Backup"), sync(id).failure)
            assertEquals("C", src.read("/Photos/d/e/c.txt"))
            assertTrue(states(id).any { it.key == "d/e/c.txt" })
        }
    }

    @Test
    fun `sous-dossier montre par le serveur mais introuvable - signale, pas passe sous silence`() {
        val id = synced(SyncMethod.SendOnly)
        failList("/Backup/d", error = StorageError.NotFound("/Backup/d"))
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        assertEquals(listOf("d" to FileErrorKind.NotFound.name), failures(out))
    }

    @Test
    fun `un serveur qui refuse tous les dossiers ne fait pas durer le parcours`() {
        repeat(60) { dst.write("/Backup/d$it/x.txt", "X", t1) }
        val id = job(SyncMethod.ReceiveOnly)
        listed.clear()
        hooks.list = {
            listed.merge(it, 1, Int::plus)
            if (it.startsWith("/Backup/d")) throw StorageException(StorageError.Protocol("HTTP 500"))
        }
        val out = sync(id)
        assertEquals(60, failures(out).size)
        val retries = listed.filterKeys { it.startsWith("/Backup/d") }.values.sum() - 60
        assertTrue("$retries", retries in 2..Scanner.MAX_RETRIES)
    }

    // ---- Dossiers qu'Android ferme à toutes les apps -------------------------------------------------------------------

    @Test
    fun `job sur la racine du telephone - Android data et obb sont ignores sans erreur et rien n'est supprime en face`() {
        for (method in SyncMethod.entries) for (root in listOf("/", "/Android")) {
            tearDownBase()
            setUpBase()
            val inside = if (root == "/") "Android/" else ""
            src.write("/Android/data/com.x/f.txt", "F", t1)
            src.write("/Android/obb/com.x/o.obb", "O", t1)
            src.write("/Android/media/com.x/m.jpg", "M", t1)
            dst.write("/Backup/${inside}data/com.x/vieux.txt", "V", t1)
            dst.write("/Backup/${inside}media/com.x/m.jpg", "M", t1)
            hooks.list = { if (it.startsWith("/Android/data") || it.startsWith("/Android/obb")) throw StorageException(StorageError.AccessDenied(it)) }
            val id = job(method, sourcePath = root)
            repeat(2) {
                val out = sync(id)
                assertEquals("$method $root", RunState.Success, out.state)
                assertEquals("$method $root", 0, run(out.runId).errors)
            }
            assertEquals("$method $root", "V", dst.read("/Backup/${inside}data/com.x/vieux.txt"))
            assertNull("$method $root", src.read("/Android/data/com.x/vieux.txt"))
            assertNull("$method $root", dst.read("/Backup/${inside}obb/com.x/o.obb"))
        }
    }

    @Test
    fun `un dossier Android data ailleurs que la - synchronise comme un autre`() {
        src.write("/Photos/Android/data/f.txt", "F", t1)
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("F", dst.read("/Backup/Android/data/f.txt"))
        dst.write("/Android/data/g.txt", "G", t1) // le NAS n'est pas un téléphone
        val other = job(SyncMethod.ReceiveOnly, sourcePath = "/Recu", destinationPath = "/")
        assertEquals(RunState.Success, sync(other).state)
        assertEquals("G", src.read("/Recu/Android/data/g.txt"))
    }
}
