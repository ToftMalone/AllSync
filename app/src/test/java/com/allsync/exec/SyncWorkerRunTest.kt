package com.allsync.exec

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.MediaStore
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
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
    fun a_small_automatic_sync_is_shown_while_it_runs() = runBlocking {
        var end = CompletableDeferred<Unit>()
        outcome = { _, l -> l.onProgress(progress(3)); end.await(); SyncOutcome(1, jobId, RunState.Success) }
        val fg = Foreground(granted = true)
        for (trigger in listOf(RunTrigger.Scheduled, RunTrigger.NewFile)) {
            val work = async(Dispatchers.Default) { worker(trigger, fg = fg).doWork() }
            waitUntil { shown() != null }
            with(shown()!!) {
                assertEquals("Photos", extras.getString(Notification.EXTRA_TITLE))
                assertEquals(SyncNotifications.CHANNEL_PROGRESS, channelId)
                assertEquals(listOf("Pause", "Arrêter"), actions.map { it.title.toString() })
                assertTrue(timeoutAfter > 10 * 60_000L) // processus tué : elle ne reste pas pour toujours
            }
            assertEquals(0, fg.asked)
            end.complete(Unit)
            work.await()
            assertEquals(null, shown())
            end = CompletableDeferred()
        }
    }

    /** Le job tourne déjà dans un autre exécutant : sa notification, au même identifiant, n'est ni remplacée ni retirée. */
    @Test
    fun a_worker_that_finds_the_job_running_leaves_its_notification_alone() = runBlocking {
        val end = CompletableDeferred<Unit>()
        outcome = { _, l -> l.onProgress(progress(3)); end.await(); SyncOutcome(1, jobId, RunState.Success) }
        val first = async(Dispatchers.Default) { worker(RunTrigger.Scheduled).doWork() }
        waitUntil { shown() != null }
        worker(RunTrigger.Scheduled).doWork()
        assertEquals(1, runs.size)
        assertTrue(shown() != null)
        end.complete(Unit)
        first.await()
        assertEquals(null, shown())
    }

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
        assertTrue(shown() != null) // refusé : visible quand même pendant la synchro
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

    /** Le passage en cours n'est pas coupé par un changement de réglage, mais ce qui le suit doit le respecter. */
    @Test
    fun the_retry_follows_the_constraints_changed_during_the_run() = runBlocking {
        val run = failedRun()
        fun charging() = infos(WorkSyncScheduler.retryName(jobId)).map { it.constraints.requiresCharging() }
        outcome = { _, _ ->
            db.jobs().upsert(db.jobs().get(jobId)!!.copy(chargingOnly = true))
            SyncOutcome(run, jobId, RunState.Failed, RunFailure.StorageUnreachable(2))
        }
        worker(RunTrigger.NewFile).doWork()
        assertEquals(listOf(true), charging())
        WorkManager.getInstance(app).cancelAllWork()
        // « À chaque nouvelle photo » retiré pendant le passage : rien ne le suit.
        outcome = { _, _ ->
            db.jobs().upsert(db.jobs().get(jobId)!!.copy(onNewFile = false))
            SyncOutcome(run, jobId, RunState.Failed, RunFailure.StorageUnreachable(2))
        }
        worker(RunTrigger.NewFile).doWork()
        assertTrue(infos(WorkSyncScheduler.retryName(jobId)).all { it.state.isFinished })
    }

    /** Un MediaStore où seul le média n° 1 (DCIM) existe encore ; le n° 3 donne une erreur. */
    class Medias : ContentProvider() {
        override fun onCreate() = true
        override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, sort: String?): Cursor {
            if (uri.lastPathSegment == "3") error("panne")
            return MatrixCursor(arrayOf(MediaStore.MediaColumns.RELATIVE_PATH)).apply {
                when (uri.lastPathSegment) {
                    "1" -> addRow(arrayOf("DCIM/Camera/"))
                    "2" -> addRow(arrayOf("Pictures/WhatsApp/"))
                }
            }
        }
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?) = 0
    }

    @Test
    fun a_deleted_media_only_starts_a_method_that_carries_deletions() = runBlocking {
        Robolectric.buildContentProvider(Medias::class.java).create(MediaStore.AUTHORITY)
        val files = MediaStore.Files.getContentUri("external")
        suspend fun starts(method: String, vararg uris: Uri): Boolean {
            db.jobs().upsert(db.jobs().get(jobId)!!.copy(method = method))
            runs.clear()
            TestListenableWorkerBuilder<SyncWorker>(app)
                .setInputData(SyncWorker.input(jobId, RunTrigger.NewFile)).setTriggeredContentUris(uris.toList())
                .build().doWork()
            return runs.isNotEmpty()
        }
        fun media(id: Long) = ContentUris.withAppendedId(files, id)
        val gone = media(99)
        assertFalse(starts("SendOnly", gone))
        assertFalse(starts("SendThenDelete", gone, media(2))) // sa propre suppression, et une photo d'ailleurs
        assertTrue(starts("SendMirror", gone))
        assertTrue(starts("TwoWay", gone))
        assertTrue(starts("SendOnly", gone, media(1)))
        // Rien de sûr : erreur du MediaStore, collection entière, aucun détail.
        assertTrue(starts("SendOnly", media(3)))
        assertTrue(starts("SendOnly", files))
        assertTrue(starts("SendOnly"))
        // L'autre créneau est armé dans tous les cas : une photo finie d'écrire ensuite est vue.
        assertEquals(WorkInfo.State.ENQUEUED, infos(WorkSyncScheduler.newFileName(jobId, 1)).single().state)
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
    fun a_fixed_storage_starts_nothing_once_another_sync_has_succeeded() = runBlocking {
        failedRun()
        worker(RunTrigger.Retry).doWork()
        assertEquals(listOf(RunTrigger.Retry), runs)
        val ok = db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Success", startedAt = 3, endedAt = 4))
        db.jobs().setLastRun(jobId, ok, 4, 4)
        worker(RunTrigger.Retry).doWork()
        assertEquals(1, runs.size)
    }

    @Test
    fun nothing_automatic_starts_a_sync_the_user_paused() = runBlocking {
        val registry = app.container.registry
        registry.tryStart(jobId)
        registry.pause(jobId)
        registry.finish(jobId, null) // coupée par le système
        val old = System.currentTimeMillis() - 48 * 3_600_000L
        val id = db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Interrupted", startedAt = old))
        for (trigger in listOf(RunTrigger.Scheduled, RunTrigger.NewFile, RunTrigger.Resume)) {
            assertEquals(Result.success(), worker(trigger).doWork())
        }
        worker(RunTrigger.NewFile, SyncWorker.CATCH_UP_SLOT).doWork()
        worker(RunTrigger.Resume, fresh = true, manual = true).doWork()
        // Job désactivé : l'exécution, même vieille de plus de 24 h, attend « Reprendre » au lieu d'être fermée.
        db.jobs().setEnabled(jobId, false)
        worker(RunTrigger.Resume, manual = true).doWork()
        assertEquals(0, runs.size)
        assertEquals("Interrupted", db.runs().get(id)!!.state)
        db.jobs().setEnabled(jobId, true)
        registry.letGo(jobId)
        worker(RunTrigger.Resume).doWork()
        assertEquals(1, runs.size)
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

    // ---- Chaque jour à une heure précise ---------------------------------------------------------------------------

    @Test
    fun the_daily_sync_runs_after_a_manual_one_but_only_once_for_its_slot() = runBlocking {
        db.jobs().upsert(db.jobs().get(jobId)!!.copy(scheduled = true, dailyAt = 180))
        val slot = System.currentTimeMillis() - 60_000
        fun daily() = TestListenableWorkerBuilder<SyncWorker>(app)
            .setInputData(SyncWorker.input(jobId, RunTrigger.Scheduled, at = slot)).build()
        suspend fun last(trigger: String, state: String, startedAt: Long) {
            val id = db.runs().insert(RunEntity(jobId = jobId, trigger = trigger, state = state, startedAt = startedAt, endedAt = startedAt + 1))
            db.jobs().setLastRun(jobId, id, startedAt + 1, null)
        }
        last("Manual", "Success", slot + 10) // lancée à la main juste avant que la synchro du jour ne parte
        daily().doWork()
        assertEquals(1, runs.size)
        last("Scheduled", "Failed", slot + 20) // un échec n'est pas un passage fait
        daily().doWork()
        assertEquals(2, runs.size)
        last("Scheduled", "Success", slot - 86_400_000) // celle d'hier
        daily().doWork()
        assertEquals(3, runs.size)
        last("Scheduled", "Success", slot + 30) // coupée par Android, puis finie par une reprise
        daily().doWork()
        assertEquals(3, runs.size)
    }

    @Test
    fun a_daily_sync_still_waiting_at_the_next_slot_runs_for_it() = runBlocking {
        db.jobs().upsert(db.jobs().get(jobId)!!.copy(scheduled = true, dailyAt = 180, onNewFile = false, chargingOnly = true))
        val scheduler = app.container.scheduler as WorkSyncScheduler
        val slots = DailySlots(app)
        val today = System.currentTimeMillis() - 3_600_000L
        val yesterday = today - 86_400_000L
        // Hier : la synchro attend la charge ; une reprise a fini entre-temps celle qui avait commencé à l'heure.
        slots.put(jobId, DailySlot(180, next = yesterday))
        scheduler.rescheduleDaily(jobId)
        val waiting = infos(WorkSyncScheduler.dailyName(jobId)).single()
        val run = db.runs().insert(
            RunEntity(jobId = jobId, trigger = "Scheduled", state = "Success", startedAt = yesterday, endedAt = yesterday + 1),
        )
        db.jobs().setLastRun(jobId, run, yesterday + 1, null)
        // Aujourd'hui : l'heure arrive, le même travail attend toujours.
        slots.put(jobId, slots.get(jobId)!!.copy(next = today))
        scheduler.rescheduleDaily(jobId)
        assertEquals(waiting.id, infos(WorkSyncScheduler.dailyName(jobId)).single().id)

        WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(waiting.id)
        waitUntil { infos(WorkSyncScheduler.dailyName(jobId)).single().state.isFinished }
        assertEquals(listOf(RunTrigger.Scheduled), runs)
    }

    @Test
    fun the_daily_sync_waits_for_a_running_one_instead_of_being_lost() = runBlocking {
        db.jobs().upsert(db.jobs().get(jobId)!!.copy(scheduled = true, dailyAt = 180))
        val end = CompletableDeferred<Unit>()
        outcome = { _, _ -> end.await(); SyncOutcome(1, jobId, RunState.Success) }
        val manual = async(Dispatchers.Default) { app.container.runner.run(jobId, RunTrigger.Manual, null) {} }
        waitUntil { app.container.registry.isRunning(jobId) }
        assertEquals(Result.retry(), worker(RunTrigger.Scheduled).doWork())
        end.complete(Unit)
        manual.await()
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
