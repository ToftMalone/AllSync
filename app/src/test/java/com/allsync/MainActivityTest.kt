package com.allsync

import android.content.Intent
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.nav.Screen
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowEnvironment

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class MainActivityTest {
    @Test
    fun a_notification_opens_its_job_once_not_again_from_recent_apps() = runBlocking {
        ShadowEnvironment.addExternalDir("emulated/0")
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val job = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/", method = "SendOnly", scheduled = false),
        )

        /** L'app créée par la notification du job ([flags] ajoutés par Android) ; les pages qu'elle a ouvertes. */
        suspend fun opened(flags: Int): List<Screen> {
            val intent = Intent(app, MainActivity::class.java).setAction("com.allsync.action.OPEN_RUN")
                .putExtra("com.allsync.extra.JOB_ID", job).addFlags(flags)
            val vm = ViewModelProvider(Robolectric.buildActivity(MainActivity::class.java, intent).create().get())[MainViewModel::class.java]
            withTimeout(5_000) {
                while (vm.repository.job(job) == null) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
            }
            repeat(20) { shadowOf(Looper.getMainLooper()).idle(); delay(10) }
            return vm.nav.state.value.stack
        }
        assertEquals(listOf(Screen.Job(job)), opened(0))
        assertEquals(emptyList<Screen>(), opened(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        // Appui long sur la tuile « Synchro auto ».
        val tile = Intent(app, MainActivity::class.java).setAction("android.service.quicksettings.action.QS_TILE_PREFERENCES")
        val vm = ViewModelProvider(Robolectric.buildActivity(MainActivity::class.java, tile).create().get())[MainViewModel::class.java]
        assertEquals(listOf<Screen>(Screen.Reglages), vm.nav.state.value.stack)
        db.close()
    }
}
