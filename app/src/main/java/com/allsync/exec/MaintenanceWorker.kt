package com.allsync.exec

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * Entretien quotidien (docs/spec/etape2.md §6.3) : purge de l'historique de plus de 90 jours (Q37) et reprise des
 * exécutions interrompues ou « nouveau fichier » restées en échec sur un stockage injoignable. Les fichiers `.allsync-part` orphelins sont laissés au moteur, qui les nettoie lui-même.
 */
class MaintenanceWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.appContainer
        val now = System.currentTimeMillis()
        runCatching { c.database.runs().deleteEndedBefore(now - HISTORY_DAYS * 86_400_000L) }
        val scheduler = c.scheduler as? WorkSyncScheduler
        if (scheduler != null) {
            runCatching { scheduler.rearmDaily() } // une alarme perdue ne laisse jamais un job sans prochaine synchro
            runCatching { scheduler.resumeUnfinished(c.registry::isRunning) }
            runCatching { scheduler.retryFailedNewFiles(c.registry::isRunning) }
        }
        return Result.success()
    }

    companion object {
        const val HISTORY_DAYS = 90L
    }
}
