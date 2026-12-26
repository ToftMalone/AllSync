package com.allsync.ui.screens.create

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Filters
import com.allsync.data.model.Job
import com.allsync.data.model.JobDraft
import com.allsync.data.model.SyncMethod
import com.allsync.nav.Screen
import com.allsync.storage.StorageSecret
import com.allsync.ui.MainShell
import com.allsync.ui.ScreenTest
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.theme.AllSyncTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Enregistrer un job peut attendre la fin de sa synchro, ou échouer : l'assistant le dit. */
class WizardSaveTest : ScreenTest() {
    private var saves = 0
    private val end = CompletableDeferred<Unit>()

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long {
            saves++
            end.await()
            return fake.saveJob(job, encryptionPassword)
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

    private fun asked() = rule.onAllNodesWithText("Enregistrer quand même").fetchSemanticsNodes().size == 1

    /** « Musique » (miroir vers /Music) et une copie vers son dossier : demandé avant d'enregistrer, une fois. */
    @Test
    fun a_shared_folder_is_asked_before_saving() {
        end.complete(Unit)
        val music = checkNotNull(repo.job(FakeIds.JOB_MUSIQUE))
        vm.newJob(JobDraft(name = "Disques", remote = Endpoint(FakeIds.NAS, "/disques"), local = Endpoint(FakeIds.PHONE, "/Music/Vinyles"), method = SyncMethod.ReceiveOnly))
        vm.nav.open(Screen.Nouveau2())
        vm.nav.open(Screen.Nouveau3())
        val restoration = StateRestorationTester(rule)
        restoration.setContent {
            AllSyncTheme(settings) { CompositionLocalProvider(LocalToaster provides toaster) { MainShell(vm) } }
        }
        pass(1_000)
        tap("Créer le job")
        pass()
        assertTrue(asked())
        rule.onNodeWithText("Dossier partagé avec un autre job").assertIsDisplayed()
        rule.onNodeWithText("«\u00A0Musique\u00A0» peut supprimer des fichiers de ce job dans /Music/Vinyles (Téléphone).").assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        pass()
        assertTrue("la rotation garde la question", asked())
        assertEquals(0, saves)

        tap("Modifier")
        pass()
        assertFalse(asked())
        assertTrue(vm.nav.current is Screen.Nouveau3)
        assertEquals("Disques", vm.draft.value.name)

        tap("Créer le job")
        pass()
        tap("Enregistrer quand même")
        pass(1_000)
        assertEquals(1, saves)
        assertFalse(asked())
        val id = (vm.nav.current as Screen.Job).jobId

        // Accepté : renommer ne redemande pas ; exclure le dossier dans « Musique » puis l'y remettre, si.
        vm.editJob(id, 3)
        vm.updateDraft { it.copy(name = "Vinyles") }
        vm.saveDraft()
        pass(1_000)
        assertEquals("Vinyles", repo.job(id)?.name)
        runBlocking { repo.saveJob(music.copy(filters = Filters(exclude = listOf("Vinyles/")))) }
        vm.editJob(music.id, 3)
        vm.updateDraft { it.copy(filters = Filters()) }
        vm.saveDraft()
        pass(1_000)
        assertTrue(asked())
        assertEquals(listOf("Vinyles/"), repo.job(music.id)?.filters?.exclude)
        vm.hideDraftOverlap()
        // Une méthode qui ne supprime rien de ce côté : enregistré sans question.
        vm.updateDraft { it.withMethod(SyncMethod.ReceiveOnly) }
        vm.saveDraft()
        pass(1_000)
        assertEquals(SyncMethod.ReceiveOnly, repo.job(music.id)?.method)
        // Et de nouveau un miroir : la méthode change, demandé.
        vm.editJob(music.id, 2)
        vm.updateDraft { it.withMethod(SyncMethod.ReceiveMirror) }
        vm.saveDraft()
        pass()
        assertTrue(asked())
        assertEquals(SyncMethod.ReceiveOnly, repo.job(music.id)?.method)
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
