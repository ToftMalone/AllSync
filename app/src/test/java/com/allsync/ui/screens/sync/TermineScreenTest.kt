package com.allsync.ui.screens.sync

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import com.allsync.util.AppClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration

class TermineScreenTest : ScreenTest() {
    /** L'historique vu par les écrans (le vrai est plafonné à 2 000 lignes) ; [lastRun] n'y est pas forcément. */
    private val history = MutableStateFlow<List<HistoryEntry>>(emptyList())
    private var lastRun: HistoryEntry? = null

    /** Conflits du job « Photos » : à trancher, puis choix faits mais pas encore appliqués. */
    private val pending = MutableStateFlow(0 to 0)

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override val jobs = MutableStateFlow(fake.jobs.value).also { shown ->
            pending.onEach { (toDecide, toApply) ->
                shown.value = fake.jobs.value.map {
                    if (it.id == FakeIds.JOB_PHOTOS) it.copy(pendingConflicts = toDecide, choicesToApply = toApply) else it
                }
            }.launchIn(CoroutineScope(Dispatchers.Unconfined))
        }
        override val history = this@TermineScreenTest.history
        override fun historyEntry(runId: Long) = history.value.firstOrNull { it.runId == runId } ?: lastRun?.takeIf { it.runId == runId }
    }

    private fun entry(runId: Long, failure: RunFailure? = null, errors: Int = 0) = HistoryEntry(
        runId, FakeIds.JOB_PHOTOS, AppClock.now().minusMinutes(8), Duration.ofSeconds(5),
        if (failure != null) RunOutcome.Failed else RunOutcome.Success, failure = failure, errors = errors,
    )

    private fun open(runId: Long) {
        vm.nav.open(Screen.Termine(runId))
        showShell()
    }

    /** Mot de passe refusé : le bouton mène à la page du stockage. */
    @Test
    fun a_rejected_password_leads_to_the_storage() {
        history.value = listOf(entry(5, RunFailure.AuthRejected(FakeIds.NAS)))
        open(5)
        rule.onNodeWithText("Ouvrir le stockage").performSemanticsAction(SemanticsActions.OnClick)
        pass()
        assertEquals(Screen.AjoutStockage(editStorageId = FakeIds.NAS), vm.nav.current)
    }

    @Test
    fun an_unreachable_storage_has_no_button() {
        history.value = listOf(entry(5, RunFailure.StorageUnreachable(FakeIds.NAS)))
        open(5)
        rule.onNodeWithText("Synchro échouée").assertExists()
        rule.onNodeWithText("Ouvrir le stockage").assertDoesNotExist()
    }

    /** Une synchro qui n'a fait que renommer le dit, au bilan comme sur la page du job. */
    @Test
    fun a_run_with_only_renames_says_so() {
        val runId = checkNotNull(repo.job(FakeIds.JOB_PHOTOS)?.lastRunId)
        history.value = listOf(entry(runId).copy(renamed = 3))
        open(runId)
        rule.onNodeWithText("renommés", useUnmergedTree = true).assertExists()
        vm.nav.replaceTop(Screen.Job(FakeIds.JOB_PHOTOS))
        pass(1_000)
        rule.onNodeWithText("3 fichiers renommés", substring = true).assertExists()
    }

    /** « Prochaine synchro » vient du job : sous sa dernière synchro seulement, et si la date est à venir. */
    @Test
    fun the_next_sync_is_read_from_the_job() {
        val job = checkNotNull(repo.job(FakeIds.JOB_PHOTOS))
        history.value = listOf(entry(checkNotNull(job.lastRunId)), entry(5))
        open(job.lastRunId!!)
        rule.onNodeWithText("Prochaine synchro", substring = true).assertExists()
        vm.nav.replaceTop(Screen.Termine(5))
        pass(1_000)
        rule.onNodeWithText("Prochaine synchro", substring = true).assertDoesNotExist()
    }

    /** Un job rare, sorti de l'historique plafonné par ceux qui tournent toutes les 15 min : sa dernière synchro reste. */
    @Test
    fun the_last_sync_of_a_rare_job_is_still_shown() {
        val runId = checkNotNull(repo.job(FakeIds.JOB_PHOTOS)?.lastRunId)
        lastRun = entry(runId, RunFailure.StorageUnreachable(FakeIds.NAS))
        open(runId)
        rule.onNodeWithText("Synchro échouée").assertExists()
        vm.nav.replaceTop(Screen.Job(FakeIds.JOB_PHOTOS))
        pass(1_000)
        rule.onNodeWithText("Dernière synchro").assertExists()
        rule.onNodeWithText("NAS injoignable", substring = true).assertExists()
    }

    /** Conflits tranchés depuis : plus rien « à trancher », mais l'Analyse reste à portée pour appliquer les choix. */
    @Test
    fun decided_conflicts_are_no_longer_to_decide() {
        val runId = checkNotNull(repo.job(FakeIds.JOB_PHOTOS)?.lastRunId)
        history.value = listOf(entry(runId).copy(outcome = RunOutcome.Conflicts, conflicts = 2))
        pending.value = 2 to 0
        open(runId)
        rule.onNodeWithText("Conflits à trancher").assertExists()
        pending.value = 0 to 2
        pass(1_000)
        rule.onNodeWithText("Conflits à trancher").assertDoesNotExist()
        rule.onNodeWithText("Analyser").performSemanticsAction(SemanticsActions.OnClick)
        pass()
        assertEquals(Screen.Analyse(FakeIds.JOB_PHOTOS), vm.nav.current)
    }
}
