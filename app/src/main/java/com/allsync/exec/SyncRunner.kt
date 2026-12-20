package com.allsync.exec

import com.allsync.data.model.RunTrigger
import com.allsync.sync.RunState
import com.allsync.sync.SyncEngine
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncPlan
import com.allsync.sync.SyncProgress
import com.allsync.sync.SyncRequest
import kotlinx.coroutines.CancellationException

/**
 * Ce que fait chaque exécutant (job UIDT, service au premier plan, worker WorkManager, tests) pour lancer une synchro :
 * réserver le job dans [registry], lancer le moteur, publier l'avancement, notifier la fin, libérer le job.
 */
class SyncRunner(
    private val engine: SyncEngine,
    private val registry: RunRegistry,
    private val notifier: SyncNotifier,
) {
    /**
     * Exécute la synchro de [jobId] dans la coroutine appelante. Renvoie null si le job tourne déjà. L'annulation de la
     * coroutine arrête la synchro (raison lue dans `RunControl.stopReason`, mise par [RunRegistry.requestStop] ou par
     * l'exécutant avant d'annuler) et se propage.
     *
     * @param onProgress pour la notification de l'exécutant (en plus de [registry]).
     */
    suspend fun run(
        jobId: Long,
        trigger: RunTrigger,
        plan: SyncPlan? = null,
        onProgress: (SyncProgress) -> Unit = {},
    ): SyncOutcome? {
        val control = registry.tryStart(jobId) ?: return null
        var outcome: SyncOutcome? = null
        try {
            outcome = engine.run(SyncRequest(jobId, trigger, plan), control) { p ->
                registry.update(p)
                onProgress(p)
            }
            notifier.onFinished(outcome)
            return outcome
        } catch (e: CancellationException) {
            throw e
        } finally {
            registry.finish(jobId, outcome)
        }
    }
}

/** Notifications de fin (« Notifier à la fin », Réglages › Conflits et erreurs). Lot D. */
fun interface SyncNotifier {
    /** Appelé après chaque exécution, même réussie : à l'implémentation de décider selon le job et les réglages. */
    suspend fun onFinished(outcome: SyncOutcome)

    companion object {
        val None = SyncNotifier { }
    }
}

/** Vrai si l'exécution doit être relancée plus tard toute seule (échec passager ou interruption système). */
val SyncOutcome.shouldRetry: Boolean
    get() = state == RunState.Interrupted ||
        (state == RunState.Failed && failure is com.allsync.data.model.RunFailure.StorageUnreachable)
