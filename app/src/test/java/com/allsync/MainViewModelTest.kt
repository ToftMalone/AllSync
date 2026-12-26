package com.allsync

import android.os.Looper
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.Endpoint
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.nav.Screen
import com.allsync.nav.isWizard
import com.allsync.ui.screens.config.StorageForm
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class MainViewModelTest {
    @Test
    fun a_double_tap_on_create_saves_one_job() = runBlocking {
        // Robolectric n'a pas de stockage externe : l'état du système (accès aux fichiers) ne pourrait pas être lu.
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val vm = MainViewModel(app)
        vm.newJob()
        vm.updateDraft {
            it.copy(name = "Photos", remote = Endpoint(nas, "/Copie"), local = Endpoint(phone, "/DCIM"), method = SyncMethod.SendOnly)
        }
        vm.saveDraft()
        vm.saveDraft()
        withTimeout(5_000) {
            while (db.jobs().all().isEmpty()) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        assertEquals(1, db.jobs().all().size)
        db.close()
    }

    /** « Recréer » un job v0.1 (deux stockages réseau) converti en [method] ; renvoie l'entité enregistrée. */
    private fun recreate(method: SyncMethod, through: (MainViewModel, Long) -> Unit = { _, _ -> }) = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val ftp = db.storages().insert(StorageEntity(type = "FTP", name = "Serveur", host = "ftp", auth = "Password"))
        val jobId = db.jobs().insert(
            JobEntity(
                name = "Archives", localStorageId = ftp, localPath = "/A", remoteStorageId = nas, remotePath = "/B",
                method = method.name, enabled = false, invalidReason = "BothRemote",
            ),
        )
        val vm = MainViewModel(app)
        withTimeout(5_000) {
            while (vm.repository.job(jobId) == null) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        vm.recreateJob(jobId)
        // L'étape 1 mène à l'étape 2 (méthode et avertissement), jamais directement à l'enregistrement.
        assertEquals(Screen.Nouveau1(jobId, recreate = true), vm.nav.current)
        vm.updateDraft { it.copy(local = Endpoint(phone, "/DCIM")) }
        through(vm, jobId)
        vm.saveDraft()
        withTimeout(5_000) {
            while (db.jobs().get(jobId)!!.invalidReason != null || vm.nav.state.value.stack.any { it.isWizard }) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        repeat(20) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        val saved = db.jobs().get(jobId)!!
        db.close()
        saved
    }

    @Test
    fun recreating_a_mirror_job_leaves_it_paused() {
        val saved = recreate(SyncMethod.SendMirror) { vm, id -> vm.nav.open(Screen.Nouveau2(id, recreate = true)) }
        assertEquals(SyncMethod.SendMirror.name, saved.method)
        assertEquals("/DCIM", saved.localPath)
        assertFalse("un miroir ne repart pas tout seul dans un dossier neuf", saved.enabled)
    }

    @Test
    fun recreating_a_copy_job_enables_it_again() {
        val saved = recreate(SyncMethod.ReceiveOnly) { vm, id -> vm.nav.open(Screen.Nouveau2(id, recreate = true)) }
        assertTrue(saved.enabled)
    }

    @Test
    fun recreating_a_mirror_job_switched_to_send_only_enables_it() {
        val saved = recreate(SyncMethod.SendMirror) { vm, _ -> vm.updateDraft { it.withMethod(SyncMethod.SendOnly) } }
        assertEquals(SyncMethod.SendOnly.name, saved.method)
        assertTrue(saved.enabled)
    }

    @Test
    fun a_notification_tapped_after_a_cold_start_opens_its_job() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val jobId = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/Copie", method = "SendOnly"),
        )
        val vm = MainViewModel(app)
        vm.openResult(jobId, runId = 7) // la liste des jobs n'est pas encore lue
        withTimeout(5_000) {
            while (vm.nav.current != Screen.Termine(7)) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        assertEquals(listOf(Screen.Job(jobId), Screen.Termine(7)), vm.nav.state.value.stack)

        // Pendant une saisie, elle s'ouvre par-dessus : le retour ramène au brouillon.
        vm.nav.home()
        vm.newJob()
        vm.openResult(jobId, runId = 8)
        withTimeout(5_000) {
            while (vm.nav.current != Screen.Termine(8)) {
                shadowOf(Looper.getMainLooper()).idle()
                delay(10)
            }
        }
        vm.nav.back()
        assertEquals(listOf<Screen>(Screen.Nouveau1()), vm.nav.state.value.stack)
        db.close()
    }

    /** Robolectric n'a pas de Keystore : le coffre refuse tout, comme sur un téléphone où il est en panne. */
    @Test
    fun a_password_the_vault_refuses_keeps_the_form_open_and_never_adds_the_storage_twice() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val vm = MainViewModel(app)
        val db = app.container.database
        val form = StorageForm.new(StorageType.FTP, "nas.local") { it.name }
        form.updateUser("moi")
        suspend fun save() {
            vm.saveStorageForm(form, null)
            withTimeout(5_000) {
                while (form.saving && form.savedId == null) {
                    shadowOf(Looper.getMainLooper()).idle()
                    delay(10)
                }
            }
        }
        repeat(2) {
            form.updatePassword("secret")
            assertFalse("une saisie efface le message", form.secretNotSaved)
            save()
            assertTrue(form.secretNotSaved)
            assertFalse("le bouton sert de nouveau", form.saving)
            assertNull("la page reste ouverte", form.savedId)
            assertFalse("déjà enregistré : rien à abandonner", form.hasUnsavedInput)
            assertEquals(db.storages().all().single { it.host == "nas.local" }.id, form.keptId)
        }
        assertEquals(1, db.storages().all().count { it.host == "nas.local" })
        form.updatePassword("")
        assertTrue("sans mot de passe, le coffre n'a rien à fournir", form.missingSecret(null))
        db.close()
    }

    @Test
    fun editing_a_job_over_a_new_one_keeps_the_new_one() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val photos = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/Copie", method = "SendOnly"),
        )
        val vm = MainViewModel(app)
        suspend fun until(done: suspend () -> Boolean) = withTimeout(5_000) {
            while (!done()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        until { vm.repository.job(photos) != null }

        vm.newJob()
        val typed = vm.draft.value.copy(name = "Musique", remote = Endpoint(nas, "/Musique"), local = Endpoint(phone, "/Music"))
        vm.updateDraft { typed }
        // Notification « préparation » de Photos : son Détail s'ouvre par-dessus, le crayon aussi, puis tout se referme.
        vm.openRun(photos)
        assertEquals(Screen.Job(photos), vm.nav.current)
        vm.editJob(photos, step = 1)
        assertEquals("Photos", vm.draft.value.name)
        assertEquals("rien n'a encore changé", vm.draftBaseline, vm.draft.value)
        vm.nav.closeWizard()
        assertEquals("le nouveau job n'a pas bougé", typed, vm.draft.value)
        assertNotEquals("sa question « Abandonner ? » non plus", vm.draftBaseline, vm.draft.value)

        // Enregistrer la modification, puis créer : deux jobs, chacun le sien.
        vm.editJob(photos, step = 1)
        vm.updateDraft { it.copy(name = "Photos du NAS") }
        vm.saveDraft()
        until { vm.nav.current == Screen.Job(photos) && db.jobs().get(photos)!!.name == "Photos du NAS" }
        vm.nav.back()
        assertEquals(Screen.Nouveau1(), vm.nav.current)
        assertEquals(typed, vm.draft.value)
        vm.saveDraft()
        until { db.jobs().all().size == 2 }
        assertEquals(setOf("Photos du NAS", "Musique"), db.jobs().all().map { it.name }.toSet())
        until { vm.nav.state.value.stack.none { it.isWizard } }
        db.close()
    }

    @Test
    fun the_pencil_of_a_job_already_being_edited_returns_to_that_edit() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val photos = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/Copie", method = "SendOnly"),
        )
        val vm = MainViewModel(app)
        withTimeout(5_000) { while (vm.repository.job(photos) == null) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        vm.nav.open(Screen.Job(photos))
        vm.editJob(photos, step = 1)
        vm.updateDraft { it.copy(name = "Vacances") }
        vm.openRun(photos)
        vm.editJob(photos, step = 1)
        assertEquals(listOf(Screen.Job(photos), Screen.Nouveau1(photos)), vm.nav.state.value.stack)
        assertEquals("Vacances", vm.draft.value.name)
        db.close()
    }

    @Test
    fun saving_over_an_edit_of_the_same_job_is_not_undone_by_that_edit() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val photos = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/Copie", method = "SendMirror"),
        )
        val vm = MainViewModel(app)
        suspend fun until(done: suspend () -> Boolean) = withTimeout(5_000) {
            while (!done()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        until { vm.repository.job(photos) != null }

        // Le nom est en cours de saisie ; la notification mène au Détail du même job, où le miroir est abandonné.
        vm.nav.open(Screen.Job(photos))
        vm.editJob(photos, step = 1)
        vm.updateDraft { it.copy(name = "Vacances") }
        vm.openRun(photos)
        vm.editJob(photos, step = 2)
        vm.updateDraft { it.withMethod(SyncMethod.SendOnly) }
        vm.saveDraft()
        until { vm.nav.current == Screen.Job(photos) && db.jobs().get(photos)!!.method == "SendOnly" }
        vm.nav.back()
        assertEquals(Screen.Nouveau1(photos), vm.nav.current)
        assertEquals("Vacances", vm.draft.value.name)
        vm.saveDraft()
        until { db.jobs().get(photos)!!.name == "Vacances" }
        assertEquals("le miroir ne revient pas", "SendOnly", db.jobs().get(photos)!!.method)
        until { vm.nav.state.value.stack.none { it.isWizard } }
        db.close()
    }

    @Test
    fun a_second_storage_form_leaves_the_first_one_alone() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val vm = MainViewModel(app)
        fun form(page: Screen.AjoutStockage) = vm.storageForm(page) { StorageForm.new(StorageType.SMB, "nas.local") { it.name } }
        suspend fun settle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        val new = Screen.AjoutStockage()
        val edited = Screen.AjoutStockage(editStorageId = 5)
        vm.nav.open(new)
        val first = form(new)
        first.updatePassword("secret")
        // Notification touchée, puis « Modifier le stockage » depuis le Détail du job.
        vm.nav.push(Screen.Job(1))
        vm.nav.open(edited)
        val second = form(edited)
        settle()
        assertNotSame(first, second)
        vm.nav.back()
        settle()
        assertFalse("sa page est fermée : oublié", vm.releaseStorageForm(second))
        vm.nav.back()
        settle()
        assertSame("la première saisie est intacte", first, form(new))
        app.container.database.close()
    }

    @Test
    fun a_storage_form_lives_as_long_as_its_page() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val vm = MainViewModel(app)
        val page = Screen.AjoutStockage(preset = StorageType.SMB)
        fun form() = vm.storageForm(page) { StorageForm.new(StorageType.SMB, "nas.local") { it.name } }
        suspend fun settle() = repeat(5) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        vm.nav.open(page)
        val first = form()
        first.updatePassword("secret")
        settle()
        assertSame("une rotation retrouve le mot de passe", first, form())
        vm.nav.push(Screen.Job(1))
        settle()
        assertSame("une page par-dessus aussi", first, form())
        vm.nav.home()
        settle()
        assertSame("le bouton maison de cette page ramène au formulaire", first, form())
        vm.nav.home()
        settle()
        assertNotSame("page fermée : formulaire oublié", first, form())
        app.container.database.close()
    }

    /** Notification touchée pendant l'enregistrement, puis « Modifier » un autre job : seul l'assistant enregistré se ferme. */
    @Test
    fun a_wizard_saved_under_another_one_closes_alone() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        suspend fun job(name: String) = db.jobs().insert(
            JobEntity(name = name, localStorageId = phone, localPath = "/$name", remoteStorageId = nas, remotePath = "/$name", method = "SendOnly"),
        )
        val photos = job("Photos")
        val music = job("Musique")
        val vm = MainViewModel(app)
        suspend fun until(done: suspend () -> Boolean) = withTimeout(5_000) {
            while (!done()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
        }
        until { vm.repository.job(music) != null }
        vm.nav.open(Screen.Job(photos))
        vm.editJob(photos, step = 1)
        vm.updateDraft { it.copy(name = "Vacances") }
        vm.saveDraft()
        vm.openRun(music)
        vm.editJob(music, step = 1)
        vm.updateDraft { it.copy(name = "Disques") }
        until { !vm.savingDraft.value }
        assertEquals("Vacances", db.jobs().get(photos)!!.name)
        assertEquals(listOf(Screen.Job(photos), Screen.Job(music), Screen.Nouveau1(music)), vm.nav.state.value.stack)
        assertEquals("sa saisie est intacte", "Disques", vm.draft.value.name)
        assertEquals("Musique", vm.draftBaseline.name)
        db.close()
    }

    @Test
    fun a_password_refused_after_the_page_was_left_is_still_said() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        val vm = MainViewModel(app)
        val form = StorageForm.new(StorageType.FTP, "nas.local") { it.name }
        form.updateUser("moi")
        form.updatePassword("secret")
        vm.saveStorageForm(form, null) // sa page n'est pas dans la pile : quittée
        val said = async(Dispatchers.Default) { vm.messages.first() }
        withTimeout(5_000) { while (!said.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        assertEquals(R.string.cfg_add_password_not_saved, said.await())
        app.container.database.close()
    }
}
