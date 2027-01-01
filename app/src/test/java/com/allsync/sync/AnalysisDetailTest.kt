package com.allsync.sync

import com.allsync.data.model.Analysis
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.DeletionCause
import com.allsync.data.model.RenamedFile
import com.allsync.data.model.Side
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.TransferKind
import com.allsync.data.toAnalysis
import com.allsync.testing.MemoryStorage
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** L'Analyse annonce, fichier par fichier et de chaque côté, exactement ce que la synchro lancée ensuite fait. */
class AnalysisDetailTest : EngineTestBase() {
    private val t1 get() = now - 3_600_000
    private val t2 get() = now - 1_800_000
    private val t3 get() = now - 600_000

    private fun root(side: Side, n: Int) = if (side == Side.Local) "/Photos$n" else "/Backup$n"
    private fun storage(side: Side): MemoryStorage = if (side == Side.Local) src else dst

    /** Toutes les situations à la fois : nouveau, modifié, supprimé, renommé, en conflit… de chaque côté. */
    private fun prepare(n: Int, method: SyncMethod, policy: ConflictPolicy): Long {
        val phone = root(Side.Local, n)
        val nas = root(Side.Remote, n)
        mkdir(src, phone)
        mkdir(dst, nas)
        val id = job(method, policy, exclude = "*.tmp", sourcePath = phone, destinationPath = nas)
        val known = listOf("same", "modPhone", "modNas", "delPhone", "delNas", "both", "delPhoneModNas", "delNasModPhone", "renPhone", "renNas")
        known.forEachIndexed { i, name ->
            // Une taille par fichier : un renommage ne se reconnaît que sans ambiguïté.
            val text = "base $name".padEnd(40 + i, '.')
            src.write("$phone/d/$name.txt", text, t1)
            dst.write("$nas/d/$name.txt", text, t1)
        }
        // « … puis supprimer » ne garde pas d'état : sa première synchro viderait le côté qui envoie.
        if (!method.deletesAfterTransfer) assertEquals(RunState.Success, sync(id).state)
        fun edit(s: MemoryStorage, path: String, t: Long) = s.write(path, "nouveau contenu $path", t)
        edit(src, "$phone/d/modPhone.txt", t2)
        edit(dst, "$nas/d/modNas.txt", t2)
        edit(src, "$phone/d/both.txt", t2)
        edit(dst, "$nas/d/both.txt", t3)
        edit(dst, "$nas/d/delPhoneModNas.txt", t2)
        edit(src, "$phone/d/delNasModPhone.txt", t2)
        runBlocking {
            listOf("delPhone", "delPhoneModNas").forEach { src.client().delete("$phone/d/$it.txt") }
            listOf("delNas", "delNasModPhone").forEach { dst.client().delete("$nas/d/$it.txt") }
            src.client().rename("$phone/d/renPhone.txt", "$phone/d/renPhone2.txt")
            dst.client().rename("$nas/d/renNas.txt", "$nas/renNas.txt")
        }
        edit(src, "$phone/newPhone.txt", t2)
        edit(dst, "$nas/newNas.txt", t2)
        edit(src, "$phone/newBoth.txt", t3)
        edit(dst, "$nas/newBoth.txt", t2)
        edit(src, "$phone/brouillon.tmp", t2)
        return id
    }

    private fun check(n: Int, method: SyncMethod, policy: ConflictPolicy, choice: ConflictChoice?) {
        val what = "$method, $policy, $choice"
        val id = prepare(n, method, policy)
        val before = Side.entries.associateWith { tree(storage(it), root(it, n)) }
        val plan = analyze(id)
        // Comme l'écran : les conflits sont tranchés après l'analyse, sur ce qu'elle montre.
        val shown = plan.toAnalysis(method, root(Side.Local, n), root(Side.Remote, n)).let { a ->
            if (choice == null) a else a.copy(conflicts = a.conflicts.map { it.copy(choice = choice) })
        }
        if (choice != null) runBlocking { db.conflicts().setChoiceForPending(id, choice.name) }
        val out = sync(id, plan = plan.copy(deletionsConfirmed = true))
        assertTrue("$what : ${out.state} ${out.failure}", out.state == RunState.Success || out.state == RunState.Conflicts)

        for (side in Side.entries) {
            val was = before.getValue(side)
            val after = tree(storage(side), root(side, n))
            val renamed = shown.renamed(side)
            renamed.forEach { assertEquals("$what, $side", was.getValue(it.oldPath), after.getValue(it.newPath)) }
            val conflictCopy = Regex(" \\(conflit [^)]*\\)")
            val written = after.filter { (path, text) -> was[path] != text && renamed.none { it.newPath == path } }.keys
            val copied = written.filterNot { conflictCopy.containsMatchIn(it) } +
                // À double sens, la version du NAS gardée à côté arrive aussi sur le téléphone.
                if (method == SyncMethod.TwoWay && side == Side.Local) {
                    written.filter { conflictCopy.containsMatchIn(it) }.map { it.replace(conflictCopy, "") }
                } else emptyList()
            val transfers = shown.transfers(side)
            assertEquals("$what : copiés vers $side", copied.sorted(), transfers.map { it.path }.sorted())
            assertEquals(
                "$what : gone $side", (was.keys - after.keys - renamed.map { it.oldPath }.toSet()).sorted(), shown.deletions(side).map { it.path }.sorted(),
            )
            transfers.forEach {
                val from = before.getValue(side.other).getValue(it.path)
                assertEquals("$what : taille de ${it.path}", from.length.toLong(), it.sizeBytes)
                if (it.kind != TransferKind.KeepsBoth) {
                    assertEquals("$what : ${it.path} en remplace un", it.path in was, it.kind == TransferKind.Replaces)
                }
            }
            shown.deletions(side).forEach { assertEquals("$what : taille de ${it.path}", was.getValue(it.path).length.toLong(), it.sizeBytes) }
            assertEquals(transfers.size, shown.transferCount(side))
            assertEquals(shown.deletions(side).size, shown.deletionCount(side))
        }
        assertEquals("$what : chaque fichier une seule fois", touched(shown).size, shown.filesToSync)
        assertEquals(listOf("brouillon.tmp"), shown.ignored.map { it.path })
    }

    /** Les fichiers de toutes les listes, sans doublon. */
    private fun touched(a: Analysis) =
        Side.entries.flatMap { s -> a.transfers(s).map { it.path } + a.deletions(s).map { it.path } + a.renamed(s).map { it.newPath } }.toSet()

    @Test
    fun `chaque methode et chaque choix`() {
        var n = 0
        for (method in SyncMethod.entries) for (choice in ConflictChoice.entries + null) check(n++, method, ConflictPolicy.Ask, choice)
    }

    @Test
    fun `chaque methode et chaque regle du job`() {
        var n = 0
        for (method in SyncMethod.entries) for (policy in ConflictPolicy.entries) check(n++, method, policy, choice = null)
    }

    @Test
    fun `a double sens, chaque fichier est du bon cote avec sa raison`() {
        val id = prepare(0, SyncMethod.TwoWay, ConflictPolicy.Ask)
        val a = analyze(id).toAnalysis(SyncMethod.TwoWay, root(Side.Local, 0), root(Side.Remote, 0))
        assertEquals(
            listOf("d/modPhone.txt" to TransferKind.Replaces, "newPhone.txt" to TransferKind.New), a.transfers(Side.Remote).map { it.path to it.kind },
        )
        assertEquals(
            listOf("d/modNas.txt" to TransferKind.Replaces, "newNas.txt" to TransferKind.New), a.transfers(Side.Local).map { it.path to it.kind },
        )
        assertEquals(listOf("d/delPhone.txt"), a.deletions(Side.Remote).map { it.path })
        assertEquals(listOf("d/delNas.txt"), a.deletions(Side.Local).map { it.path })
        assertEquals(listOf(RenamedFile("d/renPhone.txt", "d/renPhone2.txt")), a.renamed(Side.Remote))
        assertEquals(listOf(RenamedFile("d/renNas.txt", "renNas.txt")), a.renamed(Side.Local))
        assertEquals(4, a.pendingConflicts)
    }

    @Test
    fun `envoyer puis supprimer - une copie deja faite n'est pas annoncee comme un envoi`() {
        src.write("/Photos/deja.txt", "A", t1)
        dst.write("/Backup/deja.txt", "A", t1)
        src.write("/Photos/neuf.txt", "B", t1)
        val a = analyze(job(SyncMethod.SendThenDelete)).toAnalysis(SyncMethod.SendThenDelete, "/Photos", "/Backup")
        assertEquals(listOf("neuf.txt"), a.transfers(Side.Remote).map { it.path })
        assertEquals(
            listOf("deja.txt" to DeletionCause.AlreadyCopied, "neuf.txt" to DeletionCause.AfterCopy), a.deletions(Side.Local).map { it.path to it.cause },
        )
        assertEquals(2, a.filesToSync)
    }

    /** Un fichier en face d'un dossier : aucun choix ne s'applique, rien n'est annoncé et le conflit reste à trancher. */
    @Test
    fun `un fichier contre un dossier n'est jamais annonce`() {
        src.write("/Photos/x", "fichier", t1)
        dst.write("/Backup/x/y.txt", "dans un dossier", t1)
        val a = analyze(job(SyncMethod.TwoWay)).toAnalysis(SyncMethod.TwoWay, "/Photos", "/Backup")
        val chosen = a.copy(conflicts = a.conflicts.map { it.copy(choice = ConflictChoice.Local) })
        assertEquals(1, chosen.conflicts.size)
        assertEquals(1, chosen.pendingConflicts)
        assertEquals(0, chosen.filesToSync)
        assertEquals(emptyList<String>(), touched(chosen).toList())
    }
}
