package com.allsync.ui.screens.config

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import com.allsync.ui.screens.onboarding.Onboarding
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** Quitter le formulaire d'un stockage ne jette pas une saisie sans question ; l'adresse illisible est expliquée. */
class AjoutStockageScreenTest : ScreenTest() {
    private val abandonNew = "Abandonner ce stockage\u202F?"
    private val abandonEdit = "Abandonner les modifications\u202F?"

    private fun open(args: Screen.AjoutStockage) {
        vm.nav.open(args)
        showShell()
    }

    private fun type(field: String, text: String) {
        rule.onNode(hasSetTextAction() and hasText(field)).performTextInput(text)
        pass()
    }

    private fun tap(text: String) {
        rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    private fun headerBack() {
        rule.onNodeWithContentDescription("Retour").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    private fun systemBack() {
        rule.activity.onBackPressedDispatcher.onBackPressed()
        pass(1_000)
    }

    @Test
    fun the_header_arrow_asks_before_losing_a_new_storage() {
        val args = Screen.AjoutStockage(preset = StorageType.SMB)
        open(args)
        type("Mot de passe", "un long mot de passe")
        headerBack()
        rule.onNodeWithText(abandonNew).assertIsDisplayed()
        tap("Continuer")
        assertEquals(args, vm.nav.current)
        headerBack()
        tap("Abandonner")
        assertFalse(vm.nav.state.value.pageOpen)
    }

    @Test
    fun the_system_back_asks_before_losing_modifications() {
        val args = Screen.AjoutStockage(editStorageId = FakeIds.NAS)
        open(args)
        type("Nom", "Mon ")
        systemBack()
        rule.onNodeWithText(abandonEdit).assertIsDisplayed()
        assertEquals(args, vm.nav.current)
    }

    /** Pré-rempli par la recherche sur le réseau, le formulaire n'a encore rien à perdre. */
    @Test
    fun an_untouched_form_closes_at_once() {
        open(Screen.AjoutStockage.forDevice(DiscoveredDevice("Nextcloud", StorageType.WEBDAV, "cloud.local", 8443, "/dav", secure = true)))
        systemBack()
        assertFalse(vm.nav.state.value.pageOpen)
    }

    /** Dans le parcours d'accueil, hors de la pile de pages, le retour système demande aussi. */
    @Test
    fun onboarding_asks_too() {
        vm.onboardingStorage.value = Screen.AjoutStockage(preset = StorageType.SMB)
        show { Onboarding(vm) }
        type("Adresse", "nas.local")
        systemBack()
        rule.onNodeWithText(abandonNew).assertIsDisplayed()
        assertNotNull(vm.onboardingStorage.value)
        tap("Abandonner")
        assertNull(vm.onboardingStorage.value)
    }

    @Test
    fun an_unreadable_address_is_explained_under_its_field() {
        open(Screen.AjoutStockage(preset = StorageType.SMB))
        val reason = "Cette adresse n’est pas valide. Exemple\u202F: nas.local ou 192.168.1.20"
        rule.onNodeWithText(reason).assertDoesNotExist()
        type("Adresse", "nas local")
        rule.onNodeWithText(reason).assertExists()
    }

    @Test
    fun a_new_sftp_storage_needs_a_user() {
        open(Screen.AjoutStockage(preset = StorageType.SFTP, host = "nas.local"))
        type("Mot de passe", "secret")
        tap("Enregistrer")
        rule.onNodeWithText("Saisis l’utilisateur de ce compte avant d’enregistrer.").assertIsDisplayed()
        assertNull(repo.storages.value.firstOrNull { it.type == StorageType.SFTP && it.host == "nas.local" && it.username == null })
    }
}
