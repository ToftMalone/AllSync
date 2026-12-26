package com.allsync.data.fake

import com.allsync.alerts.AlertRules
import com.allsync.data.AllSyncRepository
import com.allsync.data.HistoryCsv
import com.allsync.data.SecretNotSavedException
import com.allsync.data.config.ImportResult
import com.allsync.data.model.Alert
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.FileError
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.PermissionState
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.needsSecretAgain
import com.allsync.data.model.StorageTestResult
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import com.allsync.data.model.ActivityDirection
import com.allsync.data.model.ActivityItem
import com.allsync.data.model.Analysis
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.FinishedRun
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.JobStatus
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncRun
import com.allsync.util.AppClock
import com.allsync.sync.RunState
import java.io.IOException
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Données fictives de l'étape 1 (valeurs des maquettes, voir [FakeData]) et simulateur de synchro (SPEC 10.A, Q15) :
 * une synchro avance d'environ 1 % par seconde, peut être mise en pause et reprise, et à 100 % devient une ligne
 * d'historique (émise dans [finishedRuns]). La synchro de Documents tourne déjà à 62 % au lancement.
 *
 * @param scope portée des synchros simulées (celle de l'application).
 * @param clock heure courante, remplaçable dans les tests.
 * @param tickMillis durée d'un pas de 1 %.
 */
class FakeRepository(
    private val scope: CoroutineScope,
    private val clock: () -> LocalDateTime = AppClock::now,
    private val tickMillis: Long = 1_000L,
    startDocumentsRun: Boolean = true,
    private val scenario: FakeScenario = FakeScenario.Step1,
) : AllSyncRepository {
    private val ids = AtomicLong(1_000)
    private val runIds = AtomicLong(FakeIds.RUN_DOCUMENTS_EN_COURS + 1)
    private val random = Random(42)

    private val initial = clock().let { now ->
        FakeData.forScenario(scenario, now, FakeData.storages(now), FakeData.jobs(now), FakeData.history(now))
    }

    private val _storages = MutableStateFlow(initial.first)
    override val storages: StateFlow<List<Storage>> = _storages.asStateFlow()

    private val _jobs = MutableStateFlow(initial.second)
    override val jobs: StateFlow<List<Job>> = _jobs.asStateFlow()

    private val _history = MutableStateFlow(initial.third)
    override val history: StateFlow<List<HistoryEntry>> = _history.asStateFlow()

    private val _runsThisMonth = MutableStateFlow(FakeData.RUNS_THIS_MONTH)
    override val runsThisMonth: StateFlow<Int> = _runsThisMonth.asStateFlow()

    private val _runs = MutableStateFlow<Map<Long, SyncRun>>(emptyMap())
    override val runs: StateFlow<Map<Long, SyncRun>> = _runs.asStateFlow()

    private val _finishedRuns = MutableSharedFlow<FinishedRun>(extraBufferCapacity = 8)
    override val finishedRuns: SharedFlow<FinishedRun> = _finishedRuns.asSharedFlow()

    private val _analyses = MutableStateFlow<Map<Long, Analysis>>(emptyMap())
    override val analyses: StateFlow<Map<Long, Analysis>> = _analyses.asStateFlow()

    private val folders = ConcurrentHashMap(FakeData.folders(clock()))

    private val _permissions = MutableStateFlow(PermissionState())
    override val permissions: StateFlow<PermissionState> = _permissions.asStateFlow()

    private val _analysisErrors = MutableStateFlow<Map<Long, StorageTestResult.Failed>>(emptyMap())
    override val analysisErrors: StateFlow<Map<Long, StorageTestResult.Failed>> = _analysisErrors.asStateFlow()

    private fun summary() = AlertRules.summary(
        clock(), _jobs.value, _storages.value, _history.value, _permissions.value, _runs.value.keys,
    )

    override val dashboard: StateFlow<DashboardSummary> =
        combine(_jobs, _storages, _history, _permissions, _runs) { _, _, _, _, _ -> summary() }
            .stateIn(scope, SharingStarted.Eagerly, summary())

    override val alerts: StateFlow<List<Alert>> =
        dashboard.map { it.alerts }.stateIn(scope, SharingStarted.Eagerly, dashboard.value.alerts)

    /** Avancement exact de chaque synchro (en %, pour des pas de 1 % même quand 1 % n'est pas un nombre entier de fichiers). */
    private val percents = ConcurrentHashMap<Long, Float>()
    private val plans = ConcurrentHashMap<Long, RunPlan>()
    private val tickers = ConcurrentHashMap<Long, CoroutineJob>()

    init {
        // Les analyses de la maquette sont prêtes pour les jobs qui en montrent une.
        _analyses.value = listOf(FakeIds.JOB_PHOTOS, FakeIds.JOB_SAUVEGARDES).associateWith { FakeData.analysis(it, clock(), scenario) }
        if (startDocumentsRun && scenario != FakeScenario.AllGood) {
            val run = FakeData.documentsRun(clock())
            begin(run, FakeData.documentsPlan)
        }
    }

    override fun storage(id: Long): Storage? = _storages.value.firstOrNull { it.id == id }
    override fun job(id: Long): Job? = _jobs.value.firstOrNull { it.id == id }
    override fun historyEntry(runId: Long): HistoryEntry? = _history.value.firstOrNull { it.runId == runId }

    /** Coffre en panne : les stockages s'enregistrent sans leur mot de passe. */
    @Volatile var vaultBroken = false

    override suspend fun saveStorage(storage: Storage, secret: StorageSecret?): Long {
        val id = if (storage.id == 0L) ids.incrementAndGet() else storage.id
        val saved = storage.copy(id = id)
        _storages.update { list -> if (list.any { it.id == id }) list.map { if (it.id == id) saved else it } else list + saved }
        if (vaultBroken) throw SecretNotSavedException(id, IOException("coffre en panne"))
        return id
    }

    override suspend fun deleteStorage(id: Long): Boolean {
        if (_jobs.value.any { it.uses(id) }) return false
        _storages.update { list -> list.filterNot { it.id == id } }
        return true
    }

    override suspend fun testStorage(storage: Storage, secret: StorageSecret?): StorageTestResult {
        delay(600)
        val known = _storages.value.firstOrNull { it.id == storage.id }
        if (known != null && secret == null && storage.needsSecretAgain(known)) return StorageTestResult.RetypeSecret
        return if (known?.status == StorageStatus.Offline) StorageTestResult.Failed(StorageError.Unreachable())
        else StorageTestResult.Ok(known?.freeBytes, known?.totalBytes)
    }

    override fun refreshStorages() {}

    override fun ignoreAlert(alert: Alert) {
        if (alert !is Alert.StorageUnreachable) return
        _storages.update { list -> list.map { if (it.id == alert.storageId) it.copy(alertIgnoredAt = clock()) else it } }
    }

    override suspend fun duplicateJob(id: Long, name: String): Long = saveJob(
        checkNotNull(job(id)).copy(
            id = 0, name = name, status = JobStatus.Idle, lastRunAt = null, lastRunId = null, pendingConflicts = 0,
            nextRunAt = null, enabled = false,
        ),
    )

    override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long {
        val id = if (job.id == 0L) ids.incrementAndGet() else job.id
        // Comme le vrai dépôt : un dossier distant sur un stockage réseau et un dossier local sur le téléphone.
        val phone = { sid: Long -> _storages.value.firstOrNull { it.id == sid }?.isPhone }
        val invalid = when (phone(job.remote.storageId) to phone(job.local.storageId)) {
            false to true -> null
            true to true -> JobInvalidReason.BothOnPhone
            false to false -> JobInvalidReason.BothRemote
            else -> job.invalidReason
        }
        val saved = job.copy(id = id, invalidReason = invalid, enabled = job.enabled && invalid == null).let {
            if (!it.options.encrypt || encryptionPassword != null) it.copy(encryptionPasswordMissing = false) else it
        }
        _jobs.update { list -> if (list.any { it.id == id }) list.map { if (it.id == id) saved else it } else list + saved }
        return id
    }

    override suspend fun deleteJob(id: Long) {
        stopSync(id)
        _jobs.update { list -> list.filterNot { it.id == id } }
    }

    override suspend fun setJobEnabled(id: Long, enabled: Boolean) = updateJob(id) { it.copy(enabled = enabled && it.isValid) }

    override fun analyze(jobId: Long) {
        val analysis = FakeData.analysis(jobId, clock(), scenario)
        // « … puis supprimer » : les fichiers à copier sont des déplacements (comptés à part dans l'Analyse).
        val moves = job(jobId)?.method?.deletesAfterTransfer == true
        _analyses.update { it + (jobId to if (moves) analysis.copy(toMove = analysis.toCopy) else analysis) }
    }

    override fun resolveConflict(jobId: Long, conflictId: Long, choice: ConflictChoice?) {
        _analyses.update { all ->
            val analysis = all[jobId] ?: return@update all
            all + (jobId to analysis.copy(conflicts = analysis.conflicts.map { if (it.id == conflictId) it.copy(choice = choice) else it }))
        }
    }

    override fun resolveAllConflicts(jobId: Long, choice: ConflictChoice) {
        _analyses.update { all ->
            val analysis = all[jobId] ?: return@update all
            all + (jobId to analysis.copy(conflicts = analysis.conflicts.map { if (it.choice == null) it.copy(choice = choice) else it }))
        }
    }

    override suspend fun fileErrors(runId: Long): List<FileError> {
        val entry = historyEntry(runId) ?: return emptyList()
        return (1..entry.errors).map { i ->
            FileError("IMG_20261219_${"%04d".format(i)}.jpg", entry.mainErrorKind ?: FileErrorKind.AccessDenied)
        }
    }

    override suspend fun runState(runId: Long): RunState = when {
        _runs.value.values.any { it.runId == runId } -> RunState.Running
        historyEntry(runId) != null -> RunState.Success
        else -> RunState.Cancelled
    }

    override fun startSync(jobId: Long, fromAnalysis: Boolean): Long {
        _runs.value[jobId]?.let { return it.runId }
        val job = job(jobId) ?: error("Job $jobId inconnu")
        val analysis = _analyses.value[jobId]
        val plan = RunPlan(
            sentShare = when (job.method.direction) {
                SyncDirection.TwoWay -> 0.5f
                SyncDirection.Send -> 1f
                SyncDirection.Receive -> 0f
            },
            sentFileBytes = 1_500_000,
            receivedFileBytes = 1_500_000,
            unchanged = analysis?.identical ?: 900,
        )
        val total = analysis?.filesToSync ?: 120
        val run = SyncRun(
            runId = runIds.getAndIncrement(),
            jobId = jobId,
            startedAt = clock(),
            totalFiles = total,
            doneFiles = 0,
            sentFiles = 0,
            receivedFiles = 0,
            conflicts = 0,
            bytesPerSecond = 12_400_000,
            sourceFiles = total + plan.unchanged,
            sourceBytes = (total + plan.unchanged) * plan.sentFileBytes,
            destinationBytes = plan.unchanged * plan.sentFileBytes,
        )
        begin(run, plan)
        return run.runId
    }

    override fun pauseSync(jobId: Long) = _runs.update { runs -> runs[jobId]?.let { runs + (jobId to it.copy(paused = true)) } ?: runs }

    override fun resumeSync(jobId: Long) = _runs.update { runs -> runs[jobId]?.let { runs + (jobId to it.copy(paused = false)) } ?: runs }

    override fun stopSync(jobId: Long) {
        tickers.remove(jobId)?.cancel()
        val run = _runs.value[jobId] ?: return
        _runs.update { it - jobId }
        percents.remove(run.runId)
        plans.remove(run.runId)
        updateJob(jobId) { it.copy(status = if (it.pendingConflicts > 0) JobStatus.Conflicts else if (it.lastRunId != null) JobStatus.Ok else JobStatus.Idle) }
    }

    override fun startAll() {
        _jobs.value.filter { it.id !in _runs.value }.forEach { startSync(it.id) }
    }

    override suspend fun listFolder(storageId: Long, path: String): List<FolderEntry> {
        delay(150)
        val entries = folders[storageId to path.trimEnd('/').ifEmpty { "/" }].orEmpty()
        return entries.sortedWith(compareByDescending<FolderEntry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    override suspend fun createFolder(storageId: Long, parent: String, name: String): String {
        val clean = name.trim()
        if (clean.isEmpty() || '/' in clean) throw StorageException(StorageError.NameNotAllowed(clean))
        val key = storageId to parent.trimEnd('/').ifEmpty { "/" }
        val path = StoragePaths.join(parent, clean)
        if (folders[key].orEmpty().any { it.name == clean }) throw StorageException(StorageError.AlreadyExists(path))
        folders[key] = folders[key].orEmpty() + FolderEntry(clean, isDirectory = true, itemCount = 0, modifiedAt = clock())
        folders[storageId to path] = emptyList()
        return path
    }

    override suspend fun exportConfig(): String = "{\"format\":\"allsync-config\",\"version\":1}"

    override suspend fun importConfig(json: String): ImportResult = ImportResult(0, 0, emptyList())

    override fun historyCsv(entries: List<HistoryEntry>): String =
        HistoryCsv.build(entries, _jobs.value.associateBy { it.id })

    override fun discoverDevices(): Flow<List<DiscoveredDevice>> = flow {
        emit(emptyList())
        FakeData.devices.indices.forEach { i ->
            delay(900)
            emit(FakeData.devices.take(i + 1))
        }
    }

    // ---- Simulateur ----------------------------------------------------------------------------------------------

    private fun begin(run: SyncRun, plan: RunPlan) {
        percents[run.runId] = run.doneFiles * 100f / run.totalFiles.coerceAtLeast(1)
        plans[run.runId] = plan
        _runs.update { it + (run.jobId to run) }
        updateJob(run.jobId) { it.copy(status = JobStatus.Running) }
        tickers[run.jobId] = scope.launch {
            while (isActive) {
                delay(tickMillis)
                val current = _runs.value[run.jobId] ?: break
                if (current.paused) continue
                if (!step(current)) break
            }
        }
    }

    /** Un pas de 1 % ; faux quand la synchro est finie. */
    private fun step(run: SyncRun): Boolean {
        val plan = plans[run.runId] ?: return false
        val percent = ((percents[run.runId] ?: 0f) + 1f).coerceAtMost(100f)
        percents[run.runId] = percent
        val done = if (percent >= 100f) run.totalFiles else (run.totalFiles * percent / 100f).roundToInt().coerceAtMost(run.totalFiles)
        val newFiles = done - run.doneFiles
        // Les fichiers envoyés suivent la part prévue ; le reste est reçu.
        val sentTarget = (done * plan.sentShare).roundToInt()
        val sent = sentTarget.coerceIn(run.sentFiles, run.sentFiles + newFiles)
        val received = done - sent
        val activity = if (newFiles > 0) {
            val direction = if (sent > run.sentFiles) ActivityDirection.Sent else ActivityDirection.Received
            val name = FakeData.activityNames[(run.activity.size + done) % FakeData.activityNames.size]
            val size = if (direction == ActivityDirection.Sent) plan.sentFileBytes else plan.receivedFileBytes
            (listOf(ActivityItem(ids.incrementAndGet(), name, direction, size)) + run.activity).take(MAX_ACTIVITY)
        } else run.activity
        // Débit qui varie un peu, autour de 12,4 Mo/s.
        val rate = (12_400_000 * (0.9 + 0.2 * random.nextDouble())).toLong()
        val next = run.copy(doneFiles = done, sentFiles = sent, receivedFiles = received, bytesPerSecond = rate, activity = activity)
        if (done >= run.totalFiles) {
            finish(next, plan)
            return false
        }
        _runs.update { it + (run.jobId to next) }
        return true
    }

    private fun finish(run: SyncRun, plan: RunPlan) {
        val now = clock()
        val entry = HistoryEntry(
            runId = run.runId,
            jobId = run.jobId,
            at = now,
            duration = Duration.between(run.startedAt, now).coerceAtLeast(Duration.ZERO),
            outcome = if (run.conflicts > 0) RunOutcome.Conflicts else RunOutcome.Success,
            sent = run.sentFiles,
            sentBytes = run.sentFiles * plan.sentFileBytes,
            received = run.receivedFiles,
            receivedBytes = run.receivedFiles * plan.receivedFileBytes,
            conflicts = run.conflicts,
            unchanged = plan.unchanged,
        )
        _history.update { listOf(entry) + it }
        _runsThisMonth.update { it + 1 }
        _runs.update { it - run.jobId }
        _analyses.update { it - run.jobId }
        percents.remove(run.runId)
        plans.remove(run.runId)
        tickers.remove(run.jobId)
        updateJob(run.jobId) {
            it.copy(
                status = if (run.conflicts > 0) JobStatus.Conflicts else JobStatus.Ok,
                pendingConflicts = run.conflicts,
                lastRunAt = now,
                lastRunId = run.runId,
                nextRunAt = it.triggers.takeIf { t -> t.scheduled }?.let { t -> now.plusMinutes(t.interval.minutes) },
            )
        }
        _finishedRuns.tryEmit(FinishedRun(run.jobId, run.runId))
    }

    private fun updateJob(id: Long, transform: (Job) -> Job) =
        _jobs.update { list -> list.map { if (it.id == id) transform(it) else it } }

    private companion object {
        /** Lignes gardées dans « Activité ». */
        const val MAX_ACTIVITY = 20
    }
}
