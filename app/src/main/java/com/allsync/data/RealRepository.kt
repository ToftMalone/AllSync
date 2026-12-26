package com.allsync.data

import com.allsync.alerts.AlertRules
import com.allsync.data.config.ConfigTransfer
import com.allsync.data.config.ImportResult
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.ConflictDao
import com.allsync.data.db.DELETIONS_APPROVED
import com.allsync.data.db.DELETIONS_TO_REVIEW
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.db.endpointsDiffer
import com.allsync.data.db.runFailureOf
import com.allsync.data.db.runState
import com.allsync.data.db.targetDiffers
import com.allsync.data.db.toEntity
import com.allsync.data.db.toEpochMs
import com.allsync.data.db.toFileError
import com.allsync.data.db.toHistoryEntry
import com.allsync.data.db.toLocalDateTime
import com.allsync.data.db.toModel
import com.allsync.data.db.toSyncRun
import com.allsync.data.model.Alert
import com.allsync.data.model.Analysis
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.DeletedFile
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.FileError
import com.allsync.data.model.FinishedRun
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.JobStatus
import com.allsync.data.model.PermissionState
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.RunFailure
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.StorageType
import com.allsync.data.model.keepingPin
import com.allsync.data.model.needsSecretAgain
import com.allsync.data.model.SyncRun
import com.allsync.discovery.DeviceDiscovery
import com.allsync.exec.RunRegistry
import com.allsync.exec.SyncLauncher
import com.allsync.exec.SyncScheduler
import com.allsync.secrets.SecretStore
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.crypt.CryptKeys
import com.allsync.storage.crypt.CryptStorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import com.allsync.storage.StorageSecret
import com.allsync.storage.webdav.DigestMemory
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.RunState
import com.allsync.sync.SyncEngine
import com.allsync.sync.SyncPlan
import com.allsync.system.SystemStatus
import com.allsync.util.AppClock
import java.io.IOException
import androidx.room3.withWriteTransaction
import java.security.GeneralSecurityException
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Le dépôt de l'app : Room pour les données, le moteur pour l'analyse, le lanceur pour les synchros, le planificateur
 * pour l'arrière-plan (docs/spec/etape2.md §2.3). Tout ce qui dépend d'un autre lot passe par une interface.
 *
 * @param phoneStorageName nom du stockage « Téléphone » créé au premier lancement.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RealRepository(
    private val scope: CoroutineScope,
    private val db: AllSyncDatabase,
    private val secrets: SecretStore,
    private val clients: StorageClientFactory,
    private val engine: SyncEngine,
    private val registry: RunRegistry,
    private val launcher: SyncLauncher,
    private val scheduler: SyncScheduler,
    private val discovery: DeviceDiscovery,
    private val system: SystemStatus,
    private val config: ConfigTransfer,
    private val phoneStorageName: String,
    private val clock: () -> LocalDateTime = AppClock::now,
) : AllSyncRepository {
    private fun nowMs() = clock().toEpochMs()

    override val storages: StateFlow<List<Storage>> = db.storages().observeAll()
        .map { list -> list.map { it.toModel() } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val history: StateFlow<List<HistoryEntry>> = db.runs().observeHistory()
        .map { list -> list.map { it.toHistoryEntry() } }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /**
     * Dernière exécution de chaque job (par id de job), lue à part de [history] : l'historique est plafonné, et l'échec
     * d'un job rare en sortirait poussé par des jobs fréquents. Null tant que Room n'a pas répondu.
     */
    private val lastRuns: StateFlow<Map<Long, HistoryEntry>?> = db.runs().observeLastRuns()
        .map { list -> list.associate { it.jobId to it.toHistoryEntry() } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** Tic d'une minute pour les règles qui dépendent de l'heure (24 h hors ligne, planification manquée, mois en cours). */
    private val minuteTick = flow {
        while (true) {
            emit(clock())
            delay(60_000)
        }
    }

    /** Conflits de chaque job : à trancher, et tranchés mais pas encore appliqués (le moteur les oublie une fois faits). */
    private data class ConflictCount(val pending: Int, val decided: Int)

    private val conflictCounts: StateFlow<Map<Long, ConflictCount>> = db.conflicts().observeAll()
        .map { list ->
            list.groupBy { it.jobId }.mapValues { (_, rows) ->
                rows.count { it.choice == null }.let { ConflictCount(it, rows.size - it) }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, emptyMap())

    /**
     * Les synchros en cours, et celles que l'utilisateur a mises en pause et que le système a arrêtées depuis : elles
     * restent en pause, là où elles en étaient.
     */
    override val runs: StateFlow<Map<Long, SyncRun>> = combine(
        registry.runs,
        registry.held,
        registry.held.map { it.isNotEmpty() }.distinctUntilChanged()
            .flatMapLatest { if (it) db.runs().observeUnfinished() else flowOf(emptyList()) },
    ) { live, held, unfinished ->
        held.filterKeys { it !in live }.mapValues { (jobId, paused) ->
            // Coupée avant d'avoir écrit son exécution, ou exécution close depuis : la pause se voit quand même.
            val run = unfinished.lastOrNull { it.jobId == jobId }
                ?: RunEntity(jobId = jobId, trigger = RunTrigger.Manual.name, state = RunState.Interrupted.name, startedAt = nowMs())
            run.toSyncRun(paused)
        } + live
    }.stateIn(scope, SharingStarted.Eagerly, registry.runs.value)

    /** Change quand un mot de passe de chiffrement est enregistré ou oublié : [missingPasswords] relit le coffre. */
    private val passwordChanges = MutableStateFlow(0)

    /** Les jobs chiffrés dont le mot de passe n'est pas dans le coffre. */
    private val missingPasswords: Flow<Set<Long>> = combine(
        db.jobs().observeAll().map { list -> list.filter { it.encrypt }.map { it.id } }.distinctUntilChanged(), passwordChanges,
    ) { encrypted, _ -> encrypted.filter { secrets.jobPassword(it) == null }.toSet() }.distinctUntilChanged()

    override val jobs: StateFlow<List<Job>> = combine(
        db.jobs().observeAll(), lastRuns.filterNotNull(), conflictCounts, runs, missingPasswords,
    ) { entities, lastByJob, conflicts, running, noPassword ->
        entities.map { e ->
            val pending = conflicts[e.id]?.pending ?: 0
            val last = lastByJob[e.id]?.takeIf { it.runId == e.lastRunId }
            val status = when {
                e.id in running -> JobStatus.Running
                pending > 0 -> JobStatus.Conflicts
                last?.outcome == com.allsync.data.model.RunOutcome.Failed -> JobStatus.Failed
                last != null -> JobStatus.Ok
                // Jamais lancé, ou dernière exécution sortie de l'historique (90 jours) : on ne dit pas « OK » sans savoir.
                else -> JobStatus.Idle
            }
            e.toModel(status, pending, choicesToApply = conflicts[e.id]?.decided ?: 0)
                .copy(encryptionPasswordMissing = e.encrypt && e.id in noPassword)
        }
    }.stateIn(scope, SharingStarted.Eagerly, emptyList())

    override val runsThisMonth: StateFlow<Int> = minuteTick
        // Le processus peut vivre d'un mois à l'autre : le début du mois se relit avec l'heure.
        .map { it.toLocalDate().withDayOfMonth(1).atStartOfDay().toEpochMs() }
        .distinctUntilChanged()
        .flatMapLatest { db.runs().observeCountSince(it) }
        .stateIn(scope, SharingStarted.Eagerly, 0)

    override val finishedRuns: SharedFlow<FinishedRun> = registry.finished

    private val _analyses = MutableStateFlow<Map<Long, Analysis>>(emptyMap())
    override val analyses: StateFlow<Map<Long, Analysis>> = _analyses.asStateFlow()

    private val _analysisErrors = MutableStateFlow<Map<Long, StorageTestResult.Failed>>(emptyMap())
    override val analysisErrors: StateFlow<Map<Long, StorageTestResult.Failed>> = _analysisErrors.asStateFlow()

    /** Plans des dernières analyses, repassés au moteur par « Synchroniser N fichiers ». */
    private val plans = ConcurrentHashMap<Long, SyncPlan>()

    /**
     * L'analyse en cours de chaque job. Une analyse retirée d'ici (job ou stockage modifié, synchro lancée) ne publie
     * plus rien, même si le moteur, bloqué sur le réseau, la finit quand même.
     */
    private val analysing = HashMap<Long, CoroutineJob>()

    override val permissions: StateFlow<PermissionState> = system.permissions

    override val dashboard: StateFlow<DashboardSummary> = combine(
        jobs, storages, combine(history, lastRuns.filterNotNull(), ::Pair), system.permissions,
        combine(runs, minuteTick) { r, _ -> r.keys },
    ) { j, s, (h, last), p, running ->
        AlertRules.summary(clock(), j, s, h, p, running, last)
    }.stateIn(scope, SharingStarted.Eagerly, DashboardSummary())

    override val alerts: StateFlow<List<Alert>> = dashboard.map { it.alerts }
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    private val seedLock = Mutex()

    init {
        scope.launch { ensurePhoneStorage() }
        // Une synchro (planifiée, par exemple) a changé les dossiers : l'analyse d'avant ne vaut plus.
        scope.launch {
            registry.finished.collect { (jobId) ->
                val asked = synchronized(analysing) { analysing[jobId]?.isActive == true }
                dropAnalysis(jobId)
                // Quelqu'un l'attend : elle repart sur les dossiers d'après la synchro.
                if (asked) analyze(jobId)
            }
        }
    }

    /** Le stockage « Téléphone » existe toujours (il ne peut pas être supprimé : la carte n'est pas cliquable, Q55). */
    private suspend fun ensurePhoneStorage() = seedLock.withLock {
        val dao = db.storages()
        if (dao.all().none { it.type == StorageType.PHONE.name }) {
            dao.insert(
                StorageEntity(
                    type = StorageType.PHONE.name, name = phoneStorageName, auth = StorageAuth.None.name,
                    status = StorageStatus.Online.name, position = 0, createdAt = nowMs(),
                ),
            )
        }
    }

    override fun storage(id: Long): Storage? = storages.value.firstOrNull { it.id == id }
    override fun job(id: Long): Job? = jobs.value.firstOrNull { it.id == id }
    override fun historyEntry(runId: Long): HistoryEntry? = history.value.firstOrNull { it.runId == runId }
        ?: lastRuns.value?.values?.firstOrNull { it.runId == runId }

    /** Exécute [block] jusqu'au bout même si l'écran qui l'a demandé se ferme (son propre travail serait annulé). */
    private suspend fun <T> toTheEnd(block: suspend () -> T): T = scope.async { block() }.await()

    // ---- Stockages --------------------------------------------------------------------------------------------------

    override suspend fun saveStorage(storage: Storage, secret: StorageSecret?): Long = toTheEnd {
        val dao = db.storages()
        val existing = if (storage.id != 0L) dao.get(storage.id) else null
        // Autre serveur, ou connexion devenue claire : l'ancien secret part avant que la nouvelle adresse soit écrite, une
        // synchro ne doit jamais trouver les deux ensemble. Sans nouveau secret, il sera redemandé.
        if (existing != null && storage.needsSecretAgain(existing.toModel())) {
            val old = secrets.get(existing.id)
            secrets.delete(existing.id)
            if (secrets.get(existing.id) != null) throw IOException("ancien secret non effacé")
            try {
                return@toTheEnd writeStorage(storage, existing, secret)
            } catch (e: Exception) {
                // Rien n'a changé si l'adresse n'a pas pu être écrite : le stockage d'avant retrouve son secret.
                if (old != null && dao.get(existing.id) == existing) runCatching { secrets.put(existing.id, old) }
                throw e
            }
        }
        writeStorage(storage, existing, secret)
    }

    private suspend fun writeStorage(storage: Storage, existing: StorageEntity?, secret: StorageSecret?): Long {
        val dao = db.storages()
        val entity = storage.toEntity(existing, dao.nextPosition(), nowMs())
        // Lus avant : changer l'adresse arrête les synchros du stockage, même en pause.
        val toRetry = if (existing == null) emptyList() else failedBecauseOf(existing, entity, newSecret = secret != null)
        if (existing != null && existing.targetDiffers(entity)) {
            // Autre serveur, partage ou compte : ce que les jobs savaient des fichiers ne vaut plus (sinon la prochaine
            // synchro prendrait les fichiers absents du nouvel endroit pour des suppressions).
            val users = db.jobs().all().filter { it.remoteStorageId == entity.id || it.localStorageId == entity.id }
            // Hors de la transaction : le moteur écrit encore pour finir.
            users.forEach { stopAndWait(it.id) }
            // Tout ou rien : la nouvelle adresse avec l'ancien état ferait supprimer des fichiers.
            db.withWriteTransaction {
                dao.upsert(entity)
                users.forEach { clearSyncState(it.id) }
            }
            users.forEach { dropAnalysis(it.id) }
        } else if (existing != null) {
            dao.upsert(entity)
        }
        val id = existing?.let { entity.id } ?: dao.insert(entity.copy(id = 0))
        // Coffre indisponible (Keystore en panne, mémoire pleine) : le stockage est gardé, mais on le dit à la fin.
        var notSaved: Exception? = null
        when {
            secret != null -> try {
                secrets.put(id, secret)
            } catch (e: GeneralSecurityException) {
                notSaved = e
            } catch (e: IOException) {
                notSaved = e
            }
            storage.auth == StorageAuth.None -> secrets.delete(id)
        }
        // Son état (hors ligne, mot de passe refusé…) date d'avant : revérifié tout de suite, sans retenir l'enregistrement.
        if (storage.type != StorageType.PHONE) {
            scope.launch(Dispatchers.IO) { dao.get(id)?.let { checkReachability(it.toModel()) } }
        }
        notSaved?.let { throw SecretNotSavedException(id, it) }
        if (toRetry.isNotEmpty() && (storage.auth == StorageAuth.None || secrets.get(id) != null)) {
            toRetry.forEach { runCatching { scheduler.retryAfterFix(it) } }
        }
        return id
    }

    /**
     * Les jobs actifs dont la dernière synchro a échoué sur ce que cet enregistrement corrige : identification ou identité
     * du serveur, et serveur injoignable si l'adresse change. Ni ceux en pause, ni ceux qui tournent.
     */
    private suspend fun failedBecauseOf(before: StorageEntity, after: StorageEntity, newSecret: Boolean): List<Long> {
        val newAddress = before.targetDiffers(after) || before.secure != after.secure || before.implicitTls != after.implicitTls
        if (!newAddress && !newSecret && before.auth == after.auth && before.pinnedFingerprint == after.pinnedFingerprint) {
            return emptyList()
        }
        return db.jobs().all().filter { job ->
            val last = job.lastRunId?.let { db.runs().get(it) }
            val failure = last?.takeIf { it.runState() == RunState.Failed }?.failureStorageId?.takeIf { it == before.id }
                ?.let { runFailureOf(last.failureKind, it, last.failureDetail) }
            val fixed = when (failure) {
                is RunFailure.AuthRejected, is RunFailure.IdentityChanged, is RunFailure.IdentityUnknown,
                is RunFailure.CertificateMismatch -> true
                is RunFailure.StorageUnreachable -> newAddress
                else -> false
            }
            fixed && job.enabled && job.invalidReason == null && !registry.isRunning(job.id) && !registry.isPaused(job.id)
        }.map { it.id }
    }

    /** Arrête la synchro du job si elle tourne ou attend en pause, et attend qu'elle ait fini d'écrire (30 s au plus). */
    private suspend fun stopAndWait(jobId: Long) {
        if (!registry.isRunning(jobId) && !registry.isPaused(jobId)) return
        launcher.stop(jobId)
        withTimeoutOrNull(30_000) { while (registry.isRunning(jobId)) delay(50) }
    }

    /** Oublie l'état de la dernière synchro et les conflits du job : la prochaine est un premier passage. */
    private suspend fun clearSyncState(jobId: Long) {
        db.fileStates().clear(jobId)
        db.conflicts().clear(jobId)
        // « … puis supprimer » n'a pas d'état : sans ça, son nouveau dossier serait dit introuvable au lieu d'être créé.
        // Des suppressions encore à montrer le restent : l'état oublié, la méthode les ferait toutes à la première synchro.
        val job = db.jobs().get(jobId) ?: return
        val toReview = job.lastSuccessAt.let { it == DELETIONS_TO_REVIEW || it == DELETIONS_APPROVED } &&
            !job.toModel().method.deletesAfterTransfer
        db.jobs().setLastSuccessAt(jobId, if (toReview) DELETIONS_TO_REVIEW else null)
    }

    /** Oublie l'analyse du job, finie ou en cours. */
    private fun dropAnalysis(jobId: Long) = synchronized(analysing) {
        analysing.remove(jobId)?.cancel()
        plans.remove(jobId)
        _analyses.update { it - jobId }
    }

    override suspend fun deleteStorage(id: Long): Boolean {
        val dao = db.storages()
        val s = dao.get(id) ?: return true
        if (s.type == StorageType.PHONE.name || dao.jobCount(id) > 0) return false
        dao.delete(id)
        secrets.delete(id)
        return true
    }

    override suspend fun testStorage(storage: Storage, secret: StorageSecret?): StorageTestResult =
        withContext(Dispatchers.IO) {
            try {
                val before = if (storage.id != 0L) db.storages().get(storage.id)?.toModel() else null
                if (secret == null && before != null && storage.needsSecretAgain(before)) {
                    return@withContext StorageTestResult.RetypeSecret
                }
                DigestMemory.forget(storage.id) // test demandé par l'utilisateur : le serveur a pu passer de Digest à Basic
                clients.create(storage.keepingPin(before), secret).use { c ->
                    val info = c.testConnection()
                    // Seulement si c'est bien le stockage enregistré qui a été testé (pas une modification pas encore
                    // enregistrée : autre adresse, nouveau mot de passe), sinon ses alertes disparaîtraient à tort.
                    if (secret == null && isStillSaved(storage)) {
                        db.storages().markOnline(storage.id, nowMs(), info.space?.freeBytes, info.space?.totalBytes)
                        if (info.encrypted == false) db.storages().markUnencrypted(storage.id)
                    }
                    StorageTestResult.Ok(info.space?.freeBytes, info.space?.totalBytes, encrypted = info.encrypted)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: StorageException) {
                when (val err = e.error) {
                    is StorageError.FingerprintUnknown -> StorageTestResult.ConfirmFingerprint(err.fingerprint, changed = false)
                    is StorageError.FingerprintChanged -> StorageTestResult.ConfirmFingerprint(err.actual, changed = true)
                    else -> StorageTestResult.Failed(err)
                }
            } catch (e: Exception) {
                StorageTestResult.Failed(StorageError.Io(e.message))
            }
        }

    /** Vrai si [storage] vise encore le serveur enregistré sous son id (pas modifié depuis, ni en cours de modification). */
    private suspend fun isStillSaved(storage: Storage): Boolean {
        val saved = db.storages().get(storage.id) ?: return false
        return !saved.targetDiffers(storage.toEntity(saved, saved.position, nowMs())) &&
            saved.secure == storage.secure && saved.implicitTls == storage.implicitTls
    }

    private val refreshing = Mutex()

    override fun refreshStorages() {
        scope.launch(Dispatchers.IO) {
            if (!refreshing.tryLock()) return@launch
            try {
                db.storages().all().filter { it.type != StorageType.PHONE.name }.map { it.toModel() }.forEach { s ->
                    launch { checkReachability(s) }
                }
            } finally {
                refreshing.unlock()
            }
        }
    }

    private suspend fun checkReachability(s: Storage) {
        val dao = db.storages()
        val startedAt = nowMs()
        try {
            clients.create(s).use { c ->
                val info = c.testConnection()
                if (!isStillSaved(s)) return // modifié pendant l'essai : ce serveur n'est plus le sien
                dao.markOnline(s.id, nowMs(), info.space?.freeBytes, info.space?.totalBytes)
                if (info.encrypted == false) dao.markUnencrypted(s.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            val status = when (val error = e.error) {
                StorageError.AuthFailed, StorageError.SecretMissing, is StorageError.KeyUnusable -> StorageStatus.AuthError
                // Le serveur répond : identité jamais acceptée ou changée, certificat d'une autre adresse. « À vérifier ».
                is StorageError.FingerprintUnknown, is StorageError.FingerprintChanged -> StorageStatus.IdentityUnknown
                is StorageError.TlsError ->
                    if (error.names.isEmpty()) StorageStatus.Offline else StorageStatus.IdentityUnknown
                else -> StorageStatus.Offline
            }
            if (isStillSaved(s)) dao.markCheckFailed(s.id, startedAt, nowMs(), status.name, e.error::class.simpleName)
        } catch (e: Exception) {
            if (isStillSaved(s)) dao.markCheckFailed(s.id, startedAt, nowMs(), StorageStatus.Offline.name, e::class.simpleName)
        }
    }

    override fun ignoreAlert(alert: Alert) {
        if (alert !is Alert.StorageUnreachable) return
        scope.launch { db.storages().setAlertIgnored(alert.storageId, nowMs()) }
    }

    // ---- Jobs -------------------------------------------------------------------------------------------------------

    override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long = toTheEnd {
        writeJob(job, encryptionPassword?.takeIf { job.options.encrypt })
    }

    override suspend fun duplicateJob(id: Long, name: String): Long = toTheEnd {
        val source = checkNotNull(db.jobs().get(id)) { "job introuvable" }
        // Désactivée : elle vise les mêmes dossiers, rien ne part avant d'avoir été relu. Sans mot de passe dans le coffre,
        // la copie le demande comme l'original.
        val copy = source.toModel().copy(id = 0, name = name, lastRunAt = null, lastRunId = null, nextRunAt = null, enabled = false)
        writeJob(copy, if (source.encrypt) secrets.jobPassword(id) else null, passwordRequired = false)
    }

    /**
     * Ce que change [password], tapé pour un job déjà enregistré ([existing]) qui devient ou reste chiffré : vrai s'il
     * faut oublier l'état. Lève [EncryptedFolderChangeException] si le dossier distant doit changer avec le chiffrement.
     *
     * Règle (docs/spec/etape2.md §4.6) : désactiver le chiffrement demande toujours un autre dossier, sinon les fichiers
     * chiffrés seraient copiés tels quels sur le téléphone. L'activer ou changer de mot de passe en demande un autre si le
     * job a déjà synchronisé dans celui-ci. Le coffre a la seule copie de l'ancien mot de passe : il n'est remplacé
     * qu'après avoir relu le dossier et vu qu'il n'ouvre rien ([opensWithOldPassword]). Retaper un mot de passe absent du
     * coffre n'en demande jamais : s'il est faux, le moteur refuse le dossier sans rien toucher.
     */
    private suspend fun encryptionChanges(existing: JobEntity, entity: JobEntity, password: StorageSecret.Password?): Boolean {
        if (!existing.encrypt && !entity.encrypt) return false
        val old = if (existing.encrypt && entity.encrypt) secrets.jobPassword(existing.id) else null
        val changed = password != null && (old == null || !old.value.contentEquals(password.value))
        val sameRules = existing.encrypt == entity.encrypt && (!changed || old == null)
        if (!sameRules && existing.remoteStorageId == entity.remoteStorageId &&
            foldersMeet(existing.remotePath, entity.remotePath) && (!entity.encrypt || hasSynced(existing))
        ) throw EncryptedFolderChangeException()
        if (!sameRules && old != null && existing.remoteStorageId == entity.remoteStorageId &&
            foldersMeet(existing.remotePath, entity.remotePath) && opensWithOldPassword(existing, old)
        ) throw EncryptedFolderChangeException()
        return changed || existing.encrypt != entity.encrypt
    }

    /**
     * Le dossier distant de [job] contient des noms chiffrés avec [old], son mot de passe d'avant. L'état du job ne suffit pas
     * à le savoir : une adresse ou un dossier local changé l'efface, et « … puis supprimer » n'en garde pas. Dossier qui ne
     * se lit pas, ou vide alors que le job a pu y écrire (disque débranché) : [EncryptedFolderChangeException.unverified].
     */
    private suspend fun opensWithOldPassword(job: JobEntity, old: StorageSecret.Password): Boolean {
        if (registry.isRunning(job.id) || registry.isPaused(job.id)) return true // elle écrit avec lui
        val storage = db.storages().get(job.remoteStorageId)?.toModel() ?: return false
        val found = try {
            withContext(Dispatchers.IO) {
                val keys = CryptKeys.derive(old.value)
                CryptStorageClient(clients.create(storage), job.remotePath, keys).use { it.holdsReadableNames() }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw EncryptedFolderChangeException(unverified = true)
        }
        if (found != null) return found
        val forgottenRun = job.lastRunId?.let { db.runs().get(it) == null } ?: false // historique effacé
        if (forgottenRun || db.runs().mayHaveWritten(job.id)) throw EncryptedFolderChangeException(unverified = true)
        return false
    }

    /** L'un des deux dossiers est l'autre, ou le contient. */
    private fun foldersMeet(a: String, b: String): Boolean {
        val x = a.trimEnd('/') + "/"
        val y = b.trimEnd('/') + "/"
        return x.startsWith(y, ignoreCase = true) || y.startsWith(x, ignoreCase = true)
    }

    /** Le job a déjà copié des fichiers entre ses dossiers actuels. */
    private suspend fun hasSynced(job: JobEntity): Boolean =
        job.lastSuccessAt.let { it != null && it != DELETIONS_TO_REVIEW && it != DELETIONS_APPROVED } ||
            db.fileStates().forJob(job.id).isNotEmpty()

    /**
     * Écrit [password] dans le coffre avec la ligne du job, dans la même transaction que [write] : le coffre refuse, et rien
     * n'est enregistré. [write] rend l'id du job.
     */
    private suspend fun writeWithPassword(password: StorageSecret.Password?, write: suspend () -> Long): Long {
        if (password == null) return db.withWriteTransaction { write() }
        var id = 0L
        var old: StorageSecret.Password? = null
        var stored = false
        try {
            db.withWriteTransaction<Unit> {
                id = write()
                old = secrets.jobPassword(id)
                try {
                    secrets.putJobPassword(id, password)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw EncryptionPasswordNotSavedException(e)
                }
                stored = true
            }
        } catch (e: Exception) {
            // La base a refusé après le coffre : le job d'avant garde son mot de passe.
            if (stored) runCatching { old?.let { secrets.putJobPassword(id, it) } ?: secrets.deleteJobPassword(id) }
            throw e
        }
        passwordChanges.update { it + 1 }
        return id
    }

    private suspend fun writeJob(job: Job, password: StorageSecret.Password?, passwordRequired: Boolean = true): Long {
        val dao = db.jobs()
        val existing = if (job.id != 0L) dao.get(job.id) else null
        // Un job a un dossier distant (jamais le téléphone) et un dossier local (toujours le téléphone) : sinon il est
        // gardé mais invalide, donc désactivé (un job v0.1 à recréer le reste tant que ses dossiers ne sont pas refaits).
        val remoteIsPhone = db.storages().get(job.remote.storageId)?.type?.let { it == StorageType.PHONE.name }
        val localIsPhone = db.storages().get(job.local.storageId)?.type?.let { it == StorageType.PHONE.name }
        val invalid = when {
            remoteIsPhone == false && localIsPhone == true -> null
            remoteIsPhone == null || localIsPhone == null -> job.invalidReason // stockage inconnu : FK le refusera
            remoteIsPhone && localIsPhone -> JobInvalidReason.BothOnPhone
            else -> JobInvalidReason.BothRemote
        }
        val valid = job.copy(invalidReason = invalid)
        var entity = valid.toEntity(existing, dao.nextPosition(), nowMs())
        // Un job ne devient jamais chiffré sans mot de passe : il ne pourrait pas tourner.
        require(!entity.encrypt || existing?.encrypt == true || password != null || !passwordRequired) { "mot de passe de chiffrement absent" }
        val lastStarted = db.runs().lastStarted(job.id)
        val encryptionChanged = existing != null && encryptionChanges(existing, entity, password)
        val id = if (existing == null) {
            writeWithPassword(password) { dao.insert(entity.copy(id = 0)) }
        } else {
            // La synchro arrêtée a pu finir pendant l'attente : sa date, son bilan et la prochaine heure prévue restent.
            suspend fun stopThenReload() {
                stopAndWait(entity.id)
                entity = valid.toEntity(dao.get(entity.id) ?: existing, entity.position, nowMs())
            }
            if (existing.endpointsDiffer(entity) || encryptionChanged) {
                // Autres dossiers, ou autre chiffrement : l'ancien état et les anciens conflits ne veulent plus rien dire.
                // Une synchro en cours écrirait encore l'état d'avant : on l'arrête d'abord, puis on oublie tout.
                stopThenReload()
                // Une synchro a commencé entre-temps : elle a pu remplir le dossier avec l'ancien mot de passe.
                if (encryptionChanged && db.runs().lastStarted(entity.id) != lastStarted) {
                    encryptionChanges(dao.get(entity.id) ?: existing, entity, password)
                }
                // La signature des réglages ne dit rien du mot de passe : une synchro coupée se reprendrait avec l'autre.
                if (encryptionChanged) engine.abandon(entity.id)
                entity = valid.toEntity(dao.get(entity.id) ?: existing, entity.position, nowMs())
                writeWithPassword(password.takeIf { encryptionChanged }) {
                    dao.upsert(entity)
                    clearSyncState(entity.id)
                    entity.id
                }
                if (existing.encrypt && !entity.encrypt) forgetJobPassword(entity.id)
                dropAnalysis(entity.id)
            } else {
                val changed = DefaultSyncEngine.signatureOf(existing) != DefaultSyncEngine.signatureOf(entity)
                // Méthode, filtres ou règle de conflit changés : une synchro en cours appliquerait les anciens. Elle est
                // arrêtée avant l'écriture (sinon le moteur la finirait en échec) et n'est pas relancée.
                if (changed) stopThenReload()
                val nowDeletes = existing.toModel().method != job.method && job.method.canDelete
                // Une adresse de stockage changée efface l'état et la dernière réussite, pas la dernière exécution.
                // « … puis supprimer » n'en a que faire : il ne supprime que ce qu'il vient de copier.
                val hasRun = entity.lastSuccessAt != null || db.fileStates().forJob(entity.id).isNotEmpty() ||
                    entity.lastRunId != null && !job.method.deletesAfterTransfer
                dao.upsert(if (nowDeletes && hasRun) entity.copy(lastSuccessAt = DELETIONS_TO_REVIEW) else entity)
                // L'analyse non plus ne dit plus ce que la synchro ferait.
                if (changed) dropAnalysis(entity.id)
            }
            entity.id
        }
        dao.get(id)?.let { scheduler.schedule(it.toModel()) }
        return id
    }

    private suspend fun forgetJobPassword(jobId: Long) {
        runCatching { secrets.deleteJobPassword(jobId) }
        passwordChanges.update { it + 1 }
    }

    override suspend fun deleteJob(id: Long) = toTheEnd {
        stopSync(id) // aussi une synchro demandée mais pas encore commencée
        scheduler.cancel(id)
        // Le moteur écrit son arrêt dans l'exécution : le job ne part qu'ensuite (l'exécution part avec lui).
        stopAndWait(id)
        db.jobs().delete(id)
        forgetJobPassword(id)
        dropAnalysis(id)
    }

    override suspend fun setJobEnabled(id: Long, enabled: Boolean) {
        // Un job à recréer (v0.1, deux dossiers du même genre) reste désactivé.
        if (enabled && db.jobs().get(id)?.invalidReason != null) return
        db.jobs().setEnabled(id, enabled)
        db.jobs().get(id)?.let { scheduler.schedule(it.toModel()) }
    }

    override fun analyze(jobId: Long) {
        synchronized(analysing) {
            // Déjà en cours pour ce job : son résultat vaut pour cette demande aussi.
            if (analysing[jobId]?.isActive == true) return
            _analysisErrors.update { it - jobId }
            val work = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val plan = engine.analyze(jobId)
                    publishAnalysis(jobId, coroutineContext[CoroutineJob]) {
                        plans[jobId] = plan
                        _analyses.update { it + (jobId to plan.toAnalysis()) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val error = (e as? StorageException)?.error ?: StorageError.Io(e.message)
                    publishAnalysis(jobId, coroutineContext[CoroutineJob]) {
                        _analysisErrors.update { it + (jobId to StorageTestResult.Failed(error)) }
                    }
                }
            }
            analysing[jobId] = work
            work.start()
        }
    }

    /** Publie le résultat de l'analyse [work], sauf si elle a été oubliée entre-temps ([dropAnalysis]). */
    private fun publishAnalysis(jobId: Long, work: CoroutineJob?, publish: () -> Unit) = synchronized(analysing) {
        if (work != null && analysing[jobId] === work) {
            analysing.remove(jobId)
            publish()
        }
    }

    private fun SyncPlan.toAnalysis() = Analysis(
        jobId = jobId,
        comparedFiles = compared,
        duration = java.time.Duration.ofMillis(durationMs),
        toCopy = toCopy,
        conflicts = conflicts,
        ignored = ignored,
        identical = identical,
        deletedOnRemote = deletedOnRemote.map { DeletedFile(it.path, it.destination?.size) },
        deletedOnLocal = deletedOnLocal.map { DeletedFile(it.path, it.source?.size) },
        toMove = toMove,
        toRenameOnRemote = toRenameOnRemote,
        toRenameOnLocal = toRenameOnLocal,
        createdAt = createdAt.toLocalDateTime(),
        emptiedSides = emptiedSides,
    )

    override fun resolveConflict(jobId: Long, conflictId: Long, choice: ConflictChoice?) {
        _analyses.update { all ->
            val a = all[jobId] ?: return@update all
            all + (jobId to a.copy(conflicts = a.conflicts.map { if (it.id == conflictId) it.copy(choice = choice) else it }))
        }
        writeChoice { setChoice(conflictId, choice?.name) }
    }

    override fun resolveAllConflicts(jobId: Long, choice: ConflictChoice) {
        _analyses.update { all ->
            val a = all[jobId] ?: return@update all
            all + (jobId to a.copy(conflicts = a.conflicts.map { if (it.choice == null) it.copy(choice = choice) else it }))
        }
        writeChoice { setChoiceForPending(jobId, choice.name) }
    }

    /** La dernière écriture d'un choix : la suivante l'attend (l'ordre des touches compte), et une synchro aussi. */
    private var choiceWrite: CoroutineJob? = null
    private val choiceLock = Any()

    /** Synchros demandées pendant qu'un choix s'écrit ; « Arrêter » les retire. */
    private val awaitingChoices = ConcurrentHashMap.newKeySet<Long>()

    private fun writeChoice(write: suspend ConflictDao.() -> Unit) = synchronized(choiceLock) {
        val previous = choiceWrite
        choiceWrite = scope.launch {
            previous?.join()
            db.conflicts().write()
        }
    }

    /**
     * Lance [start] une fois les choix écrits : le moteur les lit une seule fois, un choix en retard laisserait son
     * conflit de côté alors que la synchro paraîtrait complète.
     */
    private fun afterChoices(jobIds: List<Long>, start: (List<Long>) -> Unit) {
        val write = synchronized(choiceLock) { choiceWrite?.takeIf { it.isActive } } ?: return start(jobIds)
        awaitingChoices += jobIds
        scope.launch {
            write.join()
            start(jobIds.filter { awaitingChoices.remove(it) })
        }
    }

    override fun startSync(jobId: Long, fromAnalysis: Boolean): Long {
        // Une synchro en pause que le système a arrêtée ne tourne pas : en demander une lève sa pause.
        registry.runs.value[jobId]?.let {
            if (it.paused) launcher.resume(jobId)
            return it.runId
        }
        // Seulement depuis l'Analyse : ailleurs, le plan d'avant oublierait les fichiers ajoutés ou modifiés depuis.
        val plan = plans.remove(jobId)?.takeIf { fromAnalysis && nowMs() - it.createdAt < SyncPlan.MAX_AGE_MS }
            ?.copy(deletionsConfirmed = true)
        dropAnalysis(jobId)
        // Ce que l'écran montrait ne vaut plus : sans plan, la synchro ferait autre chose que ce qui a été confirmé.
        if (fromAnalysis && plan == null) {
            analyze(jobId)
            return AllSyncRepository.ANALYSIS_EXPIRED
        }
        afterChoices(listOf(jobId)) { ids -> ids.forEach { launcher.start(it, RunTrigger.Manual, plan) } }
        return 0
    }

    override fun pauseSync(jobId: Long) = launcher.pause(jobId)
    override fun resumeSync(jobId: Long) {
        // Arrêtée par Android pendant sa pause, elle est relancée : l'analyse faite entre-temps ne vaut plus.
        if (registry.isPaused(jobId) && !registry.isRunning(jobId)) startSync(jobId) else launcher.resume(jobId)
    }
    override fun stopSync(jobId: Long) {
        awaitingChoices.remove(jobId)
        launcher.stop(jobId)
    }

    override fun startAll() {
        val running = runs.value.keys
        afterChoices(jobs.value.filter { it.enabled && it.isValid && it.id !in running }.map { it.id }, launcher::startAll)
    }

    override suspend fun fileErrors(runId: Long): List<FileError> =
        db.runs().failedItems(runId).map { it.toFileError() }

    override suspend fun runState(runId: Long): RunState? =
        db.runs().get(runId)?.let { run -> RunState.entries.firstOrNull { it.name == run.state } }

    // ---- Parcourir --------------------------------------------------------------------------------------------------

    override suspend fun listFolder(storageId: Long, path: String): List<FolderEntry> = withContext(Dispatchers.IO) {
        val s = db.storages().get(storageId)?.toModel() ?: throw StorageException(StorageError.NotFound(path))
        clients.create(s).use { c ->
            // Un élément signalé mais inutilisable (lien cassé, nom illisible) ne s'ouvre pas : il n'est pas montré.
            c.list(StoragePaths.normalize(path)).filter { it.skipped == null }.map { e ->
                FolderEntry(
                    name = e.name,
                    isDirectory = e.isDirectory,
                    sizeBytes = if (e.isDirectory) null else e.size,
                    modifiedAt = e.modifiedAt?.toLocalDateTime(),
                )
            }.sortedWith(compareByDescending<FolderEntry> { it.isDirectory }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name })
        }
    }

    override suspend fun createFolder(storageId: Long, parent: String, name: String): String =
        withContext(Dispatchers.IO) {
            val clean = name.trim()
            if (clean.isEmpty() || clean.contains('/') || clean == "." || clean == "..") {
                throw StorageException(StorageError.NameNotAllowed(clean))
            }
            val s = db.storages().get(storageId)?.toModel() ?: throw StorageException(StorageError.NotFound(parent))
            val path = StoragePaths.join(parent, clean)
            clients.create(s).use { c ->
                if (c.capabilities.isMangled(clean)) throw StorageException(StorageError.NameNotAllowed(clean))
                if (c.stat(path) != null) throw StorageException(StorageError.AlreadyExists(path))
                c.mkdirs(path)
            }
            path
        }

    override fun discoverDevices(): Flow<List<DiscoveredDevice>> = discovery.discover()

    // ---- Configuration ----------------------------------------------------------------------------------------------

    override suspend fun exportConfig(): String = config.export()

    override suspend fun importConfig(json: String): ImportResult {
        val result = config.import(json)
        scheduler.rescheduleAll()
        return result
    }

    override fun historyCsv(entries: List<HistoryEntry>): String =
        HistoryCsv.build(entries, jobs.value.associateBy { it.id })
}
