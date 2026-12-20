package com.allsync.exec

import com.allsync.data.model.Job
import com.allsync.data.model.RunTrigger
import com.allsync.sync.StopReason
import com.allsync.sync.SyncPlan
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.launch

/**
 * Lance les synchros demandées par l'utilisateur (« Synchroniser », « Tout lancer », « Synchroniser N fichiers ») et
 * relaie pause / reprise / arrêt. L'implémentation de l'app (lot D, `AndroidSyncLauncher`) passe par un job UIDT
 * (Android 14+) ou un service au premier plan `dataSync` (docs/spec/etape2.md §6).
 */
interface SyncLauncher {
    /** Lance la synchro de [jobId] (sans effet si elle tourne déjà). [plan] : celui de l'Analyse, à réutiliser. */
    fun start(jobId: Long, trigger: RunTrigger = RunTrigger.Manual, plan: SyncPlan? = null)

    /** « Tout lancer » : met en file tous les jobs actifs qui ne tournent pas, exécutés l'un après l'autre. */
    fun startAll(jobIds: List<Long>)

    fun pause(jobId: Long)
    fun resume(jobId: Long)

    /** « Arrêter la synchro » : arrêt utilisateur, sans reprise (les fichiers déjà copiés restent). */
    fun stop(jobId: Long)
}

/**
 * Lanceur sans service : la synchro tourne dans [scope] (celle de l'application). Sert aux tests et de base au lanceur
 * Android ; seul, il ne survit pas à la mise en arrière-plan prolongée.
 */
class InProcessSyncLauncher(
    private val scope: CoroutineScope,
    private val runner: SyncRunner,
    private val registry: RunRegistry,
) : SyncLauncher {
    private val jobs = ConcurrentHashMap<Long, CoroutineJob>()

    override fun start(jobId: Long, trigger: RunTrigger, plan: SyncPlan?) {
        if (registry.isRunning(jobId) || jobs[jobId]?.isActive == true) return
        jobs[jobId] = scope.launch {
            try {
                runner.run(jobId, trigger, plan)
            } finally {
                jobs.remove(jobId)
            }
        }
    }

    override fun startAll(jobIds: List<Long>) {
        scope.launch {
            for (id in jobIds) {
                if (registry.isRunning(id)) continue
                runner.run(id, RunTrigger.Manual)
            }
        }
    }

    override fun pause(jobId: Long) = registry.pause(jobId)
    override fun resume(jobId: Long) = registry.resume(jobId)

    override fun stop(jobId: Long) {
        registry.requestStop(jobId, StopReason.User)
        jobs[jobId]?.cancel()
    }
}

/**
 * Planification des synchros automatiques (lot D, `WorkSyncScheduler`) : WorkManager périodique avec contraintes
 * Wi-Fi / charge, déclencheur « nouveau fichier » et reprogrammation au démarrage (docs/spec/etape2.md §6.3).
 */
interface SyncScheduler {
    /** (Re)programme le job selon `job.enabled` et `job.triggers` ; annule tout s'il est désactivé ou sans déclencheur. */
    suspend fun schedule(job: Job)

    /** Annule tout pour un job supprimé. */
    suspend fun cancel(jobId: Long)

    /** Reprogramme tous les jobs (démarrage de l'app, BOOT_COMPLETED, réglage « Synchronisation » changé). */
    suspend fun rescheduleAll()

    /** Ne fait rien (tests, banc de captures). */
    object None : SyncScheduler {
        override suspend fun schedule(job: Job) {}
        override suspend fun cancel(jobId: Long) {}
        override suspend fun rescheduleAll() {}
    }
}
