package com.allsync.exec

import android.app.job.JobParameters
import android.app.job.JobService
import android.os.Build
import androidx.annotation.RequiresApi
import com.allsync.data.db.enumOr
import com.allsync.data.model.RunTrigger
import com.allsync.notify.SyncNotifications
import com.allsync.sync.StopReason
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * « Synchroniser » sur Android 14+ : un job de transfert lancé par l'utilisateur (UIDT, docs/spec/etape2.md §6.1).
 * Le système le garde en vie tant qu'il faut (pas de limite de 10 min), avec sa notification ; il peut l'arrêter
 * (réseau perdu, Gestionnaire de tâches) : la synchro est alors interrompue proprement et reprise plus tard.
 */
@RequiresApi(34)
class SyncTransferJobService : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val running = ConcurrentHashMap<Int, Pair<Job, SyncExecution>>()

    override fun onStartJob(params: JobParameters): Boolean {
        val c = appContainer
        val launcher = c.launcher as? AndroidSyncLauncher ?: return false
        val extras = params.extras
        val ids = extras.getLongArray(EXTRA_JOB_IDS)?.toList().orEmpty()
        val triggers = extras.getStringArray(EXTRA_TRIGGERS)?.toList().orEmpty()
        val queue = extras.getBoolean(EXTRA_QUEUE, false)
        val runs = ids.mapIndexed { i, id -> QueuedRun(id, enumOr(triggers.getOrNull(i), RunTrigger.Manual)) }
        if (runs.isEmpty() && !queue) return false

        SyncNotifications.ensureChannels(this)
        val notificationId = if (queue) SyncNotifications.QUEUE_ID else SyncNotifications.progressId(runs.first().jobId)
        setNotification(
            params, notificationId,
            SyncNotifications.preparing(this, null, runs.firstOrNull()?.jobId),
            JOB_END_NOTIFICATION_POLICY_REMOVE,
        )
        val execution = SyncExecution(this, c.database, c.runner, c.registry, launcher, notificationId)
        val job = scope.launch {
            if (queue) launcher.queueExecutorRunning = true
            try {
                execution.runAll(runs, drainLauncherQueue = queue)
            } finally {
                running.remove(params.jobId)
                if (queue) launcher.queueExecutorRunning = false
                // jobFinished d'abord : une synchro ajoutée entre-temps est confiée à un nouvel exécutant.
                jobFinished(params, false)
                if (queue) launcher.redispatchQueued()
            }
        }
        running[params.jobId] = job to execution
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val (job, execution) = running.remove(params.jobId) ?: return false
        val c = appContainer
        val current = execution.current
        val byUser = Build.VERSION.SDK_INT >= 31 && params.stopReason == JobParameters.STOP_REASON_USER
        current?.let { c.registry.requestStop(it.jobId, if (byUser) StopReason.User else StopReason.System) }
        job.cancel()
        val launcher = c.launcher as? AndroidSyncLauncher
        if (byUser) {
            // « Arrêter » du système : celles qui attendaient ne doivent pas repartir au prochain démarrage.
            execution.notStarted().forEach { launcher?.released(it.jobId) }
            return false
        }
        // Arrêt par le système : la synchro en cours (et celles pas encore commencées) reprendront via WorkManager
        // dès que les contraintes le permettent — on ne peut pas reprogrammer un job UIDT depuis l'arrière-plan.
        // Pas encore d'exécution écrite (arrêt au tout début) : rien à reprendre, mais à lancer quand même.
        val currentFresh = current != null && c.registry.runs.value[current.jobId] == null
        val waiting = execution.notStarted()
        val scheduler = (c.scheduler as? WorkSyncScheduler)
        if (scheduler == null || (current == null && waiting.isEmpty())) return current != null || waiting.isNotEmpty()
        appScope.launch {
            current?.let { runCatching { scheduler.enqueueResume(it.jobId, fresh = currentFresh, trigger = it.trigger) } }
            waiting.forEach {
                runCatching { scheduler.enqueueResume(it.jobId, fresh = true, trigger = it.trigger) }
                launcher?.released(it.jobId)
            }
        }
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_JOB_IDS = "job_ids"
        const val EXTRA_TRIGGERS = "triggers"
        const val EXTRA_QUEUE = "queue"
    }
}
