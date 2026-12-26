package com.allsync.data.model

import java.time.Duration
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Les suppressions que l'Analyse annonce, y compris celles d'un conflit tranché pour la version supprimée. */
class AnalysisDeletionsTest {
    private val v = FileVersion(LocalDateTime.of(2026, 12, 19, 9, 0), 10)
    private val goneRemote = Conflict(1, "a", ConflictReason.DeletedOnOneSide, local = v, remote = null)
    private val goneLocal = Conflict(2, "b", ConflictReason.DeletedOnOneSide, local = null, remote = v)
    private val modified = Conflict(3, "c", ConflictReason.ModifiedBothSides, local = v, remote = v)

    private fun analysis(vararg c: Conflict) = Analysis(
        1, 10, Duration.ZERO, toCopy = 2, conflicts = c.toList(), ignored = 0, identical = 0,
        deletedOnRemote = listOf("z", "B/2", "a/1", "é", "c").map { DeletedFile(it, 1) }, deletedOnLocal = listOf(DeletedFile("m", null)),
    )

    @Test
    fun `garder le cote supprime supprime en face`() {
        assertTrue(goneRemote.deletesWith(ConflictChoice.Remote))
        assertFalse(goneRemote.deletesWith(ConflictChoice.Local))
        assertFalse(goneRemote.deletesWith(ConflictChoice.Both))
        assertTrue(goneLocal.deletesWith(ConflictChoice.Local))
        assertFalse(modified.deletesWith(ConflictChoice.Local))
    }

    @Test
    fun `les conflits tranches s'ajoutent aux suppressions prevues, du bon cote`() {
        val a = analysis(
            goneRemote.copy(choice = ConflictChoice.Remote), goneLocal.copy(choice = ConflictChoice.Local), modified.copy(choice = ConflictChoice.Local),
        )
        assertEquals(6, a.allDeletionsOnRemote)
        assertEquals(2, a.allDeletionsOnLocal)
        assertEquals("autant de lignes que le compte, par chemin", listOf("a/1", "b", "B/2", "c", "z", "é"), a.allDeletedFiles(Side.Remote).map { it.path })
        assertEquals(listOf(DeletedFile("a", 10), DeletedFile("m", null)), a.allDeletedFiles(Side.Local))
        assertEquals(2 + 6 + 3, a.filesToSync) // chaque conflit une seule fois
    }

    @Test
    fun `la regle pour tous ne compte que les conflits a trancher`() {
        val a = analysis(goneRemote, goneRemote.copy(id = 4, choice = ConflictChoice.Local), goneLocal, modified)
        assertEquals(1, a.deletionsIfAll(ConflictChoice.Remote))
        assertEquals(1, a.deletionsIfAll(ConflictChoice.Local))
        assertEquals(0, a.deletionsIfAll(ConflictChoice.Both))
    }
}
