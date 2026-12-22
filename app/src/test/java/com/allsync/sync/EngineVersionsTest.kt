package com.allsync.sync

import com.allsync.data.model.RunTrigger
import com.allsync.data.model.SyncMethod
import com.allsync.testing.MemoryStorage
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Anciennes versions : supprimées après 30 jours, d'après leur nom, une fois par jour. */
class EngineVersionsTest : EngineTestBase() {
    private val day = 24 * 3_600_000L
    private val t1 = 1_766_100_000_000L

    private fun stamp(ageMs: Long) = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
        .format(Instant.ofEpochMilli(now - ageMs).atZone(ZoneOffset.UTC))

    private fun version(s: MemoryStorage, root: String, rel: String, ageMs: Long, n: Int = 1, modifiedAt: Long = t1): String {
        val name = DefaultSyncEngine.versionName(rel.substringAfterLast('/'), stamp(ageMs), n, 255)
        return "$root/.allsync/versions/$rel/$name".also { s.write(it, "vieux", modifiedAt) }
    }

    @Test
    fun `chaque methode - seulement du cote ecrit, les versions de plus de 30 jours`() {
        for (method in SyncMethod.entries) {
            src.files.clear()
            dst.files.clear()
            src.write("/Photos/a.txt", "A", t1)
            dst.write("/Backup/a.txt", "A", t1)
            val all = listOf(src to "/Photos", dst to "/Backup").associate { (s, root) ->
                s to listOf(version(s, root, "d/parti.mp4", 31 * day), version(s, root, "d/recent.mp4", 29 * day))
            }
            val id = job(method)
            assertEquals("$method", RunState.Success, sync(id).state)
            for ((s, paths) in all) {
                val written = method == SyncMethod.TwoWay || (s === src) == method.name.startsWith("Receive")
                assertEquals("$method", !written, paths[0] in s.files)
                assertTrue("$method", paths[1] in s.files)
                assertEquals("$method", !written, paths[0].substringBeforeLast('/') in s.dirs)
            }
        }
    }

    @Test
    fun `l'age vient du nom, jamais de la date du fichier - ce qui n'est pas une version reste`() {
        src.write("/Photos/a.txt", "A", t1)
        // Vieille photo mise de côté hier : gardée. Fichier « récent » mis de côté il y a longtemps : supprimé.
        val yesterday = version(dst, "/Backup", "a.txt", day, modifiedAt = 1_000_000_000_000L)
        val old = version(dst, "/Backup", "a.txt", 40 * day, n = 2, modifiedAt = now)
        val base = "/Backup/.allsync/versions"
        val foreign = listOf(
            "$base/a.txt/a.txt", "$base/a.txt/notes.20200101-000000.txt", "$base/a.txt/a.20200101-000000.jpg",
            "$base/a.txt/a.20201399-000000.txt", "$base/a.txt/a.20200101-000000-1.txt", "$base/a.txt/a.20200101-000000.txt.bak",
            "$base/a.20200101-000000.txt", "/Backup/.allsync/autre/a.txt/a.20200101-000000.txt",
            "/Backup/x.txt/x.20200101-000000.txt",
        )
        foreign.forEach { dst.write(it, "perso", 1_000_000_000_000L) }
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(id).state)
        assertNull(dst.files[old])
        (foreign + yesterday).forEach { assertNotNull(it, dst.files[it]) }
    }

    @Test
    fun `une fois par jour, et seulement apres une synchro reussie`() {
        src.write("/Photos/a.txt", "A", t1)
        val id = job(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(id).state)
        val old = version(dst, "/Backup", "b.txt", 31 * day)
        assertEquals(RunState.Success, sync(id, RunTrigger.Scheduled).state)
        assertNotNull(dst.files[old]) // déjà fait aujourd'hui
        now += day
        dst.offline = true
        assertEquals(RunState.Failed, sync(id, RunTrigger.Scheduled).state)
        dst.offline = false
        src.skipped["/Photos/illisible"] = listOf(com.allsync.storage.SkippedEntry.UndecodableName)
        assertEquals(RunState.Partial, sync(id, RunTrigger.Scheduled).state)
        assertNotNull(dst.files[old])
        src.skipped.clear()
        assertEquals(RunState.Success, sync(id, RunTrigger.Scheduled).state)
        assertNull(dst.files[old])
        assertTrue("/Backup/.allsync/versions" in dst.dirs)
    }

    @Test
    fun `le nombre de versions s'applique toujours, et 0 version n'empeche pas les vieilles de partir`() {
        src.write("/Photos/a.txt", "A", t1)
        val recent = (1..4).map { version(dst, "/Backup", "a.txt", it * day) }
        val id = job(SyncMethod.SendOnly, keepVersions = 2)
        assertEquals(RunState.Success, sync(id).state)
        src.write("/Photos/a.txt", "A2", t1 + day)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(2, versions(dst, "/Backup").size)
        assertNotNull(dst.files[recent[0]])
        val none = job(SyncMethod.SendOnly, keepVersions = 0)
        val old = version(dst, "/Backup", "c.txt", 31 * day)
        assertEquals(RunState.Success, sync(none).state)
        assertNull(dst.files[old])
        assertNotNull(dst.files[recent[0]])
    }

    @Test
    fun `noms trop longs - l'horodatage reste dans le nom`() {
        for (name in listOf("é".repeat(125) + ".jpg", "a".repeat(250) + ".txt", "Phrase. " + "à".repeat(120), "x".repeat(255))) {
            for (n in listOf(1, 2, 12)) {
                val v = DefaultSyncEngine.versionName(name, stamp(31 * day), n, 255)
                assertTrue(v, v.toByteArray().size <= 255)
                val at = DefaultSyncEngine.versionTime(name, v, 255)
                assertEquals(v, (now - 31 * day) / 1000, at!! / 1000)
                assertNull(DefaultSyncEngine.versionTime("autre$name".take(100), v, 255))
            }
        }
    }
}
