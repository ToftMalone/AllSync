package com.allsync.sync

import com.allsync.data.db.FileStateEntity
import com.allsync.data.model.SyncMethod
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Noms jamais synchronisés : corbeille et fichiers en cours d'Android, dossier interne d'AllSync sous une autre casse. */
class EngineIgnoredNamesTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val junk = ".trashed-1768000000-IMG.jpg"

    @Test
    fun `photo mise a la corbeille - pas renvoyee, et l'ancien envoi n'est ni recu ni supprime, avec chaque methode`() {
        for (method in SyncMethod.entries) {
            tearDownBase()
            setUpBase()
            src.write("/Photos/a.jpg", "A", t1)
            dst.write("/Backup/a.jpg", "A", t1)
            src.write("/Photos/$junk", "photo", t1)
            src.write("/Photos/.pending-1768000000-film.mp4", "partiel", t1)
            dst.write("/Backup/.trashed-1767000000-VIEUX.jpg", "vieux", t1) // envoyé par une version précédente
            val id = job(method)
            // Ligne d'état d'une version précédente, pour un nom maintenant ignoré.
            runBlocking {
                db.fileStates().upsert(FileStateEntity(jobId = id, key = ".trashed-1767000000-vieux.jpg",
                    path = ".trashed-1767000000-VIEUX.jpg", isDirectory = false, srcSize = 5, srcModified = t1,
                    dstSize = 5, dstModified = t1, syncedAt = t1))
            }
            assertEquals("$method", RunState.Success, sync(id).state)
            assertEquals("$method", "photo", src.read("/Photos/$junk"))
            assertEquals("$method", "partiel", src.read("/Photos/.pending-1768000000-film.mp4"))
            assertEquals("$method", "vieux", dst.read("/Backup/.trashed-1767000000-VIEUX.jpg"))
            assertNull("$method", dst.read("/Backup/$junk"))
            assertNull("$method", src.read("/Photos/.trashed-1767000000-VIEUX.jpg"))
            assertTrue("$method", states(id).none { "trashed" in it.key })
        }
    }

    @Test
    fun `fichier distant nomme allsync ou dossier AllSync - ignores, le reste passe`() {
        dst.write("/Backup/.allsync", "fichier", t1)
        dst.write("/Backup/x/.AllSync/versions/a.txt/a.99990101-000000.txt", "piège", t1)
        dst.write("/Backup/z.txt", "Z", t1)
        val id = job(SyncMethod.ReceiveOnly)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("Z", src.read("/Photos/z.txt"))
        assertTrue(src.files.keys.none { "allsync" in it.lowercase() })
        assertEquals("fichier", dst.read("/Backup/.allsync"))
    }

    @Test
    fun `exclusion de la corbeille Synology`() {
        dst.write("/Backup/#recycle/vieux.txt", "V", t1)
        dst.write("/Backup/a.txt", "A", t1)
        val id = job(SyncMethod.ReceiveOnly, exclude = "#recycle/")
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(mapOf("a.txt" to "A"), tree(src, "/Photos"))
    }
}
