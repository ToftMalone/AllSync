package com.allsync.sync

import com.allsync.data.model.FileErrorKind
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
}
