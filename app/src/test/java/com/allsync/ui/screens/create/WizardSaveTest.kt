package com.allsync.ui.screens.create

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.Job
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Enregistrer un job peut attendre la fin de sa synchro, ou échouer : l'assistant le dit. */
class WizardSaveTest : ScreenTest() {
    private var saves = 0
    private val end = CompletableDeferred<Unit>()

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override suspend fun saveJob(job: Job): Long {
            saves++
            end.await()
            return fake.saveJob(job)
        }
    }

    private fun tap(text: String) = rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)

    private fun edit() {
        vm.editJob(FakeIds.JOB_DOCUMENTS, 3)
        showShell()
        vm.updateDraft { it.copy(name = "Papiers") }
        pass()
        tap("Enregistrer")
    }

    @Test
    fun a_slow_save_is_said_and_cannot_be_abandoned() {
        edit()
        pass(200)
        rule.onNodeWithText("Enregistrer").assertIsNotEnabled()
        pass(400)
        rule.onNodeWithText("Enregistrement…").assertIsNotEnabled()
        tap("Annuler")
        pass()
        assertTrue(vm.nav.current is Screen.Nouveau3)
        rule.onNodeWithText("Abandonner les modifications\u202F?").assertDoesNotExist()

        end.complete(Unit)
        pass(1_000)
        assertEquals(1, saves)
        assertEquals("Papiers", repo.job(FakeIds.JOB_DOCUMENTS)?.name)
        assertTrue(vm.nav.current !is Screen.Nouveau3)
    }

    @Test
    fun a_failed_save_is_said_and_keeps_the_wizard() {
        edit()
        pass()
        end.completeExceptionally(IllegalStateException("base illisible"))
        pass(1_000)
        rule.onNodeWithText("Enregistrement impossible").assertIsDisplayed()
        tap("OK")
        pass()
        assertTrue(vm.nav.current is Screen.Nouveau3)
        rule.onNodeWithText("Enregistrer").assertIsEnabled()
        assertEquals("Papiers", vm.draft.value.name)
    }
}
