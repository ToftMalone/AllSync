package com.allsync.ui.screens.create

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.Job
import com.allsync.data.model.SyncInterval
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import com.allsync.ui.screens.sync.nextShown
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** « Chaque jour à une heure précise » dans la feuille Planifier. */
class DailyTimeTest : ScreenTest() {
    private fun tap(text: String) {
        rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    @Test
    fun a_fixed_time_replaces_the_interval_and_the_other_way_round() {
        vm.editJob(FakeIds.JOB_DOCUMENTS, 2)
        vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = false, interval = SyncInterval.Hourly)) }
        showShell()
        tap("Planifier")
        tap("Chaque jour à une heure précise")
        rule.onNodeWithText("Chaque jour à").assertIsDisplayed()
        tap("OK")
        assertEquals(180, vm.draft.value.triggers.dailyAt)
        assertTrue(vm.draft.value.triggers.scheduled)
        rule.onNodeWithText("Chaque jour à 03:00").assertExists()

        tap("Planifier")
        tap("Toutes les 6\u00A0h")
        assertNull(vm.draft.value.triggers.dailyAt)
        assertEquals(SyncInterval.Every6Hours, vm.draft.value.triggers.interval)
        assertTrue(vm.nav.current is Screen.Nouveau2)
    }

    @Test
    fun the_next_sync_shown_is_never_a_time_already_past() {
        val now = LocalDateTime.of(2027, 1, 11, 10, 0)
        val job: Job = checkNotNull(repo.job(FakeIds.JOB_PHOTOS)).let { it.copy(triggers = it.triggers.copy(dailyAt = 180)) }
        val tonight = LocalDateTime.of(2027, 1, 12, 3, 0)
        assertEquals(tonight, nextShown(job.copy(nextRunAt = tonight), now))
        // Celle de 03:00 attend encore la charge.
        assertEquals(tonight, nextShown(job.copy(nextRunAt = now.withHour(3)), now))
        assertNull("arrière-plan coupé", nextShown(job.copy(nextRunAt = null), now))
    }
}
