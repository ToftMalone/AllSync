package com.allsync.ui.screens.create

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.allsync.data.AllSyncRepository
import com.allsync.data.EncryptedFolderChangeException
import com.allsync.data.EncryptionPasswordNotSavedException
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Job
import com.allsync.data.model.JobDraft
import com.allsync.data.model.Side
import com.allsync.nav.Screen
import com.allsync.storage.StorageSecret
import com.allsync.ui.ScreenTest
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** « Chiffrer sur le stockage » dans l'assistant, et le mot de passe manquant sur le Détail du job. */
class EncryptionWizardTest : ScreenTest() {
    private var refusal: Exception? = null
    private val passwords = mutableListOf<String?>()

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long {
            refusal?.let { throw it }
            passwords += encryptionPassword?.value?.concatToString()
            return fake.saveJob(job, encryptionPassword)
        }
    }

    private fun row() = rule.onAllNodesWithText("Chiffrer sur le stockage")[0]

    private fun type(first: String, second: String) {
        rule.onAllNodes(hasSetTextAction())[0].performTextInput(first)
        rule.onAllNodes(hasSetTextAction())[1].performTextInput(second)
        pass()
    }

    private fun newJob() {
        vm.newJob(JobDraft(name = "Coffre", remote = Endpoint(FakeIds.NAS, "/coffre"), local = Endpoint(FakeIds.PHONE, "/Privé")))
        vm.nav.open(Screen.Nouveau2())
        vm.nav.open(Screen.Nouveau3())
        showShell()
        pass(1_000)
        row().performScrollTo()
    }

    private fun encryptPhotos(missing: Boolean) {
        val photos = checkNotNull(repo.job(FakeIds.JOB_PHOTOS))
        runBlocking { repo.saveJob(photos.copy(options = photos.options.copy(encrypt = true), encryptionPasswordMissing = missing)) }
    }

    @Test
    fun the_option_turns_on_only_with_a_password_typed_twice() {
        newJob()
        // L'interrupteur ouvre la feuille ; la fermer ne chiffre rien.
        rule.onAllNodes(isToggleable()).let { it[it.fetchSemanticsNodes().size - 2] }.performClick()
        pass(1_000)
        assertFalse(vm.draft.value.options.encrypt)
        rule.onNodeWithText("Terminé").assertIsNotEnabled()
        type("court", "court")
        rule.onNodeWithText("8\u00A0caractères au moins").assertIsDisplayed()
        rule.onNodeWithText("Terminé").assertIsNotEnabled()
        type("rage", "rAge")
        rule.onNodeWithText("Les deux mots de passe sont différents").assertIsDisplayed()
        rule.onNodeWithText("Terminé").assertIsNotEnabled()
        rule.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().let { assertEquals(2, it.size) }
        assertFalse(vm.draft.value.options.encrypt)
        assertNull(vm.draft.value.encryptionPassword)
    }

    @Test
    fun a_new_encrypted_job_is_saved_with_its_password() {
        newJob()
        row().performClick()
        pass(1_000)
        type("mot de passe", "mot de passe")
        rule.onNodeWithText("Terminé").assertIsEnabled().performClick()
        pass(1_000)
        assertTrue(vm.draft.value.options.encrypt)
        assertFalse("mot de passe" in vm.draft.value.toString())
        rule.onNodeWithText("Noms et contenu des fichiers").assertExists()

        refusal = EncryptionPasswordNotSavedException(Exception())
        rule.onNodeWithText("Créer le job").performClick()
        pass(1_000)
        rule.onNodeWithText("Mot de passe non enregistré").assertIsDisplayed()
        rule.onNodeWithText("OK").performClick()
        pass()
        refusal = null
        rule.onNodeWithText("Créer le job").performClick()
        pass(1_000)
        assertEquals(listOf<String?>("mot de passe"), passwords)
        assertTrue(vm.nav.current is Screen.Job)
        rule.onNodeWithText("Chiffré sur le stockage").assertExists()
    }

    @Test
    fun turning_it_off_asks_for_another_folder_and_opens_it() {
        encryptPhotos(missing = false)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        showShell()
        pass(1_000)
        vm.updateDraft { it.copy(options = it.options.copy(encrypt = false)) }
        refusal = EncryptedFolderChangeException()
        pass()
        rule.onNodeWithText("Enregistrer").performClick()
        pass(1_000)
        rule.onNodeWithText("Choisis un autre dossier distant").assertIsDisplayed()
        rule.onNodeWithText("Choisir un dossier").performClick()
        pass(1_000)
        assertEquals(Screen.Dossier(Side.Remote), vm.nav.current)
        // Dossier choisi : retour à l'étape, le brouillon est toujours là, et il s'enregistre.
        vm.updateDraft { it.copy(remote = Endpoint(FakeIds.NAS, "/autre")) }
        vm.nav.back()
        pass(1_000)
        assertTrue(vm.nav.current is Screen.Nouveau3)
        refusal = null
        rule.onNodeWithText("Enregistrer").performClick()
        pass(1_000)
        assertFalse(checkNotNull(repo.job(FakeIds.JOB_PHOTOS)).options.encrypt)
        assertEquals("/autre", repo.job(FakeIds.JOB_PHOTOS)?.remote?.path)
    }

    /** Importé : le Détail mène aux options, où un mot de passe court, choisi ailleurs, se retape. */
    @Test
    fun a_missing_password_is_typed_from_the_job_page() {
        encryptPhotos(missing = true)
        vm.nav.open(Screen.Job(FakeIds.JOB_PHOTOS))
        showShell()
        pass(1_000)
        rule.onNodeWithText("Saisir le mot de passe").performScrollTo().performClick()
        pass(1_000)
        rule.onNodeWithText("Mot de passe à saisir").performScrollTo().performClick()
        pass(1_000)
        type("court", "court")
        rule.onNodeWithText("Terminé").assertIsEnabled().performClick()
        pass(1_000)
        rule.onNodeWithText("Enregistrer").performClick()
        pass(1_000)
        assertEquals(listOf<String?>("court"), passwords)
        assertFalse(checkNotNull(repo.job(FakeIds.JOB_PHOTOS)).encryptionPasswordMissing)
        rule.onNodeWithText("Mot de passe de chiffrement à saisir").assertDoesNotExist()
    }
}
