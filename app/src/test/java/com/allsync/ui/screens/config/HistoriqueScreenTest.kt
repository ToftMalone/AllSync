package com.allsync.ui.screens.config

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.ui.ScreenTest
import com.allsync.util.AppClock
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.Duration

class HistoriqueScreenTest : ScreenTest() {
    private val history = MutableStateFlow<List<HistoryEntry>>(emptyList())

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override val history = this@HistoriqueScreenTest.history
        override fun historyEntry(runId: Long) = history.value.firstOrNull { it.runId == runId }
    }

    private fun entry(runId: Long, jobId: Long, outcome: RunOutcome, conflicts: Int = 0, failure: RunFailure? = null) =
        HistoryEntry(runId, jobId, AppClock.now().minusHours(1), Duration.ofSeconds(5), outcome, conflicts = conflicts, failure = failure)

    private fun openHistory(vararg entries: HistoryEntry) {
        history.value = entries.toList()
        vm.nav.selectTab(Tab.History)
        showShell()
    }

    private fun tapRow(title: String) {
        rule.onNodeWithText(title, substring = true).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    private fun lastRun(jobId: Long): Long = checkNotNull(repo.job(jobId)?.lastRunId)

    /** Les conflits d'une ancienne synchro ont été tranchés depuis : rien « à trancher », et pas de nouvelle analyse. */
    @Test
    fun an_older_run_with_conflicts_is_not_to_decide_any_more() {
        openHistory(entry(5, FakeIds.JOB_SAUVEGARDES, RunOutcome.Conflicts, conflicts = 3))
        rule.onNodeWithText("À trancher").assertDoesNotExist()
        rule.onNodeWithText("3\u00A0conflits").assertIsDisplayed()
        tapRow("Sauvegardes · ")
        assertEquals(Screen.Termine(5), vm.nav.current)
        rule.onNodeWithText("Synchro terminée").assertExists()
        rule.onNodeWithText("Trancher les conflits").assertDoesNotExist()
    }

    @Test
    fun the_last_run_with_pending_conflicts_opens_the_analysis() {
        openHistory(entry(lastRun(FakeIds.JOB_SAUVEGARDES), FakeIds.JOB_SAUVEGARDES, RunOutcome.Conflicts, conflicts = 2))
        rule.onNodeWithText("À trancher").assertIsDisplayed()
        tapRow("Sauvegardes · ")
        assertEquals(Screen.Analyse(FakeIds.JOB_SAUVEGARDES), vm.nav.current)
    }

    /** Le Détail du job ne montre que la dernière synchro : un ancien échec ouvre la sienne, qui en dit la raison. */
    @Test
    fun an_older_failure_opens_its_own_page() {
        openHistory(entry(5, FakeIds.JOB_PHOTOS, RunOutcome.Failed, failure = RunFailure.NoSpace(FakeIds.NAS)))
        tapRow("Photos · ")
        assertEquals(Screen.Termine(5), vm.nav.current)
    }

    @Test
    fun the_last_failure_opens_the_job() {
        openHistory(entry(lastRun(FakeIds.JOB_PHOTOS), FakeIds.JOB_PHOTOS, RunOutcome.Failed, failure = RunFailure.NoSpace(FakeIds.NAS)))
        tapRow("Photos · ")
        assertEquals(Screen.Job(FakeIds.JOB_PHOTOS), vm.nav.current)
    }

    /** « Voir le journal » : les synchros de ce job seulement, jusqu'à retirer la puce ou quitter l'onglet. */
    @Test
    fun the_journal_shows_one_job() {
        history.value = listOf(
            entry(5, FakeIds.JOB_PHOTOS, RunOutcome.Success), entry(6, FakeIds.JOB_MUSIQUE, RunOutcome.Success),
        )
        vm.nav.open(Screen.Termine(5))
        showShell()
        tapRow("Voir le journal")
        assertEquals(Tab.History, vm.nav.state.value.tab)
        rule.onNodeWithText("Photos · ", substring = true).assertIsDisplayed()
        rule.onNodeWithText("Musique · ", substring = true).assertDoesNotExist()

        rule.onNodeWithContentDescription("Retirer Job\u202F: Photos").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        rule.onNodeWithText("Musique · ", substring = true).assertIsDisplayed()

        vm.openJournal(FakeIds.JOB_PHOTOS)
        vm.nav.selectTab(Tab.Jobs)
        pass()
        vm.nav.selectTab(Tab.History)
        pass(1_000)
        rule.onNodeWithText("Musique · ", substring = true).assertIsDisplayed()
    }

    /** « Voir le journal » au-dessus d'une saisie ramène à elle : l'Historique ouvert plus tard montre tout. */
    @Test
    fun a_journal_that_did_not_open_leaves_no_filter() {
        vm.nav.selectTab(Tab.History)
        vm.nav.open(Screen.AjoutStockage())
        vm.nav.open(Screen.Termine(5))
        vm.openJournal(FakeIds.JOB_PHOTOS)
        assertEquals(Screen.AjoutStockage(), vm.nav.current)
        assertEquals(null, vm.historyJob.value)
    }

    /** L'onglet garde son filtre d'une visite à l'autre : « Voir le journal » montre quand même la synchro demandée. */
    @Test
    fun the_journal_opens_without_the_filter_left_on_the_tab() {
        history.value = listOf(entry(5, FakeIds.JOB_PHOTOS, RunOutcome.Success))
        vm.nav.selectTab(Tab.History)
        showShell()
        tapRow("Erreurs")
        pass(1_000)
        rule.onNodeWithText("Photos · ", substring = true).assertDoesNotExist()
        vm.nav.selectTab(Tab.Jobs)
        pass(1_000)
        vm.openJournal(FakeIds.JOB_PHOTOS)
        pass(1_000)
        rule.onNodeWithText("Photos · ", substring = true).assertIsDisplayed()
    }
}
