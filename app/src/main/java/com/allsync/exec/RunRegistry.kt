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
 *
 * Il garde aussi les pauses de l'utilisateur ([pausedJobs]) : une synchro en pause que le système arrête reste en pause.
 * Tant que la pause est là, [tryStart] refuse le job : rien ne la relance à la place de l'utilisateur.
 */
class RunRegistry(private val pausedJobs: PausedJobs = PausedJobs.InMemory) {
    private val controls = HashMap<Long, RunControl>()

    private val _held = MutableStateFlow(pausedJobs.all().associateWith { true })

    /**
     * Jobs retenus par une pause, qu'ils tournent encore ou non : vrai = en pause ; faux = « Reprendre » (ou une synchro
     * lancée à la main) l'a levée, et la synchro n'a pas encore redémarré.
     */
    val held: StateFlow<Map<Long, Boolean>> = _held.asStateFlow()

    private val _runs = MutableStateFlow<Map<Long, SyncRun>>(emptyMap())

    /** Synchros en cours, par id de job (= `AllSyncRepository.runs`). */
    val runs: StateFlow<Map<Long, SyncRun>> = _runs.asStateFlow()

    private val _finished = MutableSharedFlow<FinishedRun>(extraBufferCapacity = 16)

    /** Synchros terminées (dans l'historique), pour remplacer Synchro en cours par Synchro terminée. */
    val finished: SharedFlow<FinishedRun> = _finished.asSharedFlow()

    /** Réserve le job ; null s'il tourne déjà ou si l'utilisateur l'a mis en pause. */
    @Synchronized
    fun tryStart(jobId: Long): RunControl? {
        if (jobId in controls || isPaused(jobId)) return null
        return RunControl().also { controls[jobId] = it }
    }

    @Synchronized
    fun control(jobId: Long): RunControl? = controls[jobId]

    @Synchronized
    fun isRunning(jobId: Long): Boolean = jobId in controls

    /** La synchro du job est-elle en pause ? (faux quand elle ne tourne pas) */
    fun pausedFlow(jobId: Long): Flow<Boolean> = runs.map { it[jobId]?.paused ?: false }.distinctUntilChanged()

    /** L'utilisateur a mis ce job en pause et ne l'a pas repris, même si sa synchro ne tourne plus. */
    fun isPaused(jobId: Long): Boolean = _held.value[jobId] == true

    @Synchronized
    fun pause(jobId: Long) {
        if (jobId !in controls && jobId !in _held.value) return
        pausedJobs.add(jobId)
        _held.update { it + (jobId to true) }
        control(jobId)?.pause()
        _runs.update { m -> m[jobId]?.let { m + (jobId to it.copy(paused = true)) } ?: m }
    }

    @Synchronized
    fun resume(jobId: Long) {
        forgetPause(jobId)
        control(jobId)?.resume()
        _runs.update { m -> m[jobId]?.let { m + (jobId to it.copy(paused = false)) } ?: m }
    }

    /** Lève la pause d'une synchro qui ne tourne plus, sur le point d'être relancée par l'utilisateur. */
    @Synchronized
    fun letGo(jobId: Long) {
        if (!isPaused(jobId)) return
        pausedJobs.remove(jobId)
        _held.update { it + (jobId to false) }
    }

    /** Oublie la pause du job, ou l'attente de sa reprise ; faux s'il n'y en avait pas. */
    @Synchronized
    fun forgetPause(jobId: Long): Boolean {
        val paused = _held.value[jobId] ?: return false
        if (paused) pausedJobs.remove(jobId)
        _held.update { it - jobId }
        return true
    }

    /** La relance demandée n'aura pas lieu ici (synchro sautée, ou confiée à WorkManager). */
    @Synchronized
    fun notResuming(jobId: Long) {
        if (jobId !in controls && _held.value[jobId] == false) _held.update { it - jobId }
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

    /**
     * Libère le job ; émet [finished] si l'exécution est dans l'historique. La pause ne survit que si la synchro a été
     * coupée (système, connexion perdue) : finie ou arrêtée par l'utilisateur, il n'y a plus rien à reprendre.
     */
    fun finish(jobId: Long, outcome: SyncOutcome?) {
        synchronized(this) {
            val control = controls.remove(jobId)
            val over = control?.stopReason == StopReason.User || outcome != null && !outcome.shouldRetry
            if (over || _held.value[jobId] == false) forgetPause(jobId)
        }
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
