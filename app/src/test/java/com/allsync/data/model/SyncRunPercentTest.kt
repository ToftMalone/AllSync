package com.allsync.data.model

import com.allsync.exec.toSyncRun
import com.allsync.notify.ProgressText
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncProgress
import org.junit.Assert.assertEquals
import org.junit.Test

class SyncRunPercentTest {
    private val mo = 1024L * 1024
    private val progress = SyncProgress(runId = 1, jobId = 1, startedAt = 0, phase = SyncPhase.Transferring)

    private fun check(expected: Int, p: SyncProgress) {
        val run = p.toSyncRun(paused = false)
        assertEquals(expected, run.percent)
        assertEquals(expected, ProgressText.percent(p))
    }

    @Test
    fun `un gros dernier fichier ne bloque pas le pourcentage pres de la fin`() {
        // Neuf fichiers sur dix, mais un quart du volume.
        val p = progress.copy(totalFiles = 10, doneFiles = 9, totalBytes = 40_000 * mo, doneBytes = 10_000 * mo)
        check(25, p)
        assertEquals(0.25f, p.toSyncRun(paused = false).fraction, 0.001f)
    }

    @Test
    fun `les suppressions qui restent comptent`() {
        // Tout est copié (100 fichiers, 50 Mo), il reste 100 suppressions : (50 + 50) / (50 + 100).
        val p = progress.copy(totalFiles = 200, doneFiles = 100, totalBytes = 50 * mo, doneBytes = 50 * mo)
        check(66, p)
        check(99, p.copy(doneFiles = 199))
        check(100, p.copy(doneFiles = 200))
    }

    @Test
    fun `sans rien a copier, les actions seules`() = check(90, progress.copy(totalFiles = 10, doneFiles = 9))

    @Test
    fun `avant le plan, rien a compter`() {
        assertEquals(0, ProgressText.percent(progress))
        assertEquals(100, progress.toSyncRun(paused = false).percent)
    }
}
