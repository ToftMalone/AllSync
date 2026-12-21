package com.allsync.exec

import com.allsync.data.model.FinishedRun
import com.allsync.data.model.SyncRun
import com.allsync.sync.RunControl
import com.allsync.sync.StopReason
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncProgress
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

/**
 * Les synchros en cours dans le processus : une seule à la fois par job, avec ses commandes ([RunControl]) et son
 * avancement pour l'interface et la notification. Partagé par tous les exécutants (job UIDT, service, worker).
 */
class RunRegistry {
    private val controls = HashMap<Long, RunControl>()

    private val _runs = MutableStateFlow<Map<Long, SyncRun>>(emptyMap())

    /** Synchros en cours, par id de job (= `AllSyncRepository.runs`). */
    val runs: StateFlow<Map<Long, SyncRun>> = _runs.asStateFlow()

    private val _finished = MutableSharedFlow<FinishedRun>(extraBufferCapacity = 16)

    /** Synchros terminées (dans l'historique), pour remplacer Synchro en cours par Synchro terminée. */
    val finished: SharedFlow<FinishedRun> = _finished.asSharedFlow()

    /** Réserve le job ; null s'il tourne déjà. */
    @Synchronized
    fun tryStart(jobId: Long): RunControl? {
        if (jobId in controls) return null
        return RunControl().also { controls[jobId] = it }
    }

    @Synchronized
    fun control(jobId: Long): RunControl? = controls[jobId]

    @Synchronized
    fun isRunning(jobId: Long): Boolean = jobId in controls

    /** La synchro du job est-elle en pause ? (faux quand elle ne tourne pas) */
    fun pausedFlow(jobId: Long): Flow<Boolean> = runs.map { it[jobId]?.paused ?: false }.distinctUntilChanged()

    fun pause(jobId: Long) {
        control(jobId)?.pause()
        _runs.update { m -> m[jobId]?.let { m + (jobId to it.copy(paused = true)) } ?: m }
    }

    fun resume(jobId: Long) {
        control(jobId)?.resume()
        _runs.update { m -> m[jobId]?.let { m + (jobId to it.copy(paused = false)) } ?: m }
    }

    /** Note l'arrêt demandé ; l'exécutant annule ensuite la coroutine du moteur. */
    fun requestStop(jobId: Long, reason: StopReason) {
        control(jobId)?.requestStop(reason)
    }

    /** Avancement reçu du moteur. */
    fun update(progress: SyncProgress) {
        val paused = control(progress.jobId)?.paused?.value ?: false
        _runs.update { it + (progress.jobId to progress.toSyncRun(paused)) }
    }

    /** Libère le job ; émet [finished] si l'exécution est dans l'historique. */
    fun finish(jobId: Long, outcome: SyncOutcome?) {
        synchronized(this) { controls.remove(jobId) }
        _runs.update { it - jobId }
        if (outcome != null && outcome.state.finished) _finished.tryEmit(FinishedRun(jobId, outcome.runId))
    }
}

/** Conversion vers le modèle de l'interface. */
fun SyncProgress.toSyncRun(paused: Boolean) = SyncRun(
    runId = runId,
    jobId = jobId,
    startedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(startedAt), ZoneId.systemDefault()),
    totalFiles = totalFiles,
    doneFiles = doneFiles,
    sentFiles = sentFiles,
    receivedFiles = receivedFiles,
    conflicts = conflicts,
    bytesPerSecond = bytesPerSecond,
    sourceFiles = sourceFiles,
    sourceBytes = sourceBytes,
    destinationBytes = destinationBytes,
    paused = paused,
    activity = recent,
    phase = phase,
    deletedFiles = deletedFiles,
    errors = errors,
    totalBytes = totalBytes,
    doneBytes = doneBytes,
)
