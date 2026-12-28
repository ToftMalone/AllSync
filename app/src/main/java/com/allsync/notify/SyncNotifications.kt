package com.allsync.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.allsync.MainActivity
import com.allsync.R
import com.allsync.exec.NotificationActionReceiver
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncProgress
import com.allsync.util.formatBytes

/**
 * Les canaux et les notifications de l'arrière-plan (docs/spec/etape2.md §6.2) :
 * - « Synchro en cours » (priorité basse) : titre = nom du job, « 62 % · 12,4 Mo/s · 3 min restantes », barre,
 *   actions Pause / Reprendre et Arrêter, toucher ouvre Synchro en cours ;
 * - « Conflits et erreurs » : fin d'une synchro avec conflits, erreurs ou échec ;
 * - « Fin des synchros » (priorité basse) : fin réussie, seulement si le job demande « À chaque synchro ».
 *
 * Jamais de secret, de mot de passe ni de chemin de serveur dans une notification.
 */
object SyncNotifications {
    const val CHANNEL_PROGRESS = "sync_progress"
    const val CHANNEL_ISSUES = "sync_issues"
    const val CHANNEL_RESULTS = "sync_results"
    const val CHANNEL_UPDATES = "app_updates"

    /** Intent de l'activité : ouvrir Synchro en cours (ou Synchro terminée) du job [EXTRA_JOB_ID]. */
    const val ACTION_OPEN_RUN = "com.allsync.action.OPEN_RUN"

    /** Intent de l'activité : ouvrir le détail de l'exécution [EXTRA_RUN_ID] du job [EXTRA_JOB_ID]. */
    const val ACTION_OPEN_RESULT = "com.allsync.action.OPEN_RESULT"
    const val EXTRA_JOB_ID = "com.allsync.extra.JOB_ID"
    const val EXTRA_RUN_ID = "com.allsync.extra.RUN_ID"

    /** Notification de premier plan d'un exécutant (job UIDT ou service) : une par job, plus une pour la file. */
    fun progressId(jobId: Long): Int = PROGRESS_BASE + (jobId % 1_000_000).toInt()

    /** Notification de fin d'un job (remplacée par la suivante du même job). */
    fun resultId(jobId: Long): Int = RESULT_BASE + (jobId % 1_000_000).toInt()

    /** Notification de premier plan d'un exécutant qui attend encore son premier job. */
    const val QUEUE_ID = 4_000_000

    private const val PROGRESS_BASE = 1_000_000
    private const val RESULT_BASE = 2_000_000

    /** Crée (ou met à jour les noms de) nos trois canaux. Sans effet s'ils existent déjà. */
    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannels(
            listOf(
                NotificationChannel(
                    CHANNEL_PROGRESS, context.getString(R.string.exec_channel_progress), NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = context.getString(R.string.exec_channel_progress_desc)
                    setShowBadge(false)
                },
                NotificationChannel(
                    CHANNEL_ISSUES, context.getString(R.string.exec_channel_issues), NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = context.getString(R.string.exec_channel_issues_desc) },
                NotificationChannel(
                    CHANNEL_RESULTS, context.getString(R.string.exec_channel_results), NotificationManager.IMPORTANCE_LOW,
                ).apply { description = context.getString(R.string.exec_channel_results_desc) },
                NotificationChannel(
                    CHANNEL_UPDATES, context.getString(R.string.update_channel), NotificationManager.IMPORTANCE_DEFAULT,
                ).apply { description = context.getString(R.string.update_channel_desc) },
            ),
        )
    }

    /** Ouvre l'app sur Synchro en cours du job. */
    fun openRunIntent(context: Context, jobId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_RUN)
            .putExtra(EXTRA_JOB_ID, jobId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context, progressId(jobId), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** Ouvre l'app sur le bilan de l'exécution. */
    fun openResultIntent(context: Context, jobId: Long, runId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_RESULT)
            .putExtra(EXTRA_JOB_ID, jobId)
            .putExtra(EXTRA_RUN_ID, runId)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context, resultId(jobId), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun appIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context, QUEUE_ID, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
    )

    /** Notification d'attente, avant le premier avancement (le premier plan doit être pris tout de suite). */
    fun preparing(context: Context, title: String?, jobId: Long?): Notification =
        Notification.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(title ?: context.getString(R.string.exec_progress_queue))
            .setContentText(context.getString(R.string.exec_progress_preparing))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(if (jobId != null) openRunIntent(context, jobId) else appIntent(context))
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()

    /** La notification de progression d'une synchro (même texte que Synchro en cours), effacée après [timeoutMs] sans mise à jour. */
    fun progress(context: Context, jobName: String, p: SyncProgress, paused: Boolean, timeoutMs: Long? = null): Notification {
        val percent = ProgressText.percent(p)
        val builder = Notification.Builder(context, CHANNEL_PROGRESS)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(jobName)
            .setContentText(ProgressText.line(context, p, paused))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(openRunIntent(context, p.jobId))
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        if (p.phase == SyncPhase.Transferring || p.phase == SyncPhase.Finalizing) {
            builder.setProgress(100, percent, false)
        } else {
            builder.setProgress(0, 0, true)
        }
        timeoutMs?.let { builder.setTimeoutAfter(it) }
        val pauseAction = if (paused) {
            Notification.Action.Builder(
                null, context.getString(R.string.exec_action_resume),
                NotificationActionReceiver.intent(context, NotificationActionReceiver.ACTION_RESUME, p.jobId),
            ).build()
        } else {
            Notification.Action.Builder(
                null, context.getString(R.string.exec_action_pause),
                NotificationActionReceiver.intent(context, NotificationActionReceiver.ACTION_PAUSE, p.jobId),
            ).build()
        }
        builder.addAction(pauseAction)
        builder.addAction(
            Notification.Action.Builder(
                null, context.getString(R.string.exec_action_stop),
                NotificationActionReceiver.intent(context, NotificationActionReceiver.ACTION_STOP, p.jobId),
            ).build(),
        )
        return builder.build()
    }

    fun canPost(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return nm.areNotificationsEnabled()
    }

    fun notify(context: Context, id: Int, notification: Notification) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        // Sans POST_NOTIFICATIONS (Android 13+), notify() est ignoré : rien à faire de plus.
        runCatching { nm.notify(id, notification) }
    }

    /**
     * Retire les notifications de progression des jobs qui ne tournent pas. Celle d'un service ou d'un job UIDT qui vient
     * de démarrer n'est pas touchée : Android refuse de la retirer tant qu'il est au premier plan.
     */
    fun clearStaleProgress(context: Context, isRunning: (Long) -> Boolean) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        nm.activeNotifications.map { it.id }
            .filter { it in PROGRESS_BASE until RESULT_BASE && !isRunning((it - PROGRESS_BASE).toLong()) }
            .forEach { nm.cancel(it) }
    }

    fun cancel(context: Context, id: Int) {
        context.getSystemService(NotificationManager::class.java)?.cancel(id)
    }
}

/** Le texte de la notification de progression, testable en JVM. */
object ProgressText {
    fun percent(p: SyncProgress): Int = when {
        p.totalBytes > 0 -> ((p.doneBytes * 100) / p.totalBytes).toInt()
        p.totalFiles > 0 -> (p.doneFiles * 100) / p.totalFiles
        else -> 0
    }.coerceIn(0, 100)

    /** Secondes restantes d'après le débit, ou null s'il n'est pas encore connu. */
    fun secondsLeft(p: SyncProgress): Long? {
        if (p.bytesPerSecond <= 0 || p.totalBytes <= 0) return null
        val left = (p.totalBytes - p.doneBytes).coerceAtLeast(0)
        return (left + p.bytesPerSecond - 1) / p.bytesPerSecond
    }

    fun line(context: Context, p: SyncProgress, paused: Boolean): String {
        val pct = percent(p)
        if (paused) return context.getString(R.string.exec_progress_paused, pct)
        return when (p.phase) {
            SyncPhase.Connecting -> context.getString(R.string.exec_progress_connecting)
            SyncPhase.Scanning -> context.getString(R.string.exec_progress_scanning)
            SyncPhase.Comparing -> context.getString(R.string.exec_progress_comparing)
            SyncPhase.Finalizing -> context.getString(R.string.exec_progress_finalizing)
            SyncPhase.Transferring -> {
                val sep = context.getString(R.string.exec_progress_sep)
                val parts = mutableListOf(context.getString(R.string.exec_progress_percent, pct))
                if (p.bytesPerSecond > 0) {
                    parts += context.getString(R.string.exec_progress_speed, formatBytes(p.bytesPerSecond, 100.0))
                }
                secondsLeft(p)?.let { parts += remaining(context, it) }
                parts.joinToString(sep)
            }
        }
    }

    fun remaining(context: Context, seconds: Long): String {
        val minutes = (seconds + 59) / 60
        return when {
            seconds < 60 -> context.getString(R.string.exec_progress_less_than_minute)
            minutes < 60 -> context.resources.getQuantityString(
                R.plurals.exec_progress_minutes_left, minutes.toInt(), minutes.toInt(),
            )
            else -> {
                val hours = ((minutes + 30) / 60).toInt()
                context.resources.getQuantityString(R.plurals.exec_progress_hours_left, hours, hours)
            }
        }
    }
}
