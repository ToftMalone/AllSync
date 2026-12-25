package com.allsync.exec

import android.content.Context
import android.util.Log
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.model.RunTrigger
import com.allsync.notify.SyncNotifications
import com.allsync.sync.SyncOutcome
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope

/** Une synchro à exécuter par un exécutant (job UIDT, service, worker). */
data class QueuedRun(val jobId: Long, val trigger: RunTrigger)

/**
 * Ce que font en commun le job UIDT et le service au premier plan : exécuter une file de synchros l'une après l'autre,
 * avec une seule notification de premier plan ([notificationId]) mise à jour au plus une fois par seconde (et à
 * chaque pause / reprise), et rattacher chaque exécution au lanceur pour que « Arrêter » l'annule.
 *
 * Les erreurs inattendues d'un job (moteur) n'arrêtent pas la file : elles sont journalisées et le job suivant part.
 */
internal class SyncExecution(
    private val context: Context,
    private val db: AllSyncDatabase,
    private val runner: SyncRunner,
    private val registry: RunRegistry,
    private val launcher: AndroidSyncLauncher,
    private val notificationId: Int,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** La synchro en cours d'exécution (pour `onStopJob` / `onTimeout`). */
    @Volatile
    var current: QueuedRun? = null
        private set

    /** Synchros pas encore commencées (pour les confier à WorkManager si le système arrête l'exécutant). */
    private val remaining = ArrayDeque<QueuedRun>()

    @Synchronized
    fun notStarted(): List<QueuedRun> = remaining.toList()

    /** Retire de la file une synchro pas encore commencée ; faux si elle n'y était pas. */
    @Synchronized
    fun withdraw(jobId: Long): Boolean = remaining.removeAll { it.jobId == jobId }

    /**
     * Exécute [initial] puis ce que « Tout lancer » a ajouté à la file du lanceur entre-temps ([drainLauncherQueue]).
     * Renvoie le bilan de chaque synchro lancée.
     */
    suspend fun runAll(initial: List<QueuedRun>, drainLauncherQueue: Boolean): List<SyncOutcome> {
        synchronized(this) { remaining.addAll(initial) }
        launcher.attach(this)
        try {
            return drain(drainLauncherQueue)
        } finally {
            launcher.detach(this)
        }
    }

    private suspend fun drain(drainLauncherQueue: Boolean): List<SyncOutcome> {
        val outcomes = mutableListOf<SyncOutcome>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = synchronized(this) { remaining.removeFirstOrNull() }
                ?: (if (drainLauncherQueue) launcher.pollQueued() else null)
                ?: break
            if (launcher.consumeStopRequest(next.jobId)) continue
            try {
                runOne(next)?.let { outcomes += it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Synchro du job ${next.jobId} : erreur inattendue", e)
            } finally {
                launcher.released(next.jobId)
            }
        }
        return outcomes
    }

    private suspend fun runOne(run: QueuedRun): SyncOutcome? {
        val job = db.jobs().get(run.jobId) ?: return null
        // Processeur et Wi-Fi éveillés pendant la synchro (rendus à la fin, même sur arrêt ou erreur).
        return RunLocks.shared.holding(context, registry.pausedFlow(run.jobId)) { runJob(run, job.name) }
    }

    private suspend fun runJob(run: QueuedRun, jobName: String): SyncOutcome? = supervisorScope {
        // supervisorScope : une erreur du moteur est rendue par await() ci-dessous, sans emporter la file ni l'app.
        current = run
        val renderer = ProgressRenderer(context, registry, run.jobId, jobName, notificationId, clock)
        SyncNotifications.notify(context, notificationId, SyncNotifications.preparing(context, jobName, run.jobId))
        val pauseWatcher = renderer.watchPause(this)
        val work = async {
            runner.run(run.jobId, run.trigger, launcher.takePlan(run.jobId)) { p -> renderer.onProgress(p) }
        }
        launcher.attach(run.jobId, work)
        try {
            work.await()
        } catch (e: CancellationException) {
            // « Arrêter » annule seulement cette synchro : la file continue si l'exécutant, lui, n'est pas arrêté.
            currentCoroutineContext().ensureActive()
            null
        } catch (e: Exception) {
            Log.w(TAG, "Synchro du job ${run.jobId} : erreur inattendue", e)
            null
        } finally {
            pauseWatcher.cancel()
            renderer.close()
            launcher.detach(run.jobId, work)
            current = null
        }
    }

    companion object {
        const val TAG = "AllSyncExec"
    }
}
