package com.allsync.sync

import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.SyncMethod
import com.allsync.storage.SkippedEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Éléments signalés par `list` sans être utilisables (liens non suivis, noms illisibles) : inconnus, jamais absents. */
class EngineSkippedEntriesTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val t2 = t1 + 3_600_000

    /** Le dossier 2023 du NAS devient un lien : la liste ne montre plus que le lien. */
    private fun linkRemote2023() {
        dst.files.keys.removeAll { it.startsWith("/Backup/2023/") }
        dst.dirs -= "/Backup/2023"
        dst.skipped["/Backup/2023"] = listOf(SkippedEntry.NotFollowed)
    }

    @Test
    fun `dossier distant remplace par un lien - rien n'est supprime ni recopie, l'etat est garde, avec chaque methode`() {
        for (method in SyncMethod.entries) {
            tearDownBase()
            setUpBase()
            for (s in listOf(src to "/Photos", dst to "/Backup")) {
                s.first.write("${s.second}/a.txt", "A", t1)
                s.first.write("${s.second}/2023/p.jpg", "photo", t1)
            }
            // État commun posé par une synchro à double sens (« … puis supprimer » viderait un côté).
            val id = job(SyncMethod.TwoWay)
            assertEquals(RunState.Success, sync(id).state)
            runBlocking { db.jobs().upsert(db.jobs().get(id)!!.copy(method = method.name)) }
            linkRemote2023()
            src.write("/Photos/2023/nouveau.jpg", "N", t2)
            repeat(2) {
                val out = sync(id)
                assertEquals("$method", RunState.Success, out.state)
                assertEquals("$method", 0, run(out.runId).errors)
                assertEquals("$method", "photo", src.read("/Photos/2023/p.jpg"))
                assertNull("$method", dst.read("/Backup/2023/nouveau.jpg"))
                assertTrue("$method", states(id).any { it.key == "2023/p.jpg" })
                assertTrue("$method", conflicts(id).isEmpty())
            }
        }
    }

    @Test
    fun `lien de fichier casse - le fichier du telephone reste, puis la synchro reprend quand il est repare`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/b.txt", "B", t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        val file = dst.files.remove("/Backup/a.txt")!!
        dst.skipped["/Backup/a.txt"] = listOf(SkippedEntry.NotFollowed)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A", src.read("/Photos/a.txt"))
        dst.skipped.clear()
        dst.files["/Backup/a.txt"] = file
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertEquals(2, run(out.runId).unchanged)
    }

    @Test
    fun `tout le contenu connu est derriere un lien - pas de dossier introuvable, rien de supprime`() {
        src.write("/Photos/2023/p.jpg", "photo", t1)
        val id = job(SyncMethod.TwoWay)
        sync(id)
        linkRemote2023()
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("photo", src.read("/Photos/2023/p.jpg"))
    }

    @Test
    fun `un dossier qui contient un lien n'est pas vide - il reste, ses fichiers partent`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/d/x.txt", "X", t1)
        val id = job(SyncMethod.SendMirror)
        sync(id)
        dst.skipped["/Backup/d/lien"] = listOf(SkippedEntry.NotFollowed)
        src.files.remove("/Photos/d/x.txt")
        src.dirs -= "/Photos/d"
        val plan = analyze(id)
        assertTrue(plan.actions.none { it.isDirectory && it.type == ActionType.DeleteOnDestination })
        assertEquals(RunState.Success, sync(id).state)
        assertNull(dst.read("/Backup/d/x.txt"))
        assertTrue("/Backup/d" in dst.dirs)
    }

    @Test
    fun `reception puis suppression - le dossier vide de ses fichiers reste s'il contient un lien`() {
        dst.write("/Backup/d/x.txt", "X", t1)
        dst.skipped["/Backup/d/lien"] = listOf(SkippedEntry.NotFollowed)
        val id = job(SyncMethod.ReceiveThenDelete)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("X", src.read("/Photos/d/x.txt"))
        assertNull(dst.read("/Backup/d/x.txt"))
        assertTrue("/Backup/d" in dst.dirs)
    }

    @Test
    fun `nom illisible - signale une seule fois, rien n'est touche`() {
        src.write("/Photos/a.txt", "A", t1)
        src.write("/Photos/caf\uFFFD.txt", "C", t1)
        dst.skipped["/Backup/caf\uFFFD.txt"] = listOf(SkippedEntry.UndecodableName, SkippedEntry.UndecodableName)
        val id = job(SyncMethod.SendOnly)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        val error = runBlocking { db.runs().failedItems(out.runId) }.single()
        assertEquals("caf\uFFFD.txt", error.path)
        assertEquals(FileErrorKind.NameNotAllowed.name, error.errorKind)
        assertEquals(mapOf("a.txt" to "A"), tree(dst, "/Backup"))
    }

    @Test
    fun `versions - un element inutilisable du dossier de versions n'est ni compte ni supprime`() {
        src.write("/Photos/a.txt", "v1", t1)
        val id = job(SyncMethod.SendMirror, keepVersions = 1)
        sync(id)
        dst.skipped["/Backup/.allsync/versions/a.txt/a.99990101-000000.txt"] = listOf(SkippedEntry.NotFollowed)
        src.write("/Photos/a.txt", "v2", t2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("v1", dst.read("/Backup/.allsync/versions/" + versions(dst, "/Backup").single()))
    }
}
