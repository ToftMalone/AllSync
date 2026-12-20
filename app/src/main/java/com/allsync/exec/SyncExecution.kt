package com.allsync.exec

import android.content.Context
import android.util.Log
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.model.RunTrigger
import com.allsync.notify.SyncNotifications
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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

    /**
     * Exécute [initial] puis ce que « Tout lancer » a ajouté à la file du lanceur entre-temps ([drainLauncherQueue]).
     * Renvoie le bilan de chaque synchro lancée.
     */
    suspend fun runAll(initial: List<QueuedRun>, drainLauncherQueue: Boolean): List<SyncOutcome> {
        synchronized(this) { remaining.addAll(initial) }
        val outcomes = mutableListOf<SyncOutcome>()
        while (true) {
            currentCoroutineContext().ensureActive()
            val next = synchronized(this) { remaining.removeFirstOrNull() }
                ?: (if (drainLauncherQueue) launcher.pollQueued() else null)
                ?: break
            if (launcher.consumeStopRequest(next.jobId)) continue
            try {
                runOne(next)?.let { outcomes += it }
            } finally {
                launcher.released(next.jobId)
            }
        }
        return outcomes
    }

    private suspend fun runOne(run: QueuedRun): SyncOutcome? {
        val job = db.jobs().get(run.jobId) ?: return null
        // Processeur et Wi-Fi éveillés pendant la synchro (rendus à la fin, même sur arrêt ou erreur).
        return RunLocks.shared.holding(context) { runJob(run, job.name) }
    }

    private suspend fun runJob(run: QueuedRun, jobName: String): SyncOutcome? = coroutineScope {
        current = run
        val renderer = ProgressRenderer(jobName, run.jobId)
        SyncNotifications.notify(context, notificationId, SyncNotifications.preparing(context, jobName, run.jobId))
        // Pause / Reprendre (depuis l'app ou la notification) : la notification change tout de suite.
        val pauseWatcher = launch {
            registry.runs.map { it[run.jobId]?.paused }.distinctUntilChanged().drop(1).collect { renderer.post(true) }
        }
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
            launcher.detach(run.jobId, work)
            current = null
        }
    }

    /** Met à jour la notification : au plus 1 fois par seconde, et tout de suite à chaque pause / reprise. */
    private inner class ProgressRenderer(private val jobName: String, private val jobId: Long) {
        @Volatile private var last: SyncProgress? = null
        @Volatile private var lastPostAt = 0L

        fun onProgress(p: SyncProgress) {
            last = p
            post(force = false)
        }

        fun post(force: Boolean) {
            val p = last ?: return
            val now = clock()
            if (!force && now - lastPostAt < 1_000) return
            lastPostAt = now
            val paused = registry.control(jobId)?.paused?.value ?: false
            SyncNotifications.notify(context, notificationId, SyncNotifications.progress(context, jobName, p, paused))
        }
    }

    companion object {
        const val TAG = "AllSyncExec"
    }
}
