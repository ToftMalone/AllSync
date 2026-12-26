package com.allsync.exec

import android.app.AlarmManager
import android.content.Intent
import android.os.Looper
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.AllSyncApplication
import com.allsync.data.db.JobEntity
import com.allsync.data.db.StorageEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** L'alarme posée, telle qu'Android l'envoie, jusqu'à la synchro confiée à WorkManager ; et l'heure du téléphone changée. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = AllSyncApplication::class)
class DailyAlarmReceiverTest {
    @Test
    fun the_alarm_and_a_clock_change_reach_the_job() = runBlocking {
        val app = RuntimeEnvironment.getApplication() as AllSyncApplication
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        val db = app.container.database
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        val nas = db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        suspend fun job() = db.jobs().insert(
            JobEntity(name = "Photos", localStorageId = phone, localPath = "/DCIM", remoteStorageId = nas, remotePath = "/", method = "SendOnly", chargingOnly = true, dailyAt = 180),
        )
        val first = job()
        val second = job()
        app.container.scheduler.rescheduleAll()
        fun works(id: Long) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(WorkSyncScheduler.dailyName(id)).get()
        suspend fun until(check: () -> Boolean) = withTimeout(5_000) { while (!check()) { shadowOf(Looper.getMainLooper()).idle(); delay(10) } }
        val alarms = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms
        assertEquals(2, alarms.size)

        val slots = DailySlots(app)
        fun due(id: Long) = slots.put(id, DailySlot(180, System.currentTimeMillis() - 1_000))
        due(first)
        val mine = alarms.first { shadowOf(it.operation).savedIntent.dataString == "allsync:daily/$first" }
        mine.operation!!.send()
        until { works(first).size == 1 }
        assertTrue(works(second).isEmpty())

        due(second)
        app.sendBroadcast(Intent(Intent.ACTION_TIME_CHANGED).setPackage(app.packageName))
        until { works(second).size == 1 }
        assertEquals(1, works(first).size)
        db.close()
    }
}
