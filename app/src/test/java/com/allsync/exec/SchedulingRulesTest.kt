package com.allsync.exec

import androidx.work.NetworkType
import com.allsync.data.AppSettings
import com.allsync.data.MobileDataUse
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Job
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMode
import com.allsync.data.model.Triggers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SchedulingRulesTest {
    private fun job(wifiOnly: Boolean = true, charging: Boolean = false) = Job(
        id = 1, name = "Photos", source = Endpoint(1, "/DCIM"), destination = Endpoint(2, "/Photos"),
        mode = SyncMode.Sauvegarde, triggers = Triggers(wifiOnly = wifiOnly, chargingOnly = charging),
    )

    private val phone = StorageType.PHONE
    private val nas = StorageType.SMB

    @Test
    fun wifi_only_or_mobile_data_never_means_unmetered() {
        val always = AppSettings(mobileData = MobileDataUse.Always)
        val never = AppSettings(mobileData = MobileDataUse.Never)
        val small = AppSettings(mobileData = MobileDataUse.SmallFiles)
        assertEquals(NetworkType.UNMETERED, SyncConstraints.of(job(wifiOnly = true), phone, nas, always).network)
        assertEquals(NetworkType.UNMETERED, SyncConstraints.of(job(wifiOnly = false), phone, nas, never).network)
        // « Petits fichiers » ne peut pas être garanti par WorkManager : prudence.
        assertEquals(NetworkType.UNMETERED, SyncConstraints.of(job(wifiOnly = false), phone, nas, small).network)
        assertEquals(NetworkType.CONNECTED, SyncConstraints.of(job(wifiOnly = false), phone, nas, always).network)
    }

    @Test
    fun phone_to_phone_needs_no_network_and_charging_is_kept() {
        val c = SyncConstraints.of(job(charging = true), phone, phone, AppSettings())
        assertEquals(NetworkType.NOT_REQUIRED, c.network)
        assertTrue(c.requiresCharging)
        assertTrue(c.requiresBatteryNotLow)
        val r = SyncConstraints.forResume(phone, nas, AppSettings(mobileData = MobileDataUse.Always))
        assertEquals(NetworkType.CONNECTED, r.network)
        assertFalse(r.requiresCharging)
    }

    @Test
    fun next_run_is_last_run_plus_interval_never_in_the_past_rounded_up() {
        val now = 1_000_000_000_000L
        val hour = 60L
        assertEquals(roundUp(now + 3_600_000), nextRunAt(now, null, hour))
        assertEquals(roundUp(now - 1_800_000 + 3_600_000), nextRunAt(now, now - 1_800_000, hour))
        assertEquals(roundUp(now), nextRunAt(now, now - 10 * 3_600_000, hour))
        assertEquals(0L, nextRunAt(now, null, hour) % 60_000)
    }

    private fun roundUp(ms: Long) = (ms + 59_999) / 60_000 * 60_000

    @Test
    fun media_paths_under_the_job_root() {
        assertTrue(SyncWorker.isUnder("DCIM/Camera/", "/DCIM"))
        assertTrue(SyncWorker.isUnder("dcim/", "/DCIM"))
        assertFalse(SyncWorker.isUnder("DCIMX/", "/DCIM"))
        assertFalse(SyncWorker.isUnder("Download/", "/DCIM"))
        assertTrue(SyncWorker.isUnder("Download/", "/"))
        // Média supprimé (chemin inconnu) : on synchronise par prudence.
        assertTrue(SyncWorker.isUnder("", "/DCIM"))
    }

    @Test
    fun backoff_doubles_from_five_minutes_and_is_capped() {
        assertEquals(5 * 60_000L, SyncWorker.backoffMs(0))
        assertEquals(10 * 60_000L, SyncWorker.backoffMs(1))
        assertEquals(20 * 60_000L, SyncWorker.backoffMs(2))
        assertEquals(5 * 3_600_000L, SyncWorker.backoffMs(10))
    }

    @Test
    fun uidt_ids_stay_away_from_workmanager_ids() {
        assertTrue(AndroidSyncLauncher.uidtJobId(1) > AndroidSyncLauncher.UIDT_QUEUE_ID)
        assertTrue(AndroidSyncLauncher.uidtJobId(Long.MAX_VALUE) > 0)
    }
}
