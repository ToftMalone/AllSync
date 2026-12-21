package com.allsync.data

import com.allsync.data.model.RunFailure
import com.allsync.data.model.needsDeletionReview
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Les messages écrits par le moteur (et déjà dans l'historique) sont reconnus comme des garde-fous. */
class RunFailureGuardTest {
    @Test
    fun `suppression massive`() {
        val remote = RunFailure.Unexpected("garde-fou : suppression massive (1234 fichiers sur le stockage distant)")
        assertEquals(RunFailure.Guard.MassDeletion(1234, onPhone = false), remote.guard)
        assertTrue(remote.needsDeletionReview)
        val phone = RunFailure.Unexpected("garde-fou : suppression massive (12 fichiers sur le téléphone)")
        assertEquals(RunFailure.Guard.MassDeletion(12, onPhone = true), phone.guard)
    }

    @Test
    fun `autres causes`() {
        val nested = RunFailure.Unexpected("garde-fou : dossiers imbriqués")
        assertEquals(RunFailure.Guard.NestedFolders, nested.guard)
        assertFalse(nested.needsDeletionReview)
        assertNull(RunFailure.Unexpected("NullPointerException").guard)
        assertFalse((null as RunFailure?).needsDeletionReview)
    }
}
