package com.allsync.exec

import android.app.AlarmManager
import android.app.Application
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.data.AppSettings
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.db.toModel
import com.allsync.data.model.Triggers
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlarmManager

/** « Chaque jour à une heure précise » : l'heure calculée, l'alarme, et une seule synchro par passage quoi qu'il arrive. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class DailyScheduleTest {
    private lateinit var app: Application
    private lateinit var db: AllSyncDatabase
    private lateinit var wm: WorkManager
    private val settings = MutableStateFlow(AppSettings())
    private var zone = ZoneId.of("Europe/Paris")
    private var now = 0L
    private var phone = 0L
    private var nas = 0L
    private lateinit var scheduler: WorkSyncScheduler

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        wm = WorkManager.getInstance(app)
        db = AllSyncDatabase.inMemory(app)
        phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        now = at("2027-01-10T22:00")
        scheduler = started()
    }

    @After
    fun tearDown() = db.close()

    /** Un planificateur neuf, comme après un redémarrage du processus. */
    private fun started() = WorkSyncScheduler(app, db, settings, zone = { zone }) { now }

    private fun at(local: String, z: ZoneId = zone) = LocalDateTime.parse(local).atZone(z).toInstant().toEpochMilli()

    private suspend fun insertJob(dailyAt: Int? = 180) = db.jobs().insert(
        JobEntity(
            name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/Photos",
            method = "SendOnly", chargingOnly = true, dailyAt = dailyAt,
        ),
    )

    private suspend fun schedule(id: Long) = scheduler.schedule(db.jobs().get(id)!!.toModel())
    private suspend fun edit(id: Long, change: JobEntity.() -> JobEntity) {
        db.jobs().upsert(db.jobs().get(id)!!.change())
        schedule(id)
    }
    private suspend fun next(id: Long) = db.jobs().get(id)!!.nextRunAt

    private val alarms get() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
    private val alarm get() = alarms.single()
    private fun works(id: Long): List<WorkInfo> = wm.getWorkInfosForUniqueWork(WorkSyncScheduler.dailyName(id)).get()
    private fun waiting(id: Long) = works(id).filter { !it.state.isFinished }

    /** La synchro du jour est finie (contraintes remplies). */
    private suspend fun runWaiting(id: Long) {
        val work = waiting(id).single()
        WorkManagerTestInitHelper.getTestDriver(app)!!.setAllConstraintsMet(work.id)
        assertTrue(waiting(id).isEmpty())
        scheduler.refreshNextRun(id)
    }

    // ---- L'heure ------------------------------------------------------------------------------------------------------

    @Test
    fun the_next_occurrence_follows_the_clock_and_daylight_saving() {
        fun next(minutes: Int, after: String) = Triggers.nextDaily(minutes, ZonedDateTime.parse(after))
        assertEquals("2027-01-11T03:00+01:00[Europe/Paris]", next(180, "2027-01-10T22:00+01:00[Europe/Paris]").toString())
        assertEquals("2027-01-10T03:00+01:00[Europe/Paris]", next(180, "2027-01-10T02:59+01:00[Europe/Paris]").toString())
        assertEquals("à l'heure pile, c'est celle de demain", "2027-01-11T03:00+01:00[Europe/Paris]", next(180, "2027-01-10T03:00+01:00[Europe/Paris]").toString())
        // 28 mars 2027 : 02:30 n'existe pas, la synchro a lieu à 03:30 puis de nouveau à 02:30 le lendemain.
        assertEquals("2027-03-28T03:30+02:00[Europe/Paris]", next(150, "2027-03-27T12:00+01:00[Europe/Paris]").toString())
        assertEquals("2027-03-29T02:30+02:00[Europe/Paris]", next(150, "2027-03-28T03:30+02:00[Europe/Paris]").toString())
        // 31 octobre 2027 : 02:30 a lieu deux fois, une seule synchro.
        assertEquals("2027-10-31T02:30+02:00[Europe/Paris]", next(150, "2027-10-30T12:00+02:00[Europe/Paris]").toString())
        assertEquals("2027-11-01T02:30+01:00[Europe/Paris]", next(150, "2027-10-31T02:30+02:00[Europe/Paris]").toString())
        assertEquals("2027-11-01T02:30+01:00[Europe/Paris]", next(150, "2027-10-31T02:10+01:00[Europe/Paris]").toString())
    }

    // ---- L'alarme -----------------------------------------------------------------------------------------------------

    @Test
    fun the_alarm_is_exact_only_when_android_allows_it() = runBlocking {
        val id = insertJob()
        ShadowAlarmManager.setCanScheduleExactAlarms(false)
        schedule(id)
        assertEquals(at("2027-01-11T03:00"), alarm.triggerAtMs)
        assertEquals(AlarmManager.RTC_WAKEUP, alarm.type)
        assertTrue(alarm.isAllowWhileIdle)
        assertNotEquals(0L, alarm.windowLengthMs)
        // Batterie sans optimisation : exacte dès le retour dans l'app, toujours une seule alarme.
        ShadowAlarmManager.setCanScheduleExactAlarms(true)
        scheduler.rearmDaily()
        assertEquals(at("2027-01-11T03:00"), alarm.triggerAtMs)
        assertEquals(0L, alarm.windowLengthMs)
        assertTrue(alarm.isAllowWhileIdle)
        assertEquals(at("2027-01-11T03:00"), next(id))
        assertTrue("rien avant l'heure", works(id).isEmpty())
    }

    @Test
    fun the_alarm_starts_one_sync_with_the_constraints_and_sets_the_next_day() = runBlocking {
        val id = insertJob()
        schedule(id)
        now = at("2027-01-11T03:00")
        // L'alarme réveille le processus : tout est reprogrammé en même temps.
        val woken = started()
        List(6) { i -> async(Dispatchers.Default) { if (i % 2 == 0) woken.rescheduleDaily(id) else woken.rescheduleAll() } }.awaitAll()
        val work = waiting(id).single()
        assertEquals(1, works(id).size)
        assertTrue(work.constraints.requiresCharging() && work.constraints.requiresBatteryNotLow())
        assertEquals(at("2027-01-12T03:00"), alarm.triggerAtMs)
        // Elle attend la charge : l'heure prévue reste celle de cette nuit (alerte « synchro manquée »).
        assertEquals(at("2027-01-11T03:00"), next(id))

        // La même nuit : horloge recalée de deux secondes en arrière, puis app rouverte. Rien de plus.
        runWaiting(id)
        assertEquals(at("2027-01-12T03:00"), next(id))
        now = at("2027-01-11T03:00") - 2_000
        scheduler.rearmDaily()
        now = at("2027-01-11T09:00")
        started().rescheduleAll()
        assertTrue(waiting(id).isEmpty())
        assertEquals(1, works(id).size)
        assertEquals(at("2027-01-12T03:00"), alarm.triggerAtMs)
    }

    @Test
    fun a_sync_still_waiting_the_next_day_counts_for_both_and_keeps_its_expected_time() = runBlocking {
        val id = insertJob()
        schedule(id)
        for (day in 11..13) {
            now = at("2027-01-${day}T03:00")
            scheduler.rescheduleDaily(id)
        }
        assertEquals(1, waiting(id).size)
        assertEquals("en retard depuis la première nuit", at("2027-01-11T03:00"), next(id))
        assertEquals(at("2027-01-14T03:00"), alarm.triggerAtMs)
        // « En charge » retiré pendant l'attente : la synchro qui attend suit.
        edit(id) { copy(chargingOnly = false) }
        assertTrue(!waiting(id).single().constraints.requiresCharging())
        runWaiting(id)
        assertEquals(at("2027-01-14T03:00"), next(id))
    }

    @Test
    fun a_slot_missed_while_the_phone_was_off_runs_once_after_boot() = runBlocking {
        val id = insertJob()
        schedule(id)
        shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.clear() // les alarmes ne survivent pas
        now = at("2027-01-14T08:00")
        repeat(2) { started().rescheduleAll() }
        assertEquals(1, works(id).size)
        assertEquals(at("2027-01-15T03:00"), alarm.triggerAtMs)
    }

    @Test
    fun the_time_zone_and_a_clock_set_wrong_are_followed() = runBlocking {
        val id = insertJob()
        schedule(id)
        zone = ZoneId.of("America/New_York")
        scheduler.rearmDaily()
        assertEquals(at("2027-01-11T03:00", zone), alarm.triggerAtMs)
        assertEquals(at("2027-01-11T03:00", zone), next(id))
        // Horloge partie en 2030 puis corrigée : le job ne reste pas sans synchro jusque-là.
        now = at("2030-06-01T12:00")
        scheduler.rearmDaily()
        assertEquals(1, waiting(id).size) // le passage du 11 est parti en 2030 : il compte
        now = at("2027-01-10T23:00")
        scheduler.rearmDaily()
        assertEquals(at("2027-01-12T03:00"), alarm.triggerAtMs)
    }

    // ---- Changements du job -------------------------------------------------------------------------------------------

    @Test
    fun switching_disabling_and_deleting_leave_no_alarm_and_no_work() = runBlocking {
        fun periodic(id: Long) = wm.getWorkInfosForUniqueWork(WorkSyncScheduler.periodicName(id)).get().filter { !it.state.isFinished }
        val id = insertJob(dailyAt = null)
        schedule(id)
        assertEquals(1, periodic(id).size)
        assertTrue(alarms.isEmpty())

        edit(id) { copy(dailyAt = 180) }
        assertEquals(0, periodic(id).size)
        assertEquals(at("2027-01-11T03:00"), alarm.triggerAtMs)

        // La synchro de 03:00 attend la charge ; une autre heure est choisie : elle seule reste.
        now = at("2027-01-11T03:00")
        scheduler.rescheduleDaily(id)
        assertEquals(1, waiting(id).size)
        now = at("2027-01-11T04:00")
        edit(id) { copy(dailyAt = 22 * 60) }
        assertEquals(0, waiting(id).size)
        assertEquals(at("2027-01-11T22:00"), alarm.triggerAtMs)
        assertEquals(at("2027-01-11T22:00"), next(id))

        now = at("2027-01-11T22:00")
        scheduler.rescheduleDaily(id)
        assertEquals(1, waiting(id).size)
        edit(id) { copy(dailyAt = null) }
        assertEquals(0, waiting(id).size)
        assertTrue(alarms.isEmpty())
        assertEquals(1, periodic(id).size)

        suspend fun nothingLeft() {
            assertEquals(0, waiting(id).size + periodic(id).size)
            assertTrue(alarms.isEmpty())
        }
        edit(id) { copy(dailyAt = 180) }
        edit(id) { copy(enabled = false) }
        nothingLeft()
        assertNull(next(id))
        edit(id) { copy(enabled = true) }
        settings.value = AppSettings(backgroundSync = false)
        scheduler.rescheduleAll()
        nothingLeft()
        settings.value = AppSettings()
        // Rallumé bien après l'heure : ce n'est pas un passage manqué.
        now = at("2027-01-13T12:00")
        scheduler.rescheduleAll()
        assertEquals(0, waiting(id).size)
        assertEquals(at("2027-01-14T03:00"), alarm.triggerAtMs)
        scheduler.cancel(id)
        nothingLeft()
        // Une planification en retard d'un job supprimé ne repose rien.
        val job = db.jobs().get(id)!!.toModel()
        db.jobs().delete(id)
        scheduler.schedule(job)
        nothingLeft()
    }
}
