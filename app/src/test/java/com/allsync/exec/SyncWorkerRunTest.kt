package com.allsync.exec

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.work.Configuration
import androidx.work.ForegroundInfo
import androidx.work.ForegroundUpdater
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import androidx.concurrent.futures.CallbackToFutureAdapter
import com.allsync.AllSyncApplication
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.di.AppContainer
import com.allsync.di.DefaultAppContainer
import com.allsync.notify.SyncNotifications
import com.allsync.sync.RunControl
import com.allsync.sync.RunState
import com.allsync.sync.SyncEngine
import com.allsync.sync.SyncListener
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncPlan
import com.allsync.sync.SyncProgress
import com.allsync.sync.SyncRequest
import com.google.common.util.concurrent.ListenableFuture
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

/** Une synchro automatique de bout en bout dans son worker, avec un moteur factice : notification, nouveaux essais. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = SyncWorkerRunTest.TestApp::class)
class SyncWorkerRunTest {
    class TestApp : AllSyncApplication() {
        lateinit var fake: SyncEngine
        override val container: AppContainer by lazy {
            object : DefaultAppContainer(this@TestApp, appScope) {
                override val engine: SyncEngine get() = fake
            }
        }
    }

    private lateinit var app: TestApp
    private var jobId = 0L
    private val runs = mutableListOf<RunTrigger>()
    private var outcome: suspend (RunControl, SyncListener) -> SyncOutcome = { _, _ -> SyncOutcome(1, jobId, RunState.Success) }
    private val db get() = app.container.database

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication() as TestApp
        app.fake = object : SyncEngine {
            override suspend fun analyze(jobId: Long, listener: SyncListener): SyncPlan = error("inutile")
            override suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener): SyncOutcome {
                runs += request.trigger
                return outcome(control, listener)
            }
        }
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        jobId = db.jobs().insert(
            JobEntity(
                name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas,
                remotePath = "/Copie", method = "SendOnly", onNewFile = true, scheduled = false,
            ),
        )
    }

    @After
    fun tearDown() {
        SyncWorker.foregroundAfterMs = 120_000L
        db.close()
    }

    /** WorkManager qui accorde le premier plan (et affiche la notification), ou le refuse comme Android 12+. */
    private class Foreground(val granted: Boolean) : ForegroundUpdater {
        @Volatile var asked = 0
        override fun setForegroundAsync(context: Context, id: UUID, info: ForegroundInfo): ListenableFuture<Void> {
            asked++
            return CallbackToFutureAdapter.getFuture { c ->
                if (granted) {
                    SyncNotifications.notify(context, info.notificationId, info.notification)
                    c.set(null)
                } else {
                    c.setException(IllegalStateException("startForeground refusé"))
                }
                "premier plan"
            }
        }
    }

    private fun worker(trigger: RunTrigger, slot: Int = 0, attempt: Int = 0, fresh: Boolean = false, manual: Boolean = false, fg: Foreground = Foreground(true)) =
        TestListenableWorkerBuilder<SyncWorker>(app)
            .setInputData(SyncWorker.input(jobId, trigger, slot, fresh, manual))
            .setRunAttemptCount(attempt)
            .setForegroundUpdater(fg)
            .build()

    private fun infos(name: String) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(name).get()
    private val nm get() = app.getSystemService(NotificationManager::class.java)
    private fun shown(): Notification? = shadowOf(nm).getNotification(SyncNotifications.progressId(jobId))
    private suspend fun waitUntil(check: () -> Boolean) = withTimeout(5_000) { while (!check()) delay(10) }

    private fun progress(files: Int) = SyncProgress(1, jobId, 0, SyncPhase.Transferring, totalFiles = files, doneFiles = 1)

    private suspend fun failedRun(retryAt: Long? = null): Long {
        val id = db.runs().insert(
            RunEntity(jobId = jobId, trigger = "NewFile", state = "Failed", startedAt = 1, endedAt = 2, retryAt = retryAt, failureKind = "StorageUnreachable"),
        )
        db.jobs().setLastRun(jobId, id, 2, null)
        return id
    }

    // ---- Notification ----------------------------------------------------------------------------------------------

    @Test
    fun a_refused_foreground_leaves_no_notification_behind() = runBlocking {
        val end = CompletableDeferred<Unit>()
        outcome = { _, l ->
            l.onProgress(progress(300))
            end.await()
            l.onProgress(progress(300))
            SyncOutcome(1, jobId, RunState.Success)
        }
        val fg = Foreground(granted = false)
        val work = async(Dispatchers.Default) { worker(RunTrigger.Scheduled, fg = fg).doWork() }
        waitUntil { fg.asked == 1 }
        delay(100)
        end.complete(Unit)
        assertEquals(Result.success(), work.await())
        assertEquals(null, shown())
    }

    @Test
    fun pausing_offers_resume_at_once_and_the_notification_goes_at_the_end() = runBlocking {
        val end = CompletableDeferred<Unit>()
        outcome = { _, l -> l.onProgress(progress(300)); end.await(); SyncOutcome(1, jobId, RunState.Success) }
        val work = async(Dispatchers.Default) { worker(RunTrigger.Scheduled).doWork() }
        fun actions() = shown()?.actions.orEmpty().map { it.title.toString() }
        waitUntil { "Pause" in actions() }
        delay(100)
        app.container.launcher.pause(jobId)
        waitUntil { "Reprendre" in actions() }
        app.container.launcher.resume(jobId)
        waitUntil { "Pause" in actions() }
        end.complete(Unit)
        work.await()
        assertEquals(null, shown())
    }

    @Test
    fun a_long_scan_takes_the_foreground_without_waiting_for_the_plan() = runBlocking {
        SyncWorker.foregroundAfterMs = 100
        val end = CompletableDeferred<Unit>()
        outcome = { _, _ -> end.await(); SyncOutcome(1, jobId, RunState.Success) }
        val fg = Foreground(granted = true)
        val work = async(Dispatchers.Default) { worker(RunTrigger.Scheduled, fg = fg).doWork() }
        waitUntil { fg.asked == 1 }
        end.complete(Unit)
        work.await()
        assertEquals(null, shown())
    }

    // ---- Nouveaux essais -------------------------------------------------------------------------------------------

    @Test
    fun a_failed_new_file_sync_is_retried_without_waiting_for_another_media() = runBlocking {
        val run = failedRun()
        outcome = { _, _ -> SyncOutcome(run, jobId, RunState.Failed, RunFailure.StorageUnreachable(2)) }
        assertEquals(Result.success(), worker(RunTrigger.NewFile).doWork())
        val retry = infos(WorkSyncScheduler.retryName(jobId)).single()
        assertEquals(WorkInfo.State.ENQUEUED, retry.state)
        assertTrue(!retry.constraints.hasContentUriTriggers())
        assertTrue(db.runs().get(run)!!.retryAt != null)
        // Le nouvel essai lui-même réessaie, 3 fois au plus.
        assertEquals(Result.retry(), worker(RunTrigger.NewFile, SyncWorker.RETRY_SLOT, attempt = 2).doWork())
        assertEquals(Result.success(), worker(RunTrigger.NewFile, SyncWorker.RETRY_SLOT, attempt = 3).doWork())
    }

    @Test
    fun a_resume_with_nothing_left_to_resume_starts_nothing() = runBlocking {
        db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Cancelled", startedAt = 1, endedAt = 2))
        assertEquals(Result.success(), worker(RunTrigger.Resume, attempt = 1).doWork())
        assertEquals(0, runs.size)
        // Jamais commencée (l'exécutant a été arrêté avant) : elle part.
        worker(RunTrigger.Resume, fresh = true).doWork()
        assertEquals(1, runs.size)
        // Interrompue : elle reprend.
        db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Interrupted", startedAt = 3))
        worker(RunTrigger.Resume).doWork()
        assertEquals(2, runs.size)
    }

    @Test
    fun a_manual_sync_resumes_with_background_sync_off_and_the_job_paused() = runBlocking {
        app.container.settings.setBackgroundSync(false)
        db.jobs().setEnabled(jobId, false)
        try {
            // Jamais commencée, automatique : non ; manuelle : oui, et elle reste manuelle.
            worker(RunTrigger.Resume, fresh = true).doWork()
            assertEquals(0, runs.size)
            worker(RunTrigger.Resume, fresh = true, manual = true).doWork()
            assertEquals(listOf(RunTrigger.Manual), runs)
            val id = db.runs().insert(RunEntity(jobId = jobId, trigger = "Scheduled", state = "Interrupted", startedAt = System.currentTimeMillis()))
            worker(RunTrigger.Resume).doWork()
            assertEquals(1, runs.size)
            db.runs().upsert(db.runs().get(id)!!.copy(trigger = "Manual"))
            worker(RunTrigger.Resume).doWork()
            assertEquals(2, runs.size)
        } finally {
            app.container.settings.setBackgroundSync(true)
        }
    }

    @Test
    fun a_resume_left_waiting_too_long_does_not_start_on_a_paused_job() = runBlocking {
        val old = System.currentTimeMillis() - 25 * 3_600_000L
        val id = db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Interrupted", startedAt = old))
        db.jobs().setEnabled(jobId, false)
        // Travail planifié par la v0.4 : ni « manuelle », ni date de la demande.
        fun waiting(vararg input: Pair<String, Any>) = TestListenableWorkerBuilder<SyncWorker>(app)
            .setInputData(workDataOf(SyncWorker.KEY_JOB_ID to jobId, SyncWorker.KEY_TRIGGER to "Resume", *input)).build()
        waiting().doWork()
        assertEquals("Failed", db.runs().get(id)!!.state)
        // Demandée il y a plus d'un jour et jamais commencée.
        waiting(SyncWorker.KEY_FRESH to true, SyncWorker.KEY_MANUAL to true, SyncWorker.KEY_AT to old).doWork()
        assertEquals(0, runs.size)

        // Job actif : une vieille exécution repart, comme avant.
        db.jobs().setEnabled(jobId, true)
        db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Interrupted", startedAt = old))
        waiting().doWork()
        assertEquals(1, runs.size)
    }

    @Test
    fun the_retry_of_a_failed_resume_still_runs() = runBlocking {
        failedRun(retryAt = 5)
        worker(RunTrigger.Resume, attempt = 1).doWork()
        assertEquals(1, runs.size)
    }

    // ---- Notifications d'un processus mort ---------------------------------------------------------------------------

    @Test
    fun a_dead_process_leaves_no_progress_notification() {
        val n = SyncNotifications.preparing(app, "Photos", jobId)
        nm.notify(SyncNotifications.progressId(1), n)
        nm.notify(SyncNotifications.progressId(2), n)
        nm.notify(SyncNotifications.resultId(1), n)
        SyncNotifications.clearStaleProgress(app) { it == 2L }
        assertEquals(
            setOf(SyncNotifications.progressId(2), SyncNotifications.resultId(1)),
            nm.activeNotifications.map { it.id }.toSet(),
        )
    }
}
