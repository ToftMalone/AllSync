package com.allsync.ui.screens.onboarding

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Endpoint
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.ui.MainShell
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PretScreenTest : ScreenTest() {
    private var then by mutableStateOf<Screen?>(null)

    private val flow = object : OnboardingFlow {
        override fun next() = Unit
        override fun back() = Unit
        override fun addStorage(preset: StorageType?, device: DiscoveredDevice?) = Unit
        override fun skipStorage() = Unit
        override fun finish(then: Screen?) {
            this@PretScreenTest.then = then
            vm.finishOnboarding(then)
        }
    }

    /** Touche l'idée [title] sur « Prêt », puis montre la page qu'elle ouvre. */
    private fun pick(title: String) {
        show { if (then == null) PretScreen(FakeIds.NAS, vm, flow) else MainShell(vm) }
        rule.onNodeWithText(title).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        assertEquals(Screen.Nouveau1(), vm.nav.current)
    }

    /** La racine du NAS en réception ferait descendre tout le partage : le dossier se choisit d'abord. */
    @Test
    fun the_music_idea_asks_for_the_folder_of_the_storage() {
        pick("Récupérer ma musique")
        assertNull(vm.draft.value.remote)
        assertEquals("/Music", vm.draft.value.local?.path)
        rule.onNodeWithText("Suivant").assertIsNotEnabled()
        rule.runOnIdle { vm.updateDraft { it.copy(remote = Endpoint(FakeIds.NAS, "/Musique")) } }
        pass()
        rule.onNodeWithText("Suivant").assertIsEnabled()
    }

    @Test
    fun the_documents_idea_asks_for_the_folder_of_the_storage() {
        pick("Synchroniser mes documents")
        assertNull(vm.draft.value.remote)
        assertEquals("/Documents", vm.draft.value.local?.path)
        rule.onNodeWithText("Suivant").assertIsNotEnabled()
    }

    /** Elle n'envoie que depuis le téléphone : rien à protéger. */
    @Test
    fun the_photos_idea_is_ready_at_once() {
        pick("Sauvegarder mes photos")
        assertEquals("/DCIM/Camera", vm.draft.value.local?.path)
        rule.onNodeWithText("Suivant").assertIsEnabled()
    }
}
