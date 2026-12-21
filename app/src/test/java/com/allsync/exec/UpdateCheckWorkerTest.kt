package com.allsync.exec

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.AllSyncApplication
import com.allsync.notify.UpdateNotifier
import com.allsync.update.AppUpdater
import com.allsync.update.UpdateInfo
import com.allsync.update.UpdateState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Le contrôle de mise à jour en arrière-plan : une notification par version, jamais d'erreur affichée hors ligne. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class UpdateCheckWorkerTest {
    private lateinit var app: AllSyncApplication
    private lateinit var nm: NotificationManager

    /** Un AppUpdater dont la vérification pose l'état voulu, comme GitHubAppUpdater après sa requête. */
    private class FakeUpdater(var next: UpdateState) : AppUpdater {
        private val flow = MutableStateFlow<UpdateState>(UpdateState.Idle)
        override val state: StateFlow<UpdateState> = flow
        var checks = 0
        override suspend fun check() { checks++; flow.value = next }
        override suspend fun download(info: UpdateInfo) {}
        override suspend fun install(info: UpdateInfo) {}
        override fun forgetFailedCheck() {
            val s = flow.value
            if (s is UpdateState.Failed && s.info == null) flow.value = UpdateState.Idle
        }
    }

    private fun info(tag: String) = UpdateInfo(tag.removePrefix("v"), tag, "Notes", "https://x/a.apk", 1L, null)

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication() as AllSyncApplication
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("updates", Context.MODE_PRIVATE).edit().clear().commit()
        nm = app.getSystemService(NotificationManager::class.java)
        nm.cancelAll()
    }

    private fun posted() = shadowOf(nm).allNotifications

    @Test
    fun a_newer_version_is_notified_once_then_again_only_for_the_next_version() = runBlocking {
        val updater = FakeUpdater(UpdateState.Available(info("v0.4")))
        UpdateCheckWorker.checkAndNotify(app, updater)
        val n = posted().single()
        assertEquals("Version 0.4 disponible", n.extras.getString(android.app.Notification.EXTRA_TITLE))
        assertEquals("app_updates", n.channelId)
        assertTrue(n.flags and android.app.Notification.FLAG_AUTO_CANCEL != 0)

        // Le contrôle suivant retrouve la même version : pas de seconde notification (même si l'utilisateur a balayé la première).
        nm.cancelAll()
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertTrue(posted().isEmpty())

        // Une version plus récente est annoncée à son tour.
        updater.next = UpdateState.Available(info("v0.5"))
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertEquals("Version 0.5 disponible", posted().single().extras.getString(android.app.Notification.EXTRA_TITLE))
    }

    @Test
    fun up_to_date_removes_a_stale_notification_and_offline_stays_silent() = runBlocking {
        val updater = FakeUpdater(UpdateState.Available(info("v0.4")))
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertEquals(1, posted().size)

        // Hors ligne : ni message ni retrait de la notification, le contrôle suivant réessaie.
        updater.next = UpdateState.Failed("Réseau indisponible")
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertEquals(1, posted().size)
        assertEquals(UpdateState.Idle, updater.state.value)

        // L'app a été mise à jour : plus rien à annoncer.
        updater.next = UpdateState.UpToDate(0L)
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertTrue(posted().isEmpty())
    }

    @Test
    fun without_the_notification_permission_nothing_is_posted_and_the_version_is_retried_later() = runBlocking {
        shadowOf(nm).setNotificationsEnabled(false)
        val updater = FakeUpdater(UpdateState.Available(info("v0.4")))
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertTrue(posted().isEmpty())

        shadowOf(nm).setNotificationsEnabled(true)
        UpdateCheckWorker.checkAndNotify(app, updater)
        assertEquals(1, posted().size)
    }

    @Test
    fun the_check_is_scheduled_every_5_hours_with_network_and_kept_on_a_second_call() {
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        UpdateCheckWorker.schedule(app)
        UpdateCheckWorker.schedule(app)
        val infos = WorkManager.getInstance(app).getWorkInfosForUniqueWork(UpdateCheckWorker.UNIQUE_NAME).get()
        val info = infos.single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        assertEquals(5L * 3_600_000, info.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(androidx.work.NetworkType.CONNECTED, info.constraints.requiredNetworkType)
        assertEquals(UpdateNotifier.ACTION_OPEN_UPDATE, "com.allsync.action.OPEN_UPDATE")
    }
}
