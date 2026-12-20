package com.allsync.data.db

import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.SyncMethod
import org.junit.Assert.assertEquals
import org.junit.Test

/** La conversion des jobs de la v0.1, commune à la migration Room et à l'import JSON version 1. */
class LegacyJobsTest {
    @Test
    fun `chaque ligne de la table de conversion`() {
        val c = LegacyJobs::convert
        assertEquals(LegacyJobs.Converted(SyncMethod.TwoWay, false, null), c("Bidirectionnel", true, false))
        assertEquals(LegacyJobs.Converted(SyncMethod.TwoWay, true, null), c("Bidirectionnel", false, true))
        assertEquals(LegacyJobs.Converted(SyncMethod.SendOnly, false, null), c("Sauvegarde", true, false))
        assertEquals(LegacyJobs.Converted(SyncMethod.ReceiveOnly, true, null), c("Sauvegarde", false, true))
        assertEquals(LegacyJobs.Converted(SyncMethod.SendMirror, false, null), c("Miroir", true, false))
        assertEquals(LegacyJobs.Converted(SyncMethod.ReceiveMirror, true, null), c("Miroir", false, true))
        assertEquals(JobInvalidReason.BothOnPhone, c("Miroir", true, true).invalid)
        assertEquals(JobInvalidReason.BothRemote, c("Bidirectionnel", false, false).invalid)
        assertEquals(false, c("Sauvegarde", false, false).swapped)
        // Valeur inconnue : relue en Sauvegarde, comme le faisait la v0.1.
        assertEquals(SyncMethod.SendOnly, c("???", true, false).method)
    }

    @Test
    fun `la politique suit le cote qui gagnait`() {
        assertEquals("LocalWins", LegacyJobs.policy("SourceWins", swapped = false))
        assertEquals("RemoteWins", LegacyJobs.policy("SourceWins", swapped = true))
        assertEquals("RemoteWins", LegacyJobs.policy("DestinationWins", swapped = false))
        assertEquals("LocalWins", LegacyJobs.policy("DestinationWins", swapped = true))
        for (p in listOf("Ask", "NewestWins", "KeepBoth")) {
            assertEquals(p, LegacyJobs.policy(p, swapped = true))
            assertEquals(p, LegacyJobs.policy(p, swapped = false))
        }
    }
}
