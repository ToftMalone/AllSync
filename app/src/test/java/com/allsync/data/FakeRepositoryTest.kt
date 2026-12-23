package com.allsync.data

import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.JobStatus
import com.allsync.data.model.RunOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class FakeRepositoryTest {
    private val now = LocalDateTime.of(2026, 12, 19, 21, 30)

    private fun TestScope.repo(startDocuments: Boolean = true) =
        FakeRepository(backgroundScope, clock = { now }, startDocumentsRun = startDocuments)

    @Test
    fun `les valeurs des maquettes sont la au demarrage`() = runTest {
        val repo = repo()
        assertEquals(5, repo.storages.value.size)
        assertEquals(listOf("Photos", "Documents", "Musique", "Sauvegardes"), repo.jobs.value.map { it.name })
        val run = repo.runs.value.getValue(FakeIds.JOB_DOCUMENTS)
        assertEquals(62, run.percent)
        assertEquals(184, run.doneFiles)
        assertEquals(129, repo.analyses.value.getValue(FakeIds.JOB_PHOTOS).filesToSync)
    }

    @Test
    fun `la synchro de Documents avance de 1 pour cent par seconde et finit comme la maquette`() = runTest {
        val repo = repo()
        advanceTimeBy(1_001)
        assertEquals(63, repo.runs.value.getValue(FakeIds.JOB_DOCUMENTS).percent)
        advanceTimeBy(40_000)
        runCurrent()
        assertNull(repo.runs.value[FakeIds.JOB_DOCUMENTS])
        val entry = repo.history.value.first()
        assertEquals(FakeIds.RUN_DOCUMENTS_EN_COURS, entry.runId)
        assertEquals(RunOutcome.Success, entry.outcome)
        assertEquals(152, entry.sent)
        assertEquals(144, entry.received)
        assertEquals(952, entry.unchanged)
        assertEquals(JobStatus.Ok, repo.job(FakeIds.JOB_DOCUMENTS)?.status)
        assertEquals(127, repo.runsThisMonth.value)
    }

    @Test
    fun `une synchro en pause n avance plus`() = runTest {
        val repo = repo()
        repo.pauseSync(FakeIds.JOB_DOCUMENTS)
        advanceTimeBy(5_000)
        assertEquals(62, repo.runs.value.getValue(FakeIds.JOB_DOCUMENTS).percent)
        repo.resumeSync(FakeIds.JOB_DOCUMENTS)
        advanceTimeBy(2_001)
        assertTrue(repo.runs.value.getValue(FakeIds.JOB_DOCUMENTS).percent in 63..65)
    }

    @Test
    fun `trancher un conflit change le nombre de fichiers a synchroniser`() = runTest {
        val repo = repo(startDocuments = false)
        repo.resolveConflict(FakeIds.JOB_PHOTOS, conflictId = 2, choice = ConflictChoice.Both)
        val analysis = repo.analyses.value.getValue(FakeIds.JOB_PHOTOS)
        assertEquals(130, analysis.filesToSync)
        assertEquals(0, analysis.conflicts.count { it.choice == null })
    }

    @Test
    fun `lancer une synchro passe le job en cours`() = runTest {
        val repo = repo(startDocuments = false)
        repo.startSync(FakeIds.JOB_MUSIQUE)
        assertEquals(JobStatus.Running, repo.job(FakeIds.JOB_MUSIQUE)?.status)
        assertTrue(FakeIds.JOB_MUSIQUE in repo.runs.value)
    }
}
