package com.allsync.sync

import org.junit.Assert.assertEquals
import org.junit.Test

class TransferGroupsTest {
    private fun a(path: String, type: ActionType = ActionType.CopyToDestination, dir: Boolean = false) =
        PlannedAction(path, path, type, dir, null, null)

    private fun groups(vararg actions: PlannedAction) = TransferGroups.of(actions.toList()) { it }.map { g -> g.map { it.path } }

    @Test
    fun `seules les copies et les deplacements vont ensemble, le reste est une barriere`() {
        assertEquals(
            listOf(listOf("d"), listOf("e"), listOf("r"), listOf("k"), listOf("a", "b", "c"), listOf("x"), listOf("y")),
            groups(
                a("d", ActionType.MkdirOnDestination, true), a("e", ActionType.MkdirOnSource, true),
                a("r", ActionType.RenameOnDestination), a("k", ActionType.KeepBoth),
                a("a"), a("b", ActionType.CopyToSource), a("c", ActionType.MoveToDestination),
                a("x", ActionType.DeleteOnDestination), a("y", ActionType.DeleteOnSource),
            ),
        )
    }

    @Test
    fun `deux ecritures du meme chemin ne vont jamais ensemble`() {
        assertEquals(listOf(listOf("a.jpg"), listOf("A.jpg", "b.jpg")), groups(a("a.jpg"), a("A.jpg"), a("b.jpg")))
        assertEquals(listOf(listOf("\u00E9t\u00E9"), listOf("e\u0301t\u00E9")), groups(a("\u00E9t\u00E9"), a("e\u0301t\u00E9")))
        assertEquals(listOf(listOf("a"), listOf("a/b")), groups(a("a"), a("a/b")))
        assertEquals(listOf(listOf("a/b"), listOf("a")), groups(a("a/b"), a("a")))
        // Le même dossier écrit de deux façons serait créé deux fois.
        assertEquals(listOf(listOf("Photos/1", "Photos/2"), listOf("photos/3")), groups(a("Photos/1"), a("Photos/2"), a("photos/3")))
    }
}
