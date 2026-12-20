package com.allsync

import android.os.Looper
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.Endpoint
import com.allsync.data.model.SyncMethod
import com.allsync.nav.Screen
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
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
        db.close()
    }
}
