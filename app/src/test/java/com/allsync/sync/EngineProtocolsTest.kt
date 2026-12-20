package com.allsync.sync

import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val T1 = 1_766_100_000_000L
private const val T2 = T1 + 3_600_000

/** Destination « FTP » : pas de setModified, tolérance de 60 s, pas de remplacement atomique. */
class EngineFtpLikeTest : EngineTestBase() {
    override fun destinationCaps() =
        StorageCapabilities(mtimeToleranceMs = 60_000, setModified = false, atomicReplace = false, resumeWrite = false)

    @Test
    fun `sans setModified - la date relue est memorisee, pas de recopie ensuite (decalage d'horloge)`() {
        dst.now = T1 + 7 * 3_600_000 // horloge du serveur décalée de 7 h
        src.write("/Photos/a.txt", "A", T1)
        val id = job(SyncMethod.SendMirror)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals(dst.now, mtime(dst, "/Backup/a.txt"))
        hooks.reads.clear()
        assertEquals(RunState.Success, sync(id).state)
        assertTrue(hooks.reads.isEmpty())
        // La source change : recopie, ancienne version gardée malgré l'absence de remplacement atomique.
        src.write("/Photos/a.txt", "A2", T2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A2", dst.read("/Backup/a.txt"))
        assertEquals(1, versions(dst, "/Backup").size)
    }

    @Test
    fun `tolerance de 60 s - meme taille et 30 s d'ecart = identiques`() {
        src.write("/Photos/a.txt", "A", T1)
        dst.write("/Backup/a.txt", "B", T1 + 30_000)
        src.write("/Photos/b.txt", "B", T1)
        dst.write("/Backup/b.txt", "C", T1 + 90_000)
        val id = job(SyncMethod.TwoWay)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals(listOf("b.txt"), conflicts(id).map { it.path })
    }

    @Test
    fun `dates a la minute - le plus recent gagne ne tranche pas, le conflit reste a trancher`() {
        src.write("/Photos/a.txt", "A", T1)
        val id = job(SyncMethod.TwoWay, policy = ConflictPolicy.NewestWins)
        sync(id)
        // LIST lu dans le mauvais fuseau : la copie du serveur paraît plus récente de deux heures.
        src.write("/Photos/a.txt", "téléphone", T2)
        dst.write("/Backup/a.txt", "serveur", T2 + 2 * 3_600_000)
        assertEquals(RunState.Conflicts, sync(id).state)
        assertEquals("téléphone", src.read("/Photos/a.txt"))
        assertEquals("serveur", dst.read("/Backup/a.txt"))
    }

    @Test
    fun `sans versions et sans remplacement atomique - echange en trois renommages, aucun reste`() {
        src.write("/Photos/a.txt", "A", T1)
        val id = job(SyncMethod.SendMirror, keepVersions = 0)
        sync(id)
        src.write("/Photos/a.txt", "A-nouveau", T2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A-nouveau", dst.read("/Backup/a.txt"))
        assertTrue(versions(dst, "/Backup").isEmpty())
        assertTrue(dst.files.keys.none { it.contains("allsync") })
    }

    @Test
    fun `envoyer puis supprimer sans setModified - suppression ratee deux fois dans un sous-dossier, puis supprime sans conflit`() {
        dst.now = T1 + 7 * 3_600_000 // la date du distant est celle de l'envoi
        src.write("/Photos/sub/a.jpg", "AAA", T1)
        val id = job(SyncMethod.SendThenDelete)
        hooks.delete = { p -> if (p == "/Photos/sub/a.jpg") throw StorageException(StorageError.AccessDenied(p)) }
        assertEquals(RunState.Partial, sync(id).state)
        assertTrue("copie enregistrée", states(id).any { it.key == "sub/a.jpg" })
        // Le dossier « sub », identique, n'oublie que sa propre ligne : l'état de la copie de a.jpg reste.
        assertEquals(RunState.Partial, sync(id).state)
        assertTrue("l'état de la copie survit à l'oubli du dossier", states(id).any { it.key == "sub/a.jpg" })
        hooks.delete = null
        val out = sync(id)
        assertEquals(RunState.Success, out.state)
        assertTrue(conflicts(id).isEmpty())
        assertEquals(null, src.read("/Photos/sub/a.jpg"))
        assertEquals("AAA", dst.read("/Backup/sub/a.jpg"))
        assertEquals("pas recopié", 0, run(out.runId).sent)
    }
}

/** Destination insensible à la casse (SMB). */
class EngineCaseInsensitiveTest : EngineTestBase() {
    override fun destinationCaps() = StorageCapabilities(atomicReplace = true, caseInsensitive = true)

    @Test
    fun `casse differente = meme fichier, ecrit sous le nom existant`() {
        src.write("/Photos/IMG.JPG", "A", T1)
        dst.write("/Backup/img.jpg", "A", T1)
        val id = job(SyncMethod.SendMirror)
        assertEquals(RunState.Success, sync(id).state)
        assertTrue(hooks.reads.isEmpty())
        src.write("/Photos/IMG.JPG", "A2", T2)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("A2", dst.read("/Backup/img.jpg"))
        assertEquals(1, tree(dst, "/backup").size)
    }

    @Test
    fun `deux noms qui ne different que par la casse - un seul synchronise, l'autre en erreur de fichier`() {
        src.write("/Photos/a.txt", "1", T1)
        src.write("/Photos/A.txt", "22", T1)
        val id = job(SyncMethod.SendOnly)
        val plan = analyze(id)
        assertEquals(1, plan.toCopy)
        assertEquals(0, plan.ignored)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state)
        assertEquals(1, tree(dst, "/backup").size)
        val error = runBlocking { db.runs().failedItems(out.runId) }.single()
        assertEquals("a.txt", error.path)
        assertEquals(FileErrorKind.NameNotAllowed.name, error.errorKind)
    }
}

/** Cas divers sur des stockages par défaut. */
class EngineMiscTest : EngineTestBase() {
    @Test
    fun `sous-dossier illisible - son contenu n'est ni compare ni supprime`() {
        src.write("/Photos/a.txt", "A", T1)
        src.write("/Photos/prive/p.txt", "P", T1)
        val id = job(SyncMethod.SendMirror)
        sync(id)
        src.failNext["/Photos/prive"] = StorageError.AccessDenied("/Photos/prive")
        src.files.remove("/Photos/a.txt")
        src.write("/Photos/b.txt", "B", T2)
        val out = sync(id)
        assertEquals(RunState.Partial, out.state) // le dossier illisible est signalé dans le bilan
        assertEquals("P", dst.read("/Backup/prive/p.txt"))
        assertTrue(states(id).any { it.key == "prive/p.txt" })
        assertFalse(dst.files.containsKey("/Backup/a.txt"))
    }

    @Test
    fun `Miroir - un dossier avec un fichier filtre n'est pas supprime`() {
        src.write("/Photos/a.txt", "A", T1)
        val id = job(SyncMethod.SendMirror, exclude = "*.tmp")
        sync(id)
        dst.write("/Backup/extra/garde.tmp", "T", T1)
        dst.write("/Backup/extra/x.txt", "X", T1)
        assertEquals(RunState.Success, sync(id).state)
        assertEquals("T", dst.read("/Backup/extra/garde.tmp"))
        assertFalse(dst.files.containsKey("/Backup/extra/x.txt"))
        assertTrue("/Backup/extra" in dst.dirs)
    }

    @Test
    fun `l'analyse ne modifie aucun stockage`() {
        src.write("/Photos/a.txt", "A", T1)
        dst.write("/Backup/b.txt", "B", T1)
        dst.write("/Backup/.c.txt.allsync-part", "reste", T1)
        val id = job(SyncMethod.SendMirror)
        val before = dst.files.mapValues { it.value.bytes.decodeToString() }
        val plan = analyze(id)
        assertEquals(1, plan.toCopy)
        assertEquals(1, plan.toDelete)
        assertEquals(before, dst.files.mapValues { it.value.bytes.decodeToString() })
        assertTrue(runCatching { states(id) }.getOrThrow().isEmpty())
    }
}
