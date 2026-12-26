package com.allsync.ui.screens.create

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.JobDraft
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Filtres (étape 3) : un motif tapé sans toucher « Terminé » du clavier compte quand même. */
class Nouveau3ScreenTest : ScreenTest() {
    private fun typeInclude(text: String) {
        rule.onAllNodesWithText("Ajouter").onFirst().performSemanticsAction(SemanticsActions.OnClick)
        pass()
        rule.onNodeWithContentDescription("Nouveau motif").performTextInput(text)
        pass()
    }

    private fun tap(text: String) {
        rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        pass()
    }

    private fun openStep3(editing: Boolean) {
        if (editing) return vm.editJob(FakeIds.JOB_DOCUMENTS, 3)
        vm.startDraft(JobDraft.from(checkNotNull(repo.job(FakeIds.JOB_DOCUMENTS))).copy(name = "Nouveau"))
        vm.nav.open(Screen.Nouveau1())
        vm.nav.open(Screen.Nouveau2())
        vm.nav.open(Screen.Nouveau3())
    }

    @Test
    fun a_typed_pattern_is_saved_with_the_new_job() {
        openStep3(editing = false)
        showShell()
        typeInclude("*.pdf")
        tap("Créer le job")
        tap("Enregistrer quand même") // les mêmes dossiers que « Documents », à double sens lui aussi
        assertEquals(listOf("*.pdf"), repo.jobs.value.single { it.name == "Nouveau" }.filters.include)
    }

    @Test
    fun a_typed_pattern_is_saved_with_the_modification() {
        openStep3(editing = true)
        showShell()
        typeInclude("*.pdf")
        tap("Enregistrer")
        assertEquals(listOf("*.pdf"), checkNotNull(repo.job(FakeIds.JOB_DOCUMENTS)).filters.include)
    }

    @Test
    fun a_typed_pattern_is_kept_by_the_previous_button() {
        openStep3(editing = false)
        showShell()
        typeInclude("*.pdf")
        tap("Retour")
        assertTrue(vm.nav.current is Screen.Nouveau2)
        assertEquals(listOf("*.pdf"), vm.draft.value.filters.include)
    }

    @Test
    fun cancelling_a_typed_pattern_asks_first() {
        openStep3(editing = true)
        showShell()
        typeInclude("*.pdf")
        tap("Annuler")
        rule.onNodeWithText("Abandonner les modifications\u202F?").assertIsDisplayed()
        assertTrue(vm.nav.current is Screen.Nouveau3)
    }
}
