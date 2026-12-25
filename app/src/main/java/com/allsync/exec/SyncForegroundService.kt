package com.allsync.exec

import android.app.ForegroundServiceStartNotAllowedException
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.util.Log
import com.allsync.data.db.enumOr
import com.allsync.data.model.RunTrigger
import com.allsync.notify.SyncNotifications
import com.allsync.sync.StopReason
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * « Synchroniser » quand le job UIDT n'est pas possible (Android 12–13, job sans réseau, job UIDT refusé) : service
 * au premier plan de type `dataSync` avec la notification de progression (docs/spec/etape2.md §6.1).
 *
 * Android 15+ limite ce type à 6 h par 24 h : [onTimeout] arrête proprement la synchro (état Interrupted) et la
 * confie à WorkManager pour la reprise.
 */
class SyncForegroundService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var worker: Job? = null
    private var execution: SyncExecution? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val c = appContainer
        val launcher = c.launcher as? AndroidSyncLauncher
        val ids = intent?.getLongArrayExtra(EXTRA_JOB_IDS)?.toList().orEmpty()
        val triggers = intent?.getStringArrayExtra(EXTRA_TRIGGERS)?.toList().orEmpty()
        val runs = ids.mapIndexed { i, id -> QueuedRun(id, enumOr(triggers.getOrNull(i), RunTrigger.Manual)) }
        SyncNotifications.ensureChannels(this)
        // Le premier plan est pris tout de suite (5 s au plus après startForegroundService).
        try {
            startForeground(
                SyncNotifications.QUEUE_ID, SyncNotifications.preparing(this, null, null),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        } catch (e: RuntimeException) {
            Log.w(SyncExecution.TAG, "Premier plan refusé", e)
            if (worker?.isActive == true) {
                // Une synchro tourne déjà ici : les nouvelles la suivent.
                launcher?.enqueueForService(runs)
                return START_NOT_STICKY
            }
            // Comme quand le service lui-même est refusé : WorkManager, plutôt que de perdre la demande.
            val scheduler = c.scheduler as? WorkSyncScheduler
            if (scheduler != null) appScope.launch {
                for (r in runs) {
                    launcher?.released(r.jobId)
                    if (launcher?.consumeStopRequest(r.jobId) == true) continue
                    runCatching { scheduler.enqueueNow(r.jobId, r.trigger) }
                }
            }
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (launcher == null || intent == null) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        // Tout passe par la file du lanceur : une demande arrivée pendant une synchro part juste après.
        launcher.enqueueForService(runs)
        if (worker?.isActive != true) {
            val exec = SyncExecution(this, c.database, c.runner, c.registry, launcher, SyncNotifications.QUEUE_ID)
            execution = exec
            // La boucle et sa fin tournent sur le fil principal, comme onStartCommand : une demande arrivée pendant la
            // dernière synchro est soit vue par la boucle, soit lancée par un nouveau travailleur, jamais perdue.
            worker = scope.launch(Dispatchers.Main.immediate) {
                launcher.queueExecutorRunning = true
                try {
                    do {
                        withContext(Dispatchers.Default) { exec.runAll(emptyList(), drainLauncherQueue = true) }
                    } while (isActive && launcher.hasQueued())
                } finally {
                    launcher.queueExecutorRunning = false
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15+ : limite de durée du type dataSync atteinte. Il faut s'arrêter dans les secondes qui suivent. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        val c = appContainer
        val exec = execution
        val current = exec?.current
        current?.let { c.registry.requestStop(it.jobId, StopReason.System) }
        val launcher = c.launcher as? AndroidSyncLauncher
        // Chaque synchro à confier, et si elle n'avait pas commencé (aucune exécution à reprendre).
        val leftovers = buildList {
            current?.let { add(it to (c.registry.runs.value[it.jobId] == null)) }
            exec?.notStarted()?.forEach { add(it to true) }
            while (true) add((launcher?.pollQueued() ?: break) to true)
        }
        worker?.cancel()
        val scheduler = c.scheduler as? WorkSyncScheduler
        if (scheduler != null) appScope.launch {
            leftovers.forEach { (r, fresh) ->
                runCatching { scheduler.enqueueResume(r.jobId, fresh = fresh, trigger = r.trigger) }
                launcher?.released(r.jobId)
            }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun stopIfIdle() {
        if (worker?.isActive != true) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    companion object {
        private const val EXTRA_JOB_IDS = "com.allsync.extra.JOB_IDS"
        private const val EXTRA_TRIGGERS = "com.allsync.extra.TRIGGERS"

        /** Démarre le service pour [runs] ; faux si Android refuse (app en arrière-plan). */
        fun start(context: Context, runs: List<QueuedRun>): Boolean {
            val intent = Intent(context, SyncForegroundService::class.java)
                .putExtra(EXTRA_JOB_IDS, runs.map { it.jobId }.toLongArray())
                .putExtra(EXTRA_TRIGGERS, runs.map { it.trigger.name }.toTypedArray())
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: ForegroundServiceStartNotAllowedException) {
                Log.w(SyncExecution.TAG, "Service au premier plan refusé", e)
                false
            } catch (e: SecurityException) {
                Log.w(SyncExecution.TAG, "Service au premier plan refusé", e)
                false
            }
        }
    }
}
