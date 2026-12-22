package com.allsync.exec

import com.allsync.data.model.RunTrigger
import android.app.Application
import android.net.NetworkCapabilities
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.data.AppSettings
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.db.toModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkSyncSchedulerTest {
    private lateinit var app: Application
    private lateinit var db: AllSyncDatabase
    private lateinit var wm: WorkManager
    private val settings = MutableStateFlow(AppSettings())
    private val now = 1_800_000_000_000L
    private lateinit var scheduler: WorkSyncScheduler
    private var phone = 0L
    private var nas = 0L

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(
            app, Configuration.Builder().setExecutor(SynchronousExecutor()).build(),
        )
        wm = WorkManager.getInstance(app)
        db = AllSyncDatabase.inMemory(app)
        phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        scheduler = WorkSyncScheduler(app, db, settings) { now }
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun insertJob(
        enabled: Boolean = true,
        scheduled: Boolean = true,
        onNewFile: Boolean = false,
        wifiOnly: Boolean = true,
        method: String = "SendOnly",
        interval: Long = 60,
    ): Long = db.jobs().insert(
        JobEntity(
            name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas,
            remotePath = "/Photos", method = method, enabled = enabled, scheduled = scheduled,
            intervalMinutes = interval, onNewFile = onNewFile, wifiOnly = wifiOnly,
        ),
    )

    private fun infos(name: String): List<WorkInfo> = wm.getWorkInfosForUniqueWork(name).get()

    @Test
    fun scheduled_job_gets_a_periodic_work_with_its_constraints_and_next_run() = runBlocking {
        val id = insertJob()
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val info = infos(WorkSyncScheduler.periodicName(id)).single()
        assertEquals(WorkInfo.State.ENQUEUED, info.state)
        // Le Wi-Fi exigé passe par la demande de réseau (le type reste NOT_REQUIRED à partir d'Android 9).
        assertTrue(info.constraints.requiredNetworkRequest!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertTrue(info.constraints.requiresBatteryNotLow())
        assertEquals(nextRunAt(now, null, 60), db.jobs().get(id)!!.nextRunAt)
    }

    @Test
    fun periodic_work_repeats_at_the_exact_custom_interval_and_follows_an_edit() = runBlocking {
        val id = insertJob(interval = 90)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val first = infos(WorkSyncScheduler.periodicName(id)).single()
        assertEquals(90 * 60_000L, first.periodicityInfo!!.repeatIntervalMillis)
        assertEquals(nextRunAt(now, null, 90), db.jobs().get(id)!!.nextRunAt)

        // Modifié en « Tous les 3 jours » : le même travail unique, mis à jour.
        db.jobs().upsert(db.jobs().get(id)!!.copy(intervalMinutes = 3 * 1440))
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val updated = infos(WorkSyncScheduler.periodicName(id)).single()
        assertEquals(first.id, updated.id)
        assertEquals(3 * 1440 * 60_000L, updated.periodicityInfo!!.repeatIntervalMillis)
    }

    @Test
    fun reopening_the_app_keeps_the_schedule_and_the_expected_time() = runBlocking {
        val id = insertJob(interval = 1440)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val first = infos(WorkSyncScheduler.periodicName(id)).single()
        val expected = db.jobs().get(id)!!.nextRunAt
        // Synchro manuelle, puis réouverture de l'app le lendemain : rien n'est reprogrammé.
        db.jobs().setLastRun(id, 1, now + 60_000, now + 60_000)
        WorkSyncScheduler(app, db, settings) { now + 12 * 3_600_000 }.rescheduleAll()
        val after = infos(WorkSyncScheduler.periodicName(id)).single()
        assertEquals(first.nextScheduleTimeMillis, after.nextScheduleTimeMillis)
        assertEquals(first.generation, after.generation)
        assertEquals(expected, db.jobs().get(id)!!.nextRunAt)
        // Intervalle changé : WorkManager reçoit la date affichée, telle quelle.
        db.jobs().upsert(db.jobs().get(id)!!.copy(intervalMinutes = 2880))
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        assertEquals(db.jobs().get(id)!!.nextRunAt, infos(WorkSyncScheduler.periodicName(id)).single().nextScheduleTimeMillis)
    }

    @Test
    fun a_new_file_sync_left_failed_is_retried_by_the_maintenance() = runBlocking {
        suspend fun failed(trigger: String, kind: String): Long {
            val id = insertJob(scheduled = false, onNewFile = true)
            val run = db.runs().insert(
                RunEntity(jobId = id, trigger = trigger, state = "Failed", startedAt = 1, endedAt = 2, failureKind = kind, failureStorageId = nas),
            )
            db.jobs().setLastRun(id, run, 2, null)
            return id
        }
        val photos = failed("NewFile", "StorageUnreachable")
        val refused = failed("NewFile", "AuthRejected")
        val manual = failed("Manual", "StorageUnreachable")
        scheduler.retryFailedNewFiles { false }
        val retry = infos(WorkSyncScheduler.retryName(photos)).single()
        assertEquals(WorkInfo.State.ENQUEUED, retry.state)
        assertFalse(retry.constraints.hasContentUriTriggers())
        assertTrue(infos(WorkSyncScheduler.retryName(refused)).isEmpty())
        assertTrue(infos(WorkSyncScheduler.retryName(manual)).isEmpty())
    }

    @Test
    fun automatic_syncs_do_not_require_internet_access() = runBlocking {
        val id = insertJob(onNewFile = true)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        db.runs().insert(RunEntity(jobId = id, trigger = "Manual", state = "Interrupted", startedAt = 1))
        scheduler.resumeUnfinished { false }
        for (name in listOf(WorkSyncScheduler.periodicName(id), WorkSyncScheduler.newFileName(id), WorkSyncScheduler.resumeName(id))) {
            val request = infos(name).single().constraints.requiredNetworkRequest
            assertNotNull(name, request)
            assertFalse(name, request!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
            assertFalse(name, request.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
            assertFalse(name, request.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        }
        val periodic = infos(WorkSyncScheduler.periodicName(id)).single().constraints.requiredNetworkRequest!!
        assertTrue(periodic.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) // « Seulement en Wi-Fi »
    }

    @Test
    fun disabled_job_or_background_off_cancels_everything() = runBlocking {
        val id = insertJob(onNewFile = true)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        assertEquals(WorkInfo.State.ENQUEUED, infos(WorkSyncScheduler.newFileName(id)).single().state)

        db.jobs().setEnabled(id, false)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        assertTrue(infos(WorkSyncScheduler.periodicName(id)).all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(infos(WorkSyncScheduler.newFileName(id)).all { it.state == WorkInfo.State.CANCELLED })
        assertNull(db.jobs().get(id)!!.nextRunAt)

        db.jobs().setEnabled(id, true)
        settings.value = AppSettings(backgroundSync = false)
        scheduler.rescheduleAll()
        assertTrue(infos(WorkSyncScheduler.periodicName(id)).all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun a_manual_sync_is_resumed_whatever_the_background_setting_and_the_pause() = runBlocking {
        settings.value = AppSettings(backgroundSync = false)
        suspend fun interrupted(trigger: String, state: String = "Interrupted", invalid: String? = null): Long {
            val id = insertJob(enabled = false)
            db.jobs().upsert(db.jobs().get(id)!!.copy(invalidReason = invalid))
            db.runs().insert(RunEntity(jobId = id, trigger = trigger, state = state, startedAt = 1))
            return id
        }
        suspend fun resumes(id: Long) = infos(WorkSyncScheduler.resumeName(id)).any { it.state == WorkInfo.State.ENQUEUED }
        val manual = interrupted("Manual")
        val scheduled = interrupted("Scheduled")
        val stopped = interrupted("Manual", state = "Cancelled")
        val invalid = interrupted("Manual", invalid = "BothOnPhone")
        scheduler.resumeUnfinished { false }
        assertTrue(resumes(manual))
        assertFalse(resumes(scheduled))
        assertFalse(resumes(stopped))
        assertFalse(resumes(invalid))
        // Demandées mais jamais commencées : seul ce qui les a lancées compte.
        val a = insertJob(enabled = false)
        scheduler.enqueueResume(a, fresh = true, trigger = RunTrigger.Manual)
        assertTrue(resumes(a))
        scheduler.enqueueResume(scheduled, fresh = true, trigger = RunTrigger.Scheduled)
        assertFalse(resumes(scheduled))
    }

    @Test
    fun new_file_trigger_only_for_a_method_that_sends_from_the_phone() = runBlocking {
        val remote = insertJob(scheduled = false, onNewFile = true, method = "ReceiveOnly")
        scheduler.schedule(db.jobs().get(remote)!!.toModel())
        assertTrue(infos(WorkSyncScheduler.newFileName(remote)).none { it.state == WorkInfo.State.ENQUEUED })

        val local = insertJob(scheduled = false, onNewFile = true)
        scheduler.schedule(db.jobs().get(local)!!.toModel())
        val info = infos(WorkSyncScheduler.newFileName(local)).single()
        assertTrue(info.constraints.hasContentUriTriggers())
        assertTrue(infos(WorkSyncScheduler.periodicName(local)).none { it.state == WorkInfo.State.ENQUEUED })
    }

    @Test
    fun rescheduling_keeps_an_armed_new_file_trigger_unless_its_constraints_change() = runBlocking {
        val id = insertJob(scheduled = false, onNewFile = true)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val first = infos(WorkSyncScheduler.newFileName(id)).single().id
        // Démarrage de l'app, enregistrement du job sans changement : le déclencheur déjà vu n'est pas perdu.
        scheduler.rescheduleAll()
        assertEquals(first, infos(WorkSyncScheduler.newFileName(id)).single { it.state == WorkInfo.State.ENQUEUED }.id)
        // « Seulement en Wi-Fi » retiré (et données mobiles permises) : nouvelles contraintes, nouveau travail.
        settings.value = AppSettings(mobileData = com.allsync.data.MobileDataUse.Always)
        db.jobs().upsert(db.jobs().get(id)!!.copy(wifiOnly = false))
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val armed = infos(WorkSyncScheduler.newFileName(id)).single { it.state == WorkInfo.State.ENQUEUED }
        assertTrue(armed.id != first)
    }

    @Test
    fun a_new_file_pass_arms_the_other_slot_once() = runBlocking {
        val id = insertJob(scheduled = false, onNewFile = true)
        val c = SyncConstraints.of(db.jobs().get(id)!!.toModel(), null, null, AppSettings())
        scheduler.armOtherNewFileSlot(id, 0, c)
        val other = infos(WorkSyncScheduler.newFileName(id, 1)).single()
        assertTrue(other.constraints.hasContentUriTriggers())
        scheduler.armOtherNewFileSlot(id, 0, c)
        assertEquals(other.id, infos(WorkSyncScheduler.newFileName(id, 1)).single().id)
    }

    @Test
    fun cancel_removes_all_works_of_a_job() = runBlocking {
        val id = insertJob(onNewFile = true)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        scheduler.cancel(id)
        assertTrue(infos(WorkSyncScheduler.periodicName(id)).all { it.state == WorkInfo.State.CANCELLED })
        assertTrue(infos(WorkSyncScheduler.newFileName(id)).all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun unfinished_runs_are_resumed_once_per_job_but_not_cancelled_ones() = runBlocking {
        val a = insertJob(scheduled = false)
        val b = insertJob(scheduled = false)
        db.runs().insert(RunEntity(jobId = a, trigger = "Manual", state = "Running", startedAt = 1))
        db.runs().insert(RunEntity(jobId = a, trigger = "Manual", state = "Interrupted", startedAt = 2))
        db.runs().insert(RunEntity(jobId = b, trigger = "Manual", state = "Interrupted", startedAt = 3))
        scheduler.resumeUnfinished { it == b }
        assertNotNull(infos(WorkSyncScheduler.resumeName(a)).singleOrNull())
        assertTrue(infos(WorkSyncScheduler.resumeName(b)).isEmpty())
    }

    @Test
    fun resuming_an_automatic_sync_keeps_wifi_only_and_charging() = runBlocking {
        settings.value = AppSettings(mobileData = com.allsync.data.MobileDataUse.Always)
        val auto = insertJob(wifiOnly = true)
        db.jobs().upsert(db.jobs().get(auto)!!.copy(chargingOnly = true))
        val manual = insertJob(wifiOnly = true)
        db.runs().insert(RunEntity(jobId = auto, trigger = "Scheduled", state = "Interrupted", startedAt = 1))
        db.runs().insert(RunEntity(jobId = manual, trigger = "Manual", state = "Interrupted", startedAt = 2))
        scheduler.resumeUnfinished { false }
        val a = infos(WorkSyncScheduler.resumeName(auto)).single().constraints
        assertTrue(a.requiredNetworkRequest!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertTrue(a.requiresCharging())
        // Lancée par l'utilisateur : le réseau seulement (données mobiles permises par les réglages).
        val m = infos(WorkSyncScheduler.resumeName(manual)).single().constraints
        assertFalse(m.requiredNetworkRequest!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertFalse(m.requiresCharging())
    }

    @Test
    fun rescheduling_registers_the_daily_maintenance() = runBlocking {
        scheduler.rescheduleAll()
        assertEquals(1, infos(WorkSyncScheduler.MAINTENANCE).size)
    }
}
