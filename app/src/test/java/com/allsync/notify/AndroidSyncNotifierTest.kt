package com.allsync.notify

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import com.allsync.data.AppSettings
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.RunFailure
import com.allsync.sync.RunState
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncProgress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AndroidSyncNotifierTest {
    private lateinit var app: Application
    private lateinit var db: AllSyncDatabase
    private val settings = MutableStateFlow(AppSettings())
    private var jobId = 0L

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        db = AllSyncDatabase.inMemory(app)
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        jobId = db.jobs().insert(
            JobEntity(
                name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas,
                remotePath = "/Photos", method = "SendOnly", notifyWhen = NotifyWhen.OnError.name,
            ),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    private val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    private suspend fun run(state: RunState, sent: Int = 0, errors: Int = 0): Long =
        db.runs().insert(
            RunEntity(jobId = jobId, trigger = "Manual", state = state.name, startedAt = 1, endedAt = 2, sent = sent, errors = errors),
        )

    @Test
    fun partial_run_is_notified_on_the_issues_channel() = runBlocking {
        val runId = run(RunState.Partial, sent = 10, errors = 12)
        AndroidSyncNotifier(app, db, settings).onFinished(SyncOutcome(runId, jobId, RunState.Partial))
        val all = nm.allNotifications
        assertEquals(1, all.size)
        val n = all.single()
        assertEquals(SyncNotifications.CHANNEL_ISSUES, n.channelId)
        assertTrue(n.extras.getString(Notification.EXTRA_TITLE)!!.startsWith("Photos"))
        assertEquals("12 fichiers non copiés", n.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun success_is_silent_unless_always() = runBlocking {
        val runId = run(RunState.Success, sent = 3)
        AndroidSyncNotifier(app, db, settings).onFinished(SyncOutcome(runId, jobId, RunState.Success))
        assertEquals(0, nm.allNotifications.size)
        db.jobs().upsert(db.jobs().get(jobId)!!.copy(notifyWhen = NotifyWhen.Always.name))
        AndroidSyncNotifier(app, db, settings).onFinished(SyncOutcome(runId, jobId, RunState.Success))
        val n = nm.allNotifications.single()
        assertEquals(SyncNotifications.CHANNEL_RESULTS, n.channelId)
        assertEquals("3 fichiers envoyés", n.extras.getString(Notification.EXTRA_TEXT))
    }

    @Test
    fun a_run_that_only_deleted_files_says_so() = runBlocking {
        db.jobs().upsert(db.jobs().get(jobId)!!.copy(notifyWhen = NotifyWhen.Always.name))
        suspend fun text(run: RunEntity): String {
            val id = db.runs().insert(run)
            AndroidSyncNotifier(app, db, settings).onFinished(SyncOutcome(id, jobId, RunState.Success))
            return nm.allNotifications.single().extras.getString(Notification.EXTRA_TEXT)!!
        }
        val base = RunEntity(jobId = jobId, trigger = "Manual", state = "Success", startedAt = 1, endedAt = 2)
        assertEquals("80 fichiers supprimés", text(base.copy(deleted = 80)))
        assertEquals("3 envoyés, 2 reçus, 1 supprimé", text(base.copy(sent = 3, received = 2, deleted = 1)))
        // « Envoyer puis supprimer » : les fichiers envoyés ne sont pas comptés deux fois.
        assertEquals("3 fichiers envoyés", text(base.copy(sent = 3, moved = 3)))
        // Des renommages seuls : pas « déjà à jour ».
        assertEquals("3 fichiers renommés", text(base.copy(renamed = 3)))
        assertEquals("3 envoyés, 1 renommé, 2 supprimés", text(base.copy(sent = 3, renamed = 1, deleted = 2)))
        assertEquals("Tout était déjà à jour", text(base))
    }

    @Test
    fun issues_setting_off_silences_errors() = runBlocking {
        settings.value = AppSettings(notifyIssues = false)
        val runId = run(RunState.Failed)
        AndroidSyncNotifier(app, db, settings).onFinished(
            SyncOutcome(runId, jobId, RunState.Failed, RunFailure.StorageUnreachable(2)),
        )
        assertEquals(0, nm.allNotifications.size)
    }

    @Test
    fun failure_text_never_shows_a_server_address() = runBlocking {
        val runId = run(RunState.Failed)
        AndroidSyncNotifier(app, db, settings).onFinished(
            SyncOutcome(runId, jobId, RunState.Failed, RunFailure.StorageUnreachable(2)),
        )
        val text = nm.allNotifications.single().extras.getString(Notification.EXTRA_TEXT)!!
        assertEquals("Stockage injoignable, nouvel essai plus tard", text)
    }

    @Test
    fun progress_notification_matches_en_cours() {
        val p = SyncProgress(
            runId = 1, jobId = jobId, startedAt = 0, phase = SyncPhase.Transferring, totalFiles = 100, doneFiles = 62,
            totalBytes = 10_000_000_000, doneBytes = 6_200_000_000, bytesPerSecond = 12_400_000,
        )
        val n = SyncNotifications.progress(app, "Photos", p, paused = false)
        assertEquals("Photos", n.extras.getString(Notification.EXTRA_TITLE))
        val text = n.extras.getString(Notification.EXTRA_TEXT)!!
        assertEquals("62\u00A0%\u00A0·\u00A012,4\u00A0Mo/s\u00A0·\u00A06\u00A0min restantes", text)
        assertEquals(listOf("Pause", "Arrêter"), n.actions.map { it.title.toString() })
        val paused = SyncNotifications.progress(app, "Photos", p, paused = true)
        assertEquals("En pause · 62\u00A0%", paused.extras.getString(Notification.EXTRA_TEXT))
        assertEquals(listOf("Reprendre", "Arrêter"), paused.actions.map { it.title.toString() })
    }

    @Test
    fun remaining_time_texts() {
        assertEquals("moins d’une minute", ProgressText.remaining(app, 30))
        assertEquals("3\u00A0min restantes", ProgressText.remaining(app, 170))
        assertEquals("2\u00A0h restantes", ProgressText.remaining(app, 2 * 3600))
    }
}
