package com.allsync.data.model

import com.allsync.exec.toSyncRun
import com.allsync.notify.ProgressText
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncRunPercentTest {
    private val progress = SyncProgress(
        runId = 1, jobId = 1, startedAt = 0, phase = SyncPhase.Transferring,
        totalFiles = 10, doneFiles = 9, totalBytes = 400, doneBytes = 100,
    )

    private fun check(expected: Int, p: SyncProgress) {
        val run = p.toSyncRun(paused = false)
        assertEquals(expected, run.percent)
        assertEquals(expected, ProgressText.percent(p))
    }

    @Test
    fun `l app et la notification comptent en volume`() {
        check(25, progress)
        assertEquals(0.25f, progress.toSyncRun(paused = false).fraction, 0f)
    }

    @Test
    fun `sans rien a copier, en fichiers`() = check(90, progress.copy(totalBytes = 0, doneBytes = 0))

    @Test
    fun `arrondi vers le bas sans erreur de virgule`() =
        check(53, progress.copy(totalBytes = 100, doneBytes = 53))
}
