package com.allsync.exec

import com.allsync.data.model.RunTrigger
import com.allsync.sync.StopReason
import com.allsync.sync.SyncPlan
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.launch

/**
 * Lanceur sans service, pour les tests : la synchro tourne dans [scope].
 */
class InProcessSyncLauncher(
    private val scope: CoroutineScope,
    private val runner: SyncRunner,
    private val registry: RunRegistry,
    private val abandon: suspend (Long) -> Unit = {},
) : SyncLauncher {
    private val jobs = ConcurrentHashMap<Long, CoroutineJob>()

    override fun start(jobId: Long, trigger: RunTrigger, plan: SyncPlan?) {
        if (registry.isRunning(jobId) || jobs[jobId]?.isActive == true) return
        registry.letGo(jobId)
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
    override fun resume(jobId: Long) =
        if (!registry.isRunning(jobId) && registry.isPaused(jobId)) start(jobId) else registry.resume(jobId)

    override fun stop(jobId: Long) {
        registry.requestStop(jobId, StopReason.User)
        val held = registry.forgetPause(jobId)
        jobs[jobId]?.cancel()
        if (held && registry.tryStart(jobId) != null) {
            scope.launch {
                try {
                    abandon(jobId)
                } finally {
                    registry.finish(jobId, null)
                }
            }
        }
    }

    /** Android arrête l'exécutant (limite de durée, réseau perdu). */
    fun cutBySystem(jobId: Long) {
        registry.requestStop(jobId, StopReason.System)
        jobs[jobId]?.cancel()
    }
}
