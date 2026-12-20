package com.allsync.sync

import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.SyncMode
import com.allsync.data.model.SyncMode.Bidirectionnel
import com.allsync.data.model.SyncMode.Miroir
import com.allsync.data.model.SyncMode.Sauvegarde
import com.allsync.sync.ActionType.Conflict
import com.allsync.sync.ActionType.CopyToDestination
import com.allsync.sync.ActionType.CopyToSource
import com.allsync.sync.ActionType.DeleteOnDestination
import com.allsync.sync.ActionType.DeleteOnSource
import com.allsync.sync.ActionType.ForgetState
import com.allsync.sync.ActionType.KeepBoth
import com.allsync.sync.ActionType.MkdirOnDestination
import com.allsync.sync.ActionType.MkdirOnSource
import com.allsync.sync.ActionType.RecordState
import com.allsync.sync.Situation.DeletedDestination
import com.allsync.sync.Situation.DeletedDestinationModifiedSource
import com.allsync.sync.Situation.DeletedSource
import com.allsync.sync.Situation.DeletedSourceModifiedDestination
import com.allsync.sync.Situation.Gone
import com.allsync.sync.Situation.Identical
import com.allsync.sync.Situation.ModifiedBoth
import com.allsync.sync.Situation.ModifiedDestination
import com.allsync.sync.Situation.ModifiedSource
import com.allsync.sync.Situation.NewDestination
import com.allsync.sync.Situation.NewSource
import com.allsync.sync.Situation.TypeMismatch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** Chaque case de la table de décision (docs/spec/etape2.md §5.3 et §5.5). */
class DecisionsTest {
    private fun d(
        s: Situation,
        mode: SyncMode,
        policy: ConflictPolicy = ConflictPolicy.Ask,
        choice: ConflictChoice? = null,
        newer: Newer = Newer.Unknown,
        dir: Boolean = false,
    ) = Decisions.decide(s, mode, dir, policy, choice, newer)

    @Test
    fun `table des fichiers par mode (politique Me demander)`() {
        // situation → (Miroir, Bidirectionnel, Sauvegarde)
        val table = mapOf(
            NewSource to Triple(CopyToDestination, CopyToDestination, CopyToDestination),
            ModifiedSource to Triple(CopyToDestination, CopyToDestination, CopyToDestination),
            NewDestination to Triple(DeleteOnDestination, CopyToSource, null),
            ModifiedDestination to Triple(CopyToDestination, CopyToSource, null),
            DeletedSource to Triple(DeleteOnDestination, DeleteOnDestination, ForgetState),
            DeletedDestination to Triple(CopyToDestination, DeleteOnSource, CopyToDestination),
            ModifiedBoth to Triple(CopyToDestination, Conflict, Conflict),
            DeletedSourceModifiedDestination to Triple(DeleteOnDestination, Conflict, ForgetState),
            DeletedDestinationModifiedSource to Triple(CopyToDestination, Conflict, CopyToDestination),
            Identical to Triple(RecordState, RecordState, RecordState),
            Gone to Triple(ForgetState, ForgetState, ForgetState),
            TypeMismatch to Triple(Conflict, Conflict, Conflict),
        )
        assertEquals(Situation.entries.toSet(), table.keys)
        for ((s, expected) in table) {
            assertEquals("Miroir $s", expected.first, d(s, Miroir))
            assertEquals("Bidirectionnel $s", expected.second, d(s, Bidirectionnel))
            assertEquals("Sauvegarde $s", expected.third, d(s, Sauvegarde))
        }
    }

    @Test
    fun `table des dossiers par mode`() {
        assertEquals(MkdirOnDestination, d(NewSource, Miroir, dir = true))
        assertEquals(MkdirOnDestination, d(NewSource, Bidirectionnel, dir = true))
        assertEquals(MkdirOnDestination, d(NewSource, Sauvegarde, dir = true))
        assertEquals(DeleteOnDestination, d(NewDestination, Miroir, dir = true))
        assertEquals(MkdirOnSource, d(NewDestination, Bidirectionnel, dir = true))
        assertEquals(null, d(NewDestination, Sauvegarde, dir = true))
        assertEquals(MkdirOnDestination, d(DeletedDestination, Miroir, dir = true))
        assertEquals(DeleteOnSource, d(DeletedDestination, Bidirectionnel, dir = true))
        assertEquals(MkdirOnDestination, d(DeletedDestination, Sauvegarde, dir = true))
        assertEquals(DeleteOnDestination, d(DeletedSource, Bidirectionnel, dir = true))
    }

    @Test
    fun `politiques en Bidirectionnel, modifie des deux cotes`() {
        val m = Bidirectionnel
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.Ask))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Unknown))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.SourceWins))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.DestinationWins))
        assertEquals(KeepBoth, d(ModifiedBoth, m, ConflictPolicy.KeepBoth))
    }

    @Test
    fun `politiques en Bidirectionnel, supprime d'un cote`() {
        val m = Bidirectionnel
        val sDel = DeletedSourceModifiedDestination
        val dDel = DeletedDestinationModifiedSource
        assertEquals(Conflict, d(sDel, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(Conflict, d(dDel, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(DeleteOnDestination, d(sDel, m, ConflictPolicy.SourceWins))
        assertEquals(CopyToDestination, d(dDel, m, ConflictPolicy.SourceWins))
        assertEquals(CopyToSource, d(sDel, m, ConflictPolicy.DestinationWins))
        assertEquals(DeleteOnSource, d(dDel, m, ConflictPolicy.DestinationWins))
        assertEquals(CopyToSource, d(sDel, m, ConflictPolicy.KeepBoth))
        assertEquals(CopyToDestination, d(dDel, m, ConflictPolicy.KeepBoth))
    }

    @Test
    fun `politiques en Sauvegarde, Stockage gagne = rien sauf choix explicite`() {
        val m = Sauvegarde
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.Ask))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.SourceWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.DestinationWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(KeepBoth, d(ModifiedBoth, m, ConflictPolicy.KeepBoth))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.Ask, choice = ConflictChoice.Destination))
    }

    @Test
    fun `le choix de l'utilisateur passe avant la politique`() {
        assertEquals(CopyToDestination, d(ModifiedBoth, Bidirectionnel, ConflictPolicy.DestinationWins, ConflictChoice.Source))
        assertEquals(CopyToSource, d(ModifiedBoth, Bidirectionnel, ConflictPolicy.SourceWins, ConflictChoice.Destination))
        assertEquals(KeepBoth, d(ModifiedBoth, Bidirectionnel, ConflictPolicy.Ask, ConflictChoice.Both))
        // Fichier contre dossier : jamais résolu automatiquement, même avec un choix.
        assertEquals(Conflict, d(TypeMismatch, Bidirectionnel, ConflictPolicy.SourceWins, ConflictChoice.Source))
    }

    @Test
    fun `Sauvegarde ne produit jamais de suppression`() {
        for (s in Situation.entries) for (p in ConflictPolicy.entries) for (c in listOf(null) + ConflictChoice.entries) {
            for (n in Newer.entries) for (dir in listOf(false, true)) {
                val a = Decisions.decide(s, Sauvegarde, dir, p, c, n)
                assertFalse("$s $p $c", a == DeleteOnDestination || a == DeleteOnSource)
            }
        }
    }

    @Test
    fun `Miroir ne cree pas de conflit sauf fichier contre dossier`() {
        for (s in Situation.entries) for (p in ConflictPolicy.entries) {
            val a = d(s, Miroir, p)
            if (s == TypeMismatch) assertEquals(Conflict, a) else assertFalse("$s $p", a == Conflict || a == CopyToSource)
        }
    }
}
