package com.allsync.exec

import android.os.Looper
import android.service.quicksettings.Tile
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.AllSyncApplication
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** La tuile « Synchro auto » et l'interrupteur des Réglages disent toujours la même chose. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class QuickTileServiceTest {
    @Test
    fun the_tile_and_the_setting_always_agree() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        val job = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/", method = "SendOnly"),
        )
        app.container.settings.setBackgroundSync(true)
        fun planned() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(WorkSyncScheduler.periodicName(job)).get().count { !it.state.isFinished }

        val service = Robolectric.buildService(QuickTileService::class.java).create().get()
        suspend fun until(what: String, check: suspend () -> Boolean) = try {
            withTimeout(5_000) { while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) { throw AssertionError(what, e) }
        fun shows(on: Boolean) = service.qsTile.state == (if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE) &&
            service.qsTile.subtitle == (if (on) "Activée" else "Désactivée") && service.qsTile.label == "Synchro auto"
        suspend fun setting() = app.container.settings.settings.first().backgroundSync

        assertFalse(QuickTile.isAdded(app))
        service.onStartListening()
        assertTrue(QuickTile.isAdded(app))
        until("allumée") { shows(true) }

        service.onClick()
        until("coupée") { shows(false) && !setting() && planned() == 0 }
        service.onClick()
        until("rallumée") { shows(true) && setting() && planned() == 1 }
        // Changé dans l'app pendant que le volet est ouvert.
        app.container.settings.setBackgroundSync(false)
        until("suit l'app") { shows(false) }
        // Deux appuis rapprochés s'annulent.
        service.onClick()
        service.onClick()
        delay(300)
        until("inchangée") { shows(false) && !setting() }
        // Volet refermé puis rouvert : relue.
        service.onStopListening()
        app.container.settings.setBackgroundSync(true)
        service.onStartListening()
        until("relue") { shows(true) }
        service.onTileRemoved()
        assertFalse(QuickTile.isAdded(app))
        assertEquals(1, db.jobs().all().size)
        service.onStopListening() // le onDestroy de Robolectric échoue pour une tuile
        db.close()
    }
}
