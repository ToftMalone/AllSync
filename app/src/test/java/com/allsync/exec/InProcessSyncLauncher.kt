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
