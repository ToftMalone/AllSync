package com.allsync.sync

import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Side
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.testing.MemoryStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Un dossier vidé (ou qui en a l'air), avec chaque méthode : rien sans confirmation, puis ce que l'Analyse a montré. */
class EngineEmptiedSideTest : EngineTestBase() {
    private val t1 = 1_766_100_000_000L
    private val keepsState = SyncMethod.entries.filter { !it.deletesAfterTransfer }

    private fun storage(side: Side) = if (side == Side.Local) src else dst
    private fun root(side: Side) = if (side == Side.Local) "/Photos" else "/Backup"
    private fun failure(side: Side) = RunFailure.FolderEmptied(if (side == Side.Local) 1L else 2L, root(side))

    /** Deux fichiers synchronisés avec [method]. */
    private fun synced(method: SyncMethod, keepVersions: Int = 5): Long {
        reset()
        for ((s, r) in listOf(src to "/Photos", dst to "/Backup")) {
            s.write("$r/a.txt", "A", t1)
            s.write("$r/d/b.txt", "B", t1)
        }
        val id = job(method, keepVersions = keepVersions)
        assertEquals("$method", RunState.Success, sync(id).state)
        return id
    }

    private fun reset() {
        rebuildEngine()
        for ((s, r) in listOf(src to "/Photos", dst to "/Backup")) {
            s.files.clear()
            s.skipped.clear()
            s.dirs.removeAll { it.startsWith("$r/") }
            s.dirs += r
        }
        runBlocking { db.jobs().all().forEach { db.jobs().delete(it.id) } }
    }

    private fun empty(side: Side) = storage(side).run {
        files.clear()
        dirs.removeAll { it.startsWith(root(side) + "/") }
    }

    private fun content(s: MemoryStorage) = s.files.filterKeys { "/.allsync/" !in it }.mapValues { it.value.bytes.decodeToString() }

    @Test
    fun `Envoyer uniquement, telephone vide - reussi, rien n'est copie ni supprime, l'etat reste`() {
        val id = synced(SyncMethod.SendOnly)
        val before = content(dst)
        val states = states(id).toSet()
        empty(Side.Local)
        assertTrue(analyze(id).run { emptiedSides.isEmpty() && toCopy == 0 && toDelete == 0 })
        for (trigger in listOf(RunTrigger.Scheduled, RunTrigger.Manual)) {
            val out = sync(id, trigger)
            assertEquals(RunState.Success, out.state)
            assertEquals(0, run(out.runId).let { it.sent + it.received + it.deleted + it.errors })
        }
        assertEquals(before, content(dst))
        assertTrue(content(src).isEmpty())
        assertEquals(states, states(id).toSet())
        // Distant vidé aussi : toujours rien à faire.
        empty(Side.Remote)
        assertEquals(RunState.Success, sync(id, RunTrigger.Scheduled).state)
    }

    @Test
    fun `chaque methode, un cote vide - refuse sans confirmation, applique depuis l'Analyse`() {
        for (method in keepsState) for (side in Side.entries) {
            if (method == SyncMethod.SendOnly && side == Side.Local) continue
            val what = "$method $side"
            val id = synced(method)
            val other = if (side == Side.Local) Side.Remote else Side.Local
            empty(side)
            val kept = content(storage(other))
            for (trigger in RunTrigger.entries) {
                val out = sync(id, trigger)
                assertEquals(what, RunState.Failed, out.state)
                assertEquals(what, failure(side), out.failure)
            }
            val plan = analyze(id)
            assertEquals(what, setOf(side), plan.emptiedSides)
            // Analysé mais pas confirmé, ou confirmé mais pas lancé à la main.
            assertEquals(what, failure(side), sync(id, plan = plan).failure)
            assertEquals(what, failure(side), sync(id, RunTrigger.Resume, plan.copy(deletionsConfirmed = true)).failure)
            assertEquals(what, kept, content(storage(other)))
            assertTrue(what, content(storage(side)).isEmpty())

            val out = sync(id, plan = plan.copy(deletionsConfirmed = true))
            assertEquals(what, RunState.Success, out.state)
            val sender = when (method) {
                SyncMethod.SendOnly, SyncMethod.SendMirror -> Side.Local
                SyncMethod.ReceiveOnly, SyncMethod.ReceiveMirror -> Side.Remote
                else -> null
            }
            val copied = side != sender && method != SyncMethod.TwoWay
            val deleted = method == SyncMethod.TwoWay || side == sender && method.isMirror
            assertEquals(what, if (copied) 2 else 0, content(storage(side)).size)
            assertEquals(what, if (deleted) emptyMap() else kept, content(storage(other)))
            assertEquals(what, plan.toCopy, run(out.runId).let { it.sent + it.received })
            assertEquals(what, if (deleted) 2 else 0, versions(storage(other), root(other)).size)
            // Débloqué : la suivante, automatique, passe.
            assertEquals(what, RunState.Success, sync(id, RunTrigger.Scheduled).state)
        }
    }

    @Test
    fun `les deux cotes vides - a confirmer, puis oublie`() {
        for (method in keepsState - SyncMethod.SendOnly) {
            val id = synced(method)
            Side.entries.forEach(::empty)
            assertEquals("$method", failure(Side.Local), sync(id, RunTrigger.Scheduled).failure)
            val plan = analyze(id)
            assertEquals(Side.entries.toSet(), plan.emptiedSides)
            assertEquals(RunState.Success, sync(id, plan = plan.copy(deletionsConfirmed = true)).state)
            src.write("/Photos/n.txt", "N", t1)
            dst.write("/Backup/m.txt", "M", t1)
            assertTrue("$method", sync(id, RunTrigger.Scheduled).failure !is RunFailure.FolderEmptied)
        }
    }

    @Test
    fun `« … puis supprimer » - le cote qui envoie est vide apres chaque passage, sans alerte`() {
        for (method in listOf(SyncMethod.SendThenDelete, SyncMethod.ReceiveThenDelete)) {
            val id = synced(method)
            val receiver = if (method == SyncMethod.SendThenDelete) Side.Remote else Side.Local
            val kept = content(storage(receiver))
            assertEquals(2, kept.size)
            assertEquals(RunState.Success, sync(id, RunTrigger.Scheduled).state)
            assertEquals(kept, content(storage(receiver)))
        }
    }

    @Test
    fun `disque rebranche entre l'Analyse et la confirmation - rien n'est supprime`() {
        for ((method, side) in listOf(SyncMethod.SendMirror to Side.Local, SyncMethod.ReceiveMirror to Side.Remote,
            SyncMethod.TwoWay to Side.Local, SyncMethod.TwoWay to Side.Remote)) {
            val id = synced(method)
            val saved = storage(side).files.toMap()
            val dirs = storage(side).dirs.toSet()
            val before = content(src) to content(dst)
            empty(side)
            val plan = analyze(id).copy(deletionsConfirmed = true)
            assertEquals(2, plan.toDeleteOnRemote + plan.toDeleteOnLocal)
            storage(side).files += saved
            storage(side).dirs += dirs
            val out = sync(id, plan = plan)
            assertEquals("$method", RunState.Success, out.state)
            assertEquals(0, run(out.runId).deleted)
            assertEquals(before, content(src) to content(dst))
        }
    }

    @Test
    fun `une suppression que l'Analyse n'a pas montree n'est pas confirmee`() {
        val id = synced(SyncMethod.SendMirror)
        empty(Side.Local)
        val plan = analyze(id).copy(deletionsConfirmed = true)
        dst.write("/Backup/arrive-apres.txt", "X", t1)
        assertEquals(failure(Side.Local), sync(id, plan = plan).failure)
        assertEquals(3, content(dst).size)
    }

    @Test
    fun `suppression choisie dans un conflit - comptee une fois, meme si l'analyse est refaite`() {
        val id = synced(SyncMethod.TwoWay)
        src.files.remove("/Photos/a.txt")
        dst.write("/Backup/a.txt", "A modifié", t1 + 3_600_000)
        val conflict = analyze(id).conflicts.single()
        runBlocking { db.conflicts().setChoice(conflict.id, "Local") }
        val plan = analyze(id)
        assertEquals(0, plan.toDelete + plan.toDeleteOnRemote)
        assertEquals(com.allsync.data.model.ConflictChoice.Local, plan.conflicts.single().choice)
        assertEquals(1, run(sync(id, plan = plan.copy(deletionsConfirmed = true)).runId).deleted)
        assertEquals(setOf("/Backup/d/b.txt"), content(dst).keys)
    }

    @Test
    fun `dossier demonte ou illisible - jamais pris pour un dossier vide`() {
        for (method in SyncMethod.entries) for (side in Side.entries) for (how in listOf("absent", "refuse", "coupe", "sous-dossiers")) {
            val what = "$method $side $how"
            val id = synced(method)
            // Du nouveau de chaque côté pour les méthodes qui déplacent.
            val confirmed = analyze(id).copy(deletionsConfirmed = true)
            val r = root(side)
            val before = content(src) to content(dst)
            val real = storage(side)
            if (how == "sous-dossiers") {
                // Tout le contenu est là mais ne se lit pas : signalé par le parcours, donc inconnu.
                val files = real.files.toMap()
                real.files.clear()
                files.keys.forEach { real.skipped[it] = listOf(SkippedEntry.NotFollowed) }
                real.dirs.removeAll { it.startsWith("$r/") }
                real.skipped["$r/d"] = listOf(SkippedEntry.NotFollowed)
            } else {
                engine = DefaultSyncEngine(db, object : StorageClientFactory {
                    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                        val c = (if (storage.id == 1L) src else dst).client()
                        if (c.capabilities !== real.capabilities) return c
                        fun gone(path: String): StorageException? = if (path != r && !path.startsWith("$r/")) null else when (how) {
                            "absent" -> StorageException(StorageError.NotFound(path))
                            "refuse" -> StorageException(StorageError.AccessDenied(path))
                            else -> StorageException(StorageError.Unreachable("coupure"))
                        }
                        return object : StorageClient by c {
                            override suspend fun stat(path: String) = if (how == "absent" && gone(path) != null) null else c.stat(path)
                            override suspend fun list(path: String): List<RemoteEntry> = gone(path)?.let { throw it } ?: c.list(path)
                        }
                    }
                }, { now }, listOf(0L, 0L))
            }
            for (plan in listOf(null, confirmed, runCatching { analyze(id) }.getOrNull()?.copy(deletionsConfirmed = true))) {
                val out = sync(id, plan = plan)
                assertTrue("$what ${out.failure}", out.failure !is RunFailure.FolderEmptied)
                assertEquals(what, 0, run(out.runId).deleted)
                if (how == "sous-dossiers") continue
                assertEquals(what, before, content(src) to content(dst))
            }
            val otherSide = if (side == Side.Local) dst else src
            assertEquals(what, if (side == Side.Local) before.second else before.first, content(otherSide))
        }
    }
}
