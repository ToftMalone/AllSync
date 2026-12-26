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
import com.allsync.data.db.RunItemEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.db.toModel
import java.util.UUID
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
    fun a_fixed_storage_starts_its_failed_job_once_with_its_constraints() = runBlocking {
        fun waiting(id: Long) = infos(WorkSyncScheduler.fixedName(id)).filterNot { it.state.isFinished }
        val id = insertJob(scheduled = false)
        repeat(3) { scheduler.retryAfterFix(id) }
        val work = waiting(id).single()
        assertTrue(work.constraints.requiredNetworkRequest!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        // « En charge » demandé pendant l'attente : suivi, sans deuxième synchro.
        db.jobs().upsert(db.jobs().get(id)!!.copy(chargingOnly = true))
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        assertEquals(listOf(work.id to true), waiting(id).map { it.id to it.constraints.requiresCharging() })
        // Désactivé entre-temps : plus rien ne part.
        db.jobs().setEnabled(id, false)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        assertEquals(0, waiting(id).size)
        scheduler.retryAfterFix(id)
        assertEquals(0, waiting(id).size)
        // Ni en pause, ni sans synchronisation en arrière-plan.
        val other = insertJob()
        WorkSyncScheduler(app, db, settings, isPaused = { true }) { now }.retryAfterFix(other)
        assertEquals(0, waiting(other).size)
        scheduler.retryAfterFix(other)
        scheduler.cancelImmediate(other)
        assertEquals(0, waiting(other).size)
        settings.value = settings.value.copy(backgroundSync = false)
        scheduler.retryAfterFix(other)
        assertEquals(0, waiting(other).size)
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
            db.runs().insert(RunEntity(jobId = id, trigger = trigger, state = state, startedAt = now - 3_600_000))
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
    fun an_old_interrupted_manual_sync_is_closed_and_never_wakes_up() = runBlocking {
        val hour = 3_600_000L
        suspend fun left(enabled: Boolean, startedAt: Long, state: String = "Interrupted", lastItemAt: Long? = null): Pair<Long, Long> {
            val job = insertJob(enabled = enabled)
            val run = db.runs().insert(RunEntity(jobId = job, trigger = "Manual", state = state, startedAt = startedAt))
            if (lastItemAt != null) {
                db.runs().insertItems(listOf(RunItemEntity(runId = run, seq = 0, path = "a", action = "DeleteDest", updatedAt = lastItemAt)))
            }
            return job to run
        }
        suspend fun resumes(id: Long) = infos(WorkSyncScheduler.resumeName(id)).any { it.state == WorkInfo.State.ENQUEUED }
        suspend fun assertClosed(job: Long, run: Long, at: Long) {
            assertFalse(resumes(job))
            val r = db.runs().get(run)!!
            assertEquals(listOf("Failed", "Interrupted", at), listOf(r.state, r.failureKind, r.endedAt))
            assertTrue(db.runs().items(run).isEmpty())
            assertEquals(null, db.runs().unfinishedForJob(job))
            // Pas la dernière exécution du job : pas d'alerte pour une vieille synchro.
            assertEquals(null, db.jobs().get(job)!!.lastRunId)
        }
        // Arrière-plan activé. Laissées par la v0.4 : job en pause, interrompue ou processus tué en pleine synchro.
        val (v04, v04Run) = left(false, now - 72 * hour)
        val (killed, killedRun) = left(false, now - 72 * hour, state = "Running", lastItemAt = now - 25 * hour)
        // Commencée il y a longtemps, mais encore active il y a peu.
        val (long, _) = left(false, now - 30 * hour, lastItemAt = now - 2 * hour)
        // Job actif : reprise comme avant, quel que soit l'âge.
        val (active, activeRun) = left(true, now - 72 * hour)
        scheduler.resumeUnfinished { false }
        assertClosed(v04, v04Run, now - 72 * hour)
        assertClosed(killed, killedRun, now - 25 * hour)
        assertTrue(resumes(long))
        assertTrue(resumes(active))
        assertEquals("Interrupted", db.runs().get(activeRun)!!.state)

        // Arrière-plan coupé, job actif : même limite. Le réactiver ne la réveille pas.
        settings.value = AppSettings(backgroundSync = false)
        val (off, offRun) = left(true, now - 24 * hour)
        scheduler.resumeUnfinished { false }
        assertClosed(off, offRun, now - 24 * hour)
        settings.value = AppSettings(backgroundSync = true)
        scheduler.resumeUnfinished { false }
        assertFalse(resumes(off))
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
    fun rescheduling_keeps_an_armed_new_file_trigger_and_updates_its_constraints() = runBlocking {
        val id = insertJob(scheduled = false, onNewFile = true)
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val first = infos(WorkSyncScheduler.newFileName(id)).single().id
        // Démarrage de l'app, enregistrement du job sans changement : le déclencheur déjà vu n'est pas perdu.
        scheduler.rescheduleAll()
        assertEquals(first, infos(WorkSyncScheduler.newFileName(id)).single { it.state == WorkInfo.State.ENQUEUED }.id)
        // « Seulement en Wi-Fi » retiré (et données mobiles permises) : le déclencheur prend les nouvelles contraintes.
        settings.value = AppSettings(mobileData = com.allsync.data.MobileDataUse.Always)
        db.jobs().upsert(db.jobs().get(id)!!.copy(wifiOnly = false))
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val armed = infos(WorkSyncScheduler.newFileName(id)).single { it.state == WorkInfo.State.ENQUEUED }
        assertFalse(armed.constraints.requiredNetworkRequest!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        assertTrue(armed.constraints.hasContentUriTriggers())
    }

    /** Un passage [id] en cours, comme si le système l'avait lancé (base interne de WorkManager, hors du classpath). */
    private fun running(id: UUID) {
        val workDb = wm.javaClass.getMethod("getWorkDatabase").invoke(wm)!!
        val specs = workDb.javaClass.getMethod("workSpecDao").invoke(workDb)!!
        specs.javaClass.getMethod("setState", WorkInfo.State::class.java, String::class.java)
            .invoke(specs, WorkInfo.State.RUNNING, id.toString())
    }

    @Test
    fun changing_the_constraints_does_not_cut_a_running_new_file_sync() = runBlocking {
        val id = insertJob(scheduled = false, onNewFile = true)
        suspend fun charging(on: Boolean) {
            db.jobs().upsert(db.jobs().get(id)!!.copy(chargingOnly = on))
            scheduler.schedule(db.jobs().get(id)!!.toModel())
        }
        fun unfinished(name: String) = infos(name).filter { !it.state.isFinished }
        val before = SyncConstraints.of(db.jobs().get(id)!!.toModel(), null, null, AppSettings())
        scheduler.schedule(db.jobs().get(id)!!.toModel())
        val run = infos(WorkSyncScheduler.newFileName(id)).single().id
        running(run)
        scheduler.armOtherNewFileSlot(id, 0, before)
        scheduler.enqueueNewFileCatchUp(id, before)
        scheduler.enqueueNewFileRetry(id, before)

        charging(true)
        // Le passage en cours finit ; tout ce qui n'a pas commencé suit les nouvelles contraintes, rien n'est perdu.
        assertEquals(run to WorkInfo.State.RUNNING, unfinished(WorkSyncScheduler.newFileName(id)).single().let { it.id to it.state })
        val waiting = listOf(WorkSyncScheduler.newFileName(id, 1), WorkSyncScheduler.catchUpName(id), WorkSyncScheduler.retryName(id))
        val after = waiting.map { unfinished(it).single() }
        assertTrue(after.all { it.state == WorkInfo.State.ENQUEUED && it.constraints.requiresCharging() })
        assertEquals(listOf(true, false, false), after.map { it.constraints.hasContentUriTriggers() })
        // Redit au démarrage suivant : rien ne bouge.
        scheduler.rescheduleAll()
        assertEquals(after.map { it.id }, waiting.map { unfinished(it).single().id })

        // Les deux créneaux occupés, un troisième passage déjà à la suite : lui seul est remplacé.
        val second = after[0].id
        running(second)
        scheduler.armOtherNewFileSlot(id, 1, SyncConstraints.of(db.jobs().get(id)!!.toModel(), null, null, AppSettings()))
        assertEquals(2, unfinished(WorkSyncScheduler.newFileName(id)).size)
        charging(false)
        assertEquals(WorkInfo.State.RUNNING, unfinished(WorkSyncScheduler.newFileName(id, 1)).single().state)
        val chain = unfinished(WorkSyncScheduler.newFileName(id))
        assertEquals(setOf(WorkInfo.State.RUNNING, WorkInfo.State.BLOCKED), chain.map { it.state }.toSet())
        assertFalse(chain.single { it.state == WorkInfo.State.BLOCKED }.constraints.requiresCharging())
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
