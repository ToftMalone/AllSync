package com.allsync.exec

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.edit
import androidx.core.net.toUri
import com.allsync.data.model.Triggers
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.launch

/**
 * Le rendez-vous d'un job « Chaque jour à une heure précise ».
 *
 * @property at l'heure choisie, en minutes depuis minuit.
 * @property next le prochain passage prévu (l'alarme).
 * @property last le dernier passage déjà confié à WorkManager.
 */
internal data class DailySlot(val at: Int, val next: Long, val last: Long? = null) {
    /** Le passage prévu est arrivé (ou a été manqué, téléphone éteint) : il doit partir. */
    fun isDue(now: Long) = next <= now

    /**
     * Le même rendez-vous après [now], dans le fuseau [zone] (heure ou fuseau du téléphone changés). Un passage déjà parti
     * ne revient pas quand l'horloge est un peu reculée ; une horloge reculée de plus d'un jour était fausse avant.
     */
    fun after(now: Long, zone: ZoneId): DailySlot {
        val done = last?.takeIf { it > now && it - now < DAY_MS }
        return copy(next = nextOf(at, done ?: now, zone))
    }

    companion object {
        private const val DAY_MS = 86_400_000L

        fun of(at: Int, now: Long, zone: ZoneId) = DailySlot(at, nextOf(at, now, zone))

        private fun nextOf(at: Int, after: Long, zone: ZoneId): Long =
            Triggers.nextDaily(at, Instant.ofEpochMilli(after).atZone(zone)).toInstant().toEpochMilli()
    }
}

/** Les rendez-vous de chaque jour, écrits sur le téléphone : c'est ce qui dit, au redémarrage, qu'un passage a été manqué. */
internal class DailySlots(context: Context) {
    private val prefs = context.getSharedPreferences("allsync_daily_slots", Context.MODE_PRIVATE)

    fun get(jobId: Long): DailySlot? {
        val parts = prefs.getString(jobId.toString(), null)?.split(':') ?: return null
        return DailySlot(parts.getOrNull(0)?.toIntOrNull() ?: return null, parts.getOrNull(1)?.toLongOrNull() ?: return null, parts.getOrNull(2)?.toLongOrNull())
    }

    /** Écrit tout de suite : un passage confié à WorkManager ne doit pas repartir si le processus meurt juste après. */
    fun put(jobId: Long, slot: DailySlot) =
        prefs.edit(commit = true) { putString(jobId.toString(), "${slot.at}:${slot.next}:${slot.last ?: ""}") }

    fun remove(jobId: Long) {
        if (prefs.contains(jobId.toString())) prefs.edit(commit = true) { remove(jobId.toString()) }
    }
}

/**
 * L'alarme d'un job à heure fixe : WorkManager seul attendrait des heures la nuit (Doze). Exacte quand Android le permet,
 * ce qui ne demande aucune autorisation à une app exemptée d'optimisation de batterie ; sinon à peu près à l'heure.
 */
internal class DailyAlarms(private val context: Context) {
    private val manager get() = context.getSystemService(AlarmManager::class.java)

    @SuppressLint("ScheduleExactAlarm", "MissingPermission") // sans l'autorisation : vérifié par canScheduleExactAlarms
    fun set(jobId: Long, at: Long) {
        val intent = pending(jobId, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
        try {
            if (manager.canScheduleExactAlarms()) {
                manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
                return
            }
        } catch (e: SecurityException) {
            Log.i(SyncExecution.TAG, "Alarme exacte refusée", e) // l'exemption vient d'être retirée
        }
        manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, intent)
    }

    fun cancel(jobId: Long) {
        val intent = pending(jobId, PendingIntent.FLAG_NO_CREATE) ?: return
        manager.cancel(intent)
        intent.cancel()
    }

    private fun pending(jobId: Long, flag: Int): PendingIntent? = PendingIntent.getBroadcast(
        context, 0,
        // L'adresse distingue les alarmes des jobs.
        Intent(context, DailyAlarmReceiver::class.java).setData("allsync:daily/$jobId".toUri()),
        flag or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** L'heure d'un job est arrivée : sa synchro est confiée à WorkManager (avec ses contraintes), et l'alarme du lendemain posée. */
class DailyAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.data?.schemeSpecificPart?.substringAfter('/')?.toLongOrNull() ?: return
        val pending = goAsync()
        val c = context.appContainer
        context.appScope.launch {
            try {
                (c.scheduler as? WorkSyncScheduler)?.rescheduleDaily(jobId)
            } catch (e: Exception) {
                Log.w(SyncExecution.TAG, "Synchro à heure fixe du job $jobId", e)
            } finally {
                pending.finish()
            }
        }
    }
}
