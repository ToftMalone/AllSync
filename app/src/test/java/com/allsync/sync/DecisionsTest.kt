package com.allsync.sync

import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncMethod.ReceiveMirror
import com.allsync.data.model.SyncMethod.ReceiveOnly
import com.allsync.data.model.SyncMethod.ReceiveThenDelete
import com.allsync.data.model.SyncMethod.SendMirror
import com.allsync.data.model.SyncMethod.SendOnly
import com.allsync.data.model.SyncMethod.SendThenDelete
import com.allsync.data.model.SyncMethod.TwoWay
import com.allsync.sync.ActionType.Conflict
import com.allsync.sync.ActionType.CopyToDestination
import com.allsync.sync.ActionType.CopyToSource
import com.allsync.sync.ActionType.DeleteOnDestination
import com.allsync.sync.ActionType.DeleteOnSource
import com.allsync.sync.ActionType.ForgetState
import com.allsync.sync.ActionType.KeepBoth
import com.allsync.sync.ActionType.MkdirOnDestination
import com.allsync.sync.ActionType.MkdirOnSource
import com.allsync.sync.ActionType.MoveToDestination
import com.allsync.sync.ActionType.MoveToSource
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chaque case de la table de décision (docs/spec/etape2.md §5.3 et §5.5), pour les 7 méthodes.
 * Rappel : le moteur range toujours le téléphone (dossier local) en « source » et le distant en « destination ».
 */
class DecisionsTest {
    private fun d(
        s: Situation,
        method: SyncMethod,
        policy: ConflictPolicy = ConflictPolicy.Ask,
        choice: ConflictChoice? = null,
        newer: Newer = Newer.Unknown,
        dir: Boolean = false,
    ) = Decisions.decide(s, method, dir, policy, choice, newer)

    private fun check(method: SyncMethod, table: Map<Situation, ActionType?>) {
        assertEquals("$method : toutes les situations", Situation.entries.toSet(), table.keys)
        for ((s, expected) in table) assertEquals("$method $s", expected, d(s, method))
    }

    private val all = SyncMethod.entries
    private val anyChoice = listOf(null) + ConflictChoice.entries

    private fun everyDecision(method: SyncMethod, body: (Situation, ActionType?) -> Unit) {
        for (s in Situation.entries) for (p in ConflictPolicy.entries) for (c in anyChoice) for (n in Newer.entries) {
            for (dir in listOf(false, true)) body(s, Decisions.decide(s, method, dir, p, c, n))
        }
    }

    // ---- Tables des fichiers (politique « Me demander ») ----

    @Test
    fun `A double sens`() = check(
        TwoWay,
        mapOf(
            NewSource to CopyToDestination, ModifiedSource to CopyToDestination,
            NewDestination to CopyToSource, ModifiedDestination to CopyToSource,
            DeletedSource to DeleteOnDestination, DeletedDestination to DeleteOnSource,
            ModifiedBoth to Conflict, DeletedSourceModifiedDestination to Conflict, DeletedDestinationModifiedSource to Conflict,
            Identical to RecordState, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Envoyer uniquement`() = check(
        SendOnly,
        mapOf(
            NewSource to CopyToDestination, ModifiedSource to CopyToDestination,
            NewDestination to null, ModifiedDestination to null,
            DeletedSource to ForgetState, DeletedDestination to CopyToDestination,
            ModifiedBoth to Conflict, DeletedSourceModifiedDestination to ForgetState,
            DeletedDestinationModifiedSource to CopyToDestination,
            Identical to RecordState, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Envoyer puis supprimer`() = check(
        SendThenDelete,
        mapOf(
            NewSource to MoveToDestination, ModifiedSource to MoveToDestination,
            NewDestination to null,
            // Le distant a une autre version que celle envoyée : conflit, rien n'est supprimé.
            ModifiedDestination to Conflict,
            DeletedSource to ForgetState, DeletedDestination to MoveToDestination,
            ModifiedBoth to Conflict, DeletedSourceModifiedDestination to ForgetState,
            DeletedDestinationModifiedSource to MoveToDestination,
            // Déjà copié (reprise après coupure) : vérifier puis supprimer seulement.
            Identical to MoveToDestination,
            Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Envoi miroir`() = check(
        SendMirror,
        mapOf(
            NewSource to CopyToDestination, ModifiedSource to CopyToDestination,
            NewDestination to DeleteOnDestination, ModifiedDestination to CopyToDestination,
            DeletedSource to DeleteOnDestination, DeletedDestination to CopyToDestination,
            ModifiedBoth to CopyToDestination, DeletedSourceModifiedDestination to DeleteOnDestination,
            DeletedDestinationModifiedSource to CopyToDestination,
            Identical to RecordState, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Reception uniquement`() = check(
        ReceiveOnly,
        mapOf(
            NewDestination to CopyToSource, ModifiedDestination to CopyToSource,
            NewSource to null, ModifiedSource to null,
            DeletedDestination to ForgetState, DeletedSource to CopyToSource,
            ModifiedBoth to Conflict, DeletedDestinationModifiedSource to ForgetState,
            DeletedSourceModifiedDestination to CopyToSource,
            Identical to RecordState, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Reception puis suppression`() = check(
        ReceiveThenDelete,
        mapOf(
            NewDestination to MoveToSource, ModifiedDestination to MoveToSource,
            NewSource to null, ModifiedSource to Conflict,
            DeletedDestination to ForgetState, DeletedSource to MoveToSource,
            ModifiedBoth to Conflict, DeletedDestinationModifiedSource to ForgetState,
            DeletedSourceModifiedDestination to MoveToSource,
            Identical to MoveToSource, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    @Test
    fun `Reception miroir`() = check(
        ReceiveMirror,
        mapOf(
            NewDestination to CopyToSource, ModifiedDestination to CopyToSource,
            NewSource to DeleteOnSource, ModifiedSource to CopyToSource,
            DeletedDestination to DeleteOnSource, DeletedSource to CopyToSource,
            ModifiedBoth to CopyToSource, DeletedDestinationModifiedSource to DeleteOnSource,
            DeletedSourceModifiedDestination to CopyToSource,
            Identical to RecordState, Gone to ForgetState, TypeMismatch to Conflict,
        ),
    )

    // ---- Dossiers ----

    @Test
    fun `dossiers par methode`() {
        assertEquals(MkdirOnDestination, d(NewSource, SendMirror, dir = true))
        assertEquals(MkdirOnDestination, d(NewSource, TwoWay, dir = true))
        assertEquals(MkdirOnDestination, d(NewSource, SendOnly, dir = true))
        assertEquals(MkdirOnDestination, d(NewSource, SendThenDelete, dir = true))
        assertEquals(DeleteOnDestination, d(NewDestination, SendMirror, dir = true))
        assertEquals(MkdirOnSource, d(NewDestination, TwoWay, dir = true))
        assertEquals(null, d(NewDestination, SendOnly, dir = true))
        assertEquals(null, d(NewDestination, SendThenDelete, dir = true))
        assertEquals(MkdirOnDestination, d(DeletedDestination, SendMirror, dir = true))
        assertEquals(DeleteOnSource, d(DeletedDestination, TwoWay, dir = true))
        assertEquals(MkdirOnDestination, d(DeletedDestination, SendOnly, dir = true))
        assertEquals(DeleteOnDestination, d(DeletedSource, TwoWay, dir = true))
        // Un dossier n'est jamais « déplacé » : il est créé, et vidé fichier par fichier.
        assertEquals(null, d(Identical, SendThenDelete, dir = true))
        assertEquals(null, d(Identical, ReceiveThenDelete, dir = true))
        assertEquals(MkdirOnSource, d(NewDestination, ReceiveThenDelete, dir = true))
        assertEquals(MkdirOnSource, d(NewDestination, ReceiveOnly, dir = true))
        assertEquals(MkdirOnSource, d(NewDestination, ReceiveMirror, dir = true))
        assertEquals(DeleteOnSource, d(NewSource, ReceiveMirror, dir = true))
        assertEquals(null, d(NewSource, ReceiveOnly, dir = true))
    }

    // ---- Politiques ----

    @Test
    fun `politiques a double sens, modifie des deux cotes`() {
        val m = TwoWay
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.Ask))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Unknown))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.LocalWins))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.RemoteWins))
        assertEquals(KeepBoth, d(ModifiedBoth, m, ConflictPolicy.KeepBoth))
    }

    @Test
    fun `politiques a double sens, supprime d'un cote`() {
        val m = TwoWay
        val sDel = DeletedSourceModifiedDestination
        val dDel = DeletedDestinationModifiedSource
        assertEquals(Conflict, d(sDel, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(Conflict, d(dDel, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(DeleteOnDestination, d(sDel, m, ConflictPolicy.LocalWins))
        assertEquals(CopyToDestination, d(dDel, m, ConflictPolicy.LocalWins))
        assertEquals(CopyToSource, d(sDel, m, ConflictPolicy.RemoteWins))
        assertEquals(DeleteOnSource, d(dDel, m, ConflictPolicy.RemoteWins))
        assertEquals(CopyToSource, d(sDel, m, ConflictPolicy.KeepBoth))
        assertEquals(CopyToDestination, d(dDel, m, ConflictPolicy.KeepBoth))
    }

    @Test
    fun `politiques en Envoyer uniquement, Stockage gagne = rien sauf choix explicite`() {
        val m = SendOnly
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.Ask))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.LocalWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.RemoteWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(KeepBoth, d(ModifiedBoth, m, ConflictPolicy.KeepBoth))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.Ask, choice = ConflictChoice.Remote))
    }

    @Test
    fun `politiques en Reception uniquement, Telephone gagne = rien sauf choix explicite`() {
        val m = ReceiveOnly
        assertEquals(Conflict, d(ModifiedBoth, m, ConflictPolicy.Ask))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.RemoteWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.LocalWins))
        assertEquals(null, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Source))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
        assertEquals(KeepBoth, d(ModifiedBoth, m, ConflictPolicy.KeepBoth))
        assertEquals(CopyToDestination, d(ModifiedBoth, m, ConflictPolicy.Ask, choice = ConflictChoice.Local))
        assertEquals(CopyToSource, d(ModifiedBoth, m, ConflictPolicy.Ask, choice = ConflictChoice.Remote))
    }

    @Test
    fun `politiques en Envoyer puis supprimer`() {
        val m = SendThenDelete
        for (s in listOf(ModifiedBoth, ModifiedDestination)) {
            assertEquals("$s", Conflict, d(s, m, ConflictPolicy.Ask))
            assertEquals("$s", MoveToDestination, d(s, m, ConflictPolicy.LocalWins))
            assertEquals("$s", null, d(s, m, ConflictPolicy.RemoteWins))
            assertEquals("$s", MoveToDestination, d(s, m, ConflictPolicy.NewestWins, newer = Newer.Source))
            assertEquals("$s", null, d(s, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
            assertEquals("$s", Conflict, d(s, m, ConflictPolicy.NewestWins, newer = Newer.Unknown))
            assertEquals("$s", KeepBoth, d(s, m, ConflictPolicy.KeepBoth))
            assertEquals("$s", MoveToDestination, d(s, m, choice = ConflictChoice.Local))
            assertEquals("$s", CopyToSource, d(s, m, choice = ConflictChoice.Remote))
            assertEquals("$s", KeepBoth, d(s, m, choice = ConflictChoice.Both))
        }
    }

    @Test
    fun `politiques en Reception puis suppression`() {
        val m = ReceiveThenDelete
        for (s in listOf(ModifiedBoth, ModifiedSource)) {
            assertEquals("$s", Conflict, d(s, m, ConflictPolicy.Ask))
            assertEquals("$s", MoveToSource, d(s, m, ConflictPolicy.RemoteWins))
            assertEquals("$s", null, d(s, m, ConflictPolicy.LocalWins))
            assertEquals("$s", MoveToSource, d(s, m, ConflictPolicy.NewestWins, newer = Newer.Destination))
            assertEquals("$s", null, d(s, m, ConflictPolicy.NewestWins, newer = Newer.Source))
            assertEquals("$s", KeepBoth, d(s, m, ConflictPolicy.KeepBoth))
            assertEquals("$s", MoveToSource, d(s, m, choice = ConflictChoice.Remote))
            assertEquals("$s", CopyToDestination, d(s, m, choice = ConflictChoice.Local))
        }
    }

    @Test
    fun `le choix de l'utilisateur passe avant la politique`() {
        assertEquals(CopyToDestination, d(ModifiedBoth, TwoWay, ConflictPolicy.RemoteWins, ConflictChoice.Local))
        assertEquals(CopyToSource, d(ModifiedBoth, TwoWay, ConflictPolicy.LocalWins, ConflictChoice.Remote))
        assertEquals(KeepBoth, d(ModifiedBoth, TwoWay, ConflictPolicy.Ask, ConflictChoice.Both))
        // Fichier contre dossier : jamais résolu automatiquement, même avec un choix.
        for (m in all) assertEquals("$m", Conflict, d(TypeMismatch, m, ConflictPolicy.LocalWins, ConflictChoice.Local))
    }

    // ---- Invariants ----

    @Test
    fun `les methodes sans suppression ne suppriment ni ne deplacent jamais`() {
        for (m in listOf(SendOnly, ReceiveOnly)) everyDecision(m) { s, a ->
            assertFalse("$m $s $a", a in setOf(DeleteOnDestination, DeleteOnSource, MoveToDestination, MoveToSource))
        }
    }

    @Test
    fun `les methodes puis supprimer ne suppriment qu'apres transfert, et seulement du cote qui envoie`() {
        everyDecision(SendThenDelete) { s, a ->
            assertFalse("$s $a", a in setOf(DeleteOnDestination, DeleteOnSource, MoveToSource))
        }
        everyDecision(ReceiveThenDelete) { s, a ->
            assertFalse("$s $a", a in setOf(DeleteOnDestination, DeleteOnSource, MoveToDestination))
        }
    }

    @Test
    fun `les miroirs ne creent pas de conflit sauf fichier contre dossier et n'ecrivent jamais du cote qui envoie`() {
        for (s in Situation.entries) for (p in ConflictPolicy.entries) for (dir in listOf(false, true)) {
            val send = d(s, SendMirror, p, dir = dir)
            val receive = d(s, ReceiveMirror, p, dir = dir)
            if (s == TypeMismatch) {
                assertEquals(Conflict, send)
                assertEquals(Conflict, receive)
                continue
            }
            assertFalse("SendMirror $s $p", send in setOf(Conflict, CopyToSource, MkdirOnSource, DeleteOnSource, KeepBoth))
            assertFalse("ReceiveMirror $s $p", receive in setOf(Conflict, CopyToDestination, MkdirOnDestination, DeleteOnDestination, KeepBoth))
        }
    }

    @Test
    fun `une methode de reception est exactement sa methode d'envoi retournee`() {
        val pairs = mapOf(ReceiveOnly to SendOnly, ReceiveThenDelete to SendThenDelete, ReceiveMirror to SendMirror)
        val mirrorPolicy = mapOf(ConflictPolicy.LocalWins to ConflictPolicy.RemoteWins, ConflictPolicy.RemoteWins to ConflictPolicy.LocalWins)
        val mirrorChoice = mapOf(ConflictChoice.Local to ConflictChoice.Remote, ConflictChoice.Remote to ConflictChoice.Local)
        val mirrorNewer = mapOf(Newer.Source to Newer.Destination, Newer.Destination to Newer.Source)
        for ((receive, send) in pairs) {
            assertEquals(SyncDirection.Receive, receive.direction)
            for (s in Situation.entries) for (p in ConflictPolicy.entries) for (c in anyChoice) for (n in Newer.entries) {
                for (dir in listOf(false, true)) {
                    val expected = Decisions.decide(
                        Decisions.mirror(s), send, dir, mirrorPolicy[p] ?: p, c?.let { mirrorChoice[it] ?: it }, mirrorNewer[n] ?: n,
                    )?.let(Decisions::mirror)
                    assertEquals("$receive $s $p $c $n $dir", expected, Decisions.decide(s, receive, dir, p, c, n))
                }
            }
        }
    }

    @Test
    fun `tout conflit a trancher passe par la politique (sinon il ne serait pas enregistre)`() {
        for (m in all) for (s in Situation.entries) for (dir in listOf(false, true)) {
            if (d(s, m, dir = dir) == Conflict) assertTrue("$m $s", Decisions.usesPolicy(s, m))
        }
    }
}
