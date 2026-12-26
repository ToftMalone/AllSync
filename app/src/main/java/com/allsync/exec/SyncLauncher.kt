package com.allsync.exec

import com.allsync.data.model.Job
import com.allsync.data.model.RunTrigger
import com.allsync.sync.SyncPlan

/**
 * Lance les synchros demandées par l'utilisateur (« Synchroniser », « Tout lancer », « Synchroniser N fichiers ») et
 * relaie pause / reprise / arrêt. L'implémentation de l'app (`AndroidSyncLauncher`) passe par un job UIDT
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
 * Planification des synchros automatiques (`WorkSyncScheduler`) : WorkManager périodique avec contraintes
 * Wi-Fi / charge, déclencheur « nouveau fichier » et reprogrammation au démarrage (docs/spec/etape2.md §6.3).
 */
interface SyncScheduler {
    /** (Re)programme le job selon `job.enabled` et `job.triggers` ; annule tout s'il est désactivé ou sans déclencheur. */
    suspend fun schedule(job: Job)

    /** Annule tout pour un job supprimé. */
    suspend fun cancel(jobId: Long)

    /**
     * L'utilisateur a corrigé le stockage qui avait fait échouer la dernière synchro de ce job : une nouvelle part dès que
     * ses contraintes le permettent, une seule fois.
     */
    suspend fun retryAfterFix(jobId: Long) {}

    /** Reprogramme tous les jobs (démarrage de l'app, BOOT_COMPLETED, réglage « Synchronisation » changé). */
    suspend fun rescheduleAll()

    /** Repose les alarmes des jobs à heure fixe (retour dans l'app, heure ou fuseau changés), et lance un passage manqué. */
    suspend fun rearmDaily() {}

    /** Ne fait rien (tests, banc de captures). */
    object None : SyncScheduler {
        override suspend fun schedule(job: Job) {}
        override suspend fun cancel(jobId: Long) {}
        override suspend fun rescheduleAll() {}
    }
}
