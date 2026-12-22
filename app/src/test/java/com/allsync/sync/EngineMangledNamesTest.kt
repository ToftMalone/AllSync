package com.allsync.sync

import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageCapabilities
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** Noms que le serveur montre autrement, sans serveur SMB ([EngineSmbNamesIT] fait la même chose contre Samba). */
class EngineMangledNamesTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L

    override fun destinationCaps() = StorageCapabilities(atomicReplace = true, mangledNames = true)

    private fun failed(runId: Long) = runBlocking { db.runs().failedItems(runId) }.map { it.path }.toSet()

    @Test
    fun `refuse a l'envoi, jamais supprime du telephone`() {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.SendMirror, SyncMethod.SendThenDelete, SyncMethod.TwoWay)) {
            src.write("/Photos/R.E.M./a.mp3", "A", t1)
            src.write("/Photos/con.txt", "C", t1)
            val id = job(method)
            repeat(2) {
                val out = sync(id)
                assertEquals("$method", RunState.Partial, out.state)
                assertEquals(setOf("R.E.M.", "R.E.M./a.mp3", "con.txt"), failed(out.runId) + "R.E.M.")
                assertEquals(setOf("R.E.M./a.mp3", "con.txt"), tree(src, "/Photos").keys)
                assertEquals(emptySet<String>(), tree(dst, "/Backup").keys)
            }
        }
    }

    @Test
    fun `copie au faux nom sur le telephone - rien ne bouge tant qu'elle est la`() {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.ReceiveMirror, SyncMethod.ReceiveOnly, SyncMethod.SendMirror)) {
            src.files.clear()
            src.write("/Photos/RP85G1~P/a.mp3", "A", t1)
            dst.write("/Backup/R.E.M./a.mp3", "A", t1)
            dst.aliases["/Backup/R.E.M."] = "RP85G1~P"
            val before = tree(src, "/Photos") to tree(dst, "/Backup")
            val id = job(method)
            repeat(2) {
                val out = sync(id)
                assertEquals("$method", RunState.Partial, out.state)
                assertEquals(setOf("RP85G1~P"), failed(out.runId))
                assertEquals("$method", before, tree(src, "/Photos") to tree(dst, "/Backup"))
            }
        }
    }
}
