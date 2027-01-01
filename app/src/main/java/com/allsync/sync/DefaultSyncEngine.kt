package com.allsync.sync

import androidx.room3.withWriteTransaction
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.ConflictEntity
import com.allsync.data.db.DELETIONS_APPROVED
import com.allsync.data.db.DELETIONS_TO_REVIEW
import com.allsync.data.db.FileStateEntity
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.RunItemEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.db.enumOr
import com.allsync.data.db.targetDiffers
import com.allsync.data.db.toColumns
import com.allsync.data.db.toModel
import com.allsync.data.model.ActivityDirection
import com.allsync.data.model.ActivityItem
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Side as JobSide
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import com.allsync.storage.crypt.CryptStorageClient
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Le moteur de l'app (docs/spec/etape2.md §5). [retryDelaysMs] (délais des nouveaux essais d'un fichier ou de la liste
 * d'un dossier après une erreur passagère), [maxOpenPauseMs] et [maxTransfers] n'existent que pour les tests.
 *
 * @param db jobs, stockages, état de la dernière synchro, exécutions, conflits.
 * @param clients ouvre un client par côté (deux clients distincts même si les deux côtés sont le même stockage), et une
 *   autre paire pour chaque fichier copié en même temps qu'un autre.
 * @param clock heure courante en ms epoch (figée dans les tests).
 * @param installId identifiant stable de cette installation : avec le job, il marque les fichiers temporaires, pour ne pas
 *   toucher à ceux qu'un autre job ou un autre téléphone est en train d'écrire au même endroit. Vide = pas de marque.
 * @param confirmations suppressions confirmées d'une synchro pas encore finie ; null = redemandées à chaque reprise.
 * @param encryptionPassword mot de passe de chiffrement d'un job, null s'il manque (un job chiffré échoue alors).
 * @param maxOpenPauseMs au-delà, une pause au milieu d'un fichier ferme le transfert, repris ensuite.
 * @param maxTransfers fichiers copiés en même temps (1 quand un côté est en FTP).
 */
class DefaultSyncEngine(
    private val db: AllSyncDatabase,
    clients: StorageClientFactory,
    private val clock: () -> Long = System::currentTimeMillis,
    private val retryDelaysMs: List<Long> = listOf(1_000L, 5_000L),
    private val installId: String = "",
    private val maxOpenPauseMs: Long = 20_000L,
    private val confirmations: ConfirmedDeletions? = null,
    private val maxTransfers: Int = MAX_TRANSFERS,
    encryptionPassword: suspend (jobId: Long) -> CharArray? = { null },
) : SyncEngine {

    /** Le seul moyen d'ouvrir un client ici : un job chiffré n'en a jamais qui écrive en clair sur son stockage. */
    private val jobClients = JobClients(clients, encryptionPassword)

    /**
     * Connexions perdues par des copies en parallèle, par stockage, sans groupe réussi depuis. Certains serveurs acceptent
     * une connexion de plus puis coupent l'ancienne : la synchro suivante copie donc un fichier à la fois, et après deux
     * pertes, toutes celles des [ONE_AT_A_TIME_MS] qui suivent.
     */
    private val parallelLosses = ConcurrentHashMap<Long, Int>()

    /** Stockage → heure de la dernière perte ; absent = plusieurs copies à la fois. */
    private val oneAtATime = ConcurrentHashMap<Long, Long>()

    // ---- API ----------------------------------------------------------------------------------------------------

    override suspend fun analyze(jobId: Long, listener: SyncListener): SyncPlan = withContext(Dispatchers.IO) {
        val setup = loadSetup(jobId) ?: throw StorageException(StorageError.NotFound("job $jobId"))
        if (setup.invalid) throw StorageException(StorageError.Unsupported(RunFailure.JOB_INVALID))
        val started = clock()
        val progress = Progress(runId = 0, jobId = jobId, startedAt = started, listener = listener, clock = clock)
        progress.phase(SyncPhase.Connecting)
        try {
            openSession(setup, markStorages = true).use { session ->
                buildPlan(session, dryRun = true, progress = progress, started = started).plan
            }
        } catch (e: PlanFailure) {
            throw StorageException(e.asStorageError(), e)
        } catch (e: SideFailure) {
            throw StorageException(e.error, e)
        }
    }

    override suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener): SyncOutcome =
        withContext(Dispatchers.IO) {
            val setup = loadSetup(request.jobId)
                ?: return@withContext SyncOutcome(0, request.jobId, RunState.Failed, RunFailure.Unexpected("job introuvable"))
            // Job v0.1 à recréer (deux dossiers du téléphone, ou deux stockages distants) : rien n'est touché.
            if (setup.invalid) {
                return@withContext SyncOutcome(0, request.jobId, RunState.Failed, RunFailure.Unexpected(RunFailure.JOB_INVALID))
            }
            Execution(setup, request, control, listener).execute()
        }

    override suspend fun abandon(jobId: Long): Unit = withContext(Dispatchers.IO) {
        db.runs().unfinished().filter { it.jobId == jobId }.forEach { cancelRun(it, clock()) }
        forgetApproval(jobId)
        confirmations?.clear(jobId)
    }

    /** « Arrêter » : l'exécution ne se reprendra pas (les fichiers déjà copiés et leur état restent). */
    private suspend fun cancelRun(run: RunEntity, now: Long) {
        db.runs().pruneItems(run.id)
        db.runs().upsert(run.copy(state = RunState.Cancelled.name, endedAt = now, failureDetail = null))
    }

    /** « Arrêter » pendant les suppressions voulues : celles qui restent ne se feront pas toutes seules ensuite. */
    private suspend fun forgetApproval(jobId: Long) {
        if (db.jobs().get(jobId)?.lastSuccessAt == DELETIONS_APPROVED) db.jobs().setLastSuccessAt(jobId, DELETIONS_TO_REVIEW)
    }

    // ---- Préparation --------------------------------------------------------------------------------------------

    /**
     * Le job et ses deux stockages, lus dans Room. Côté moteur, « source » = le dossier local (téléphone) et
     * « destination » = le dossier distant, quelle que soit la méthode ; le sens vient de [method].
     */
    private class Setup(
        val job: JobEntity,
        val sourceEntity: StorageEntity,
        val destinationEntity: StorageEntity,
        /** Marque des fichiers temporaires de ce job sur ce téléphone (vide = aucune). */
        val tag: String,
    ) {
        val source: Storage = sourceEntity.toModel()
        val destination: Storage = destinationEntity.toModel()
        val method: SyncMethod = enumOr(job.method, SyncMethod.SendOnly)

        /** Le job ne rentre pas dans le modèle : dossier local hors du téléphone, ou dossier distant sur le téléphone. */
        val invalid: Boolean = job.invalidReason != null || sourceEntity.type != StorageType.PHONE.name ||
            destinationEntity.type == StorageType.PHONE.name

        /** Réception : le téléphone reçoit, le distant envoie. */
        val receives: Boolean = method.direction == SyncDirection.Receive

        /** Le côté local (S) reçoit des fichiers ; [writesDestination] : le distant (D) en reçoit. */
        val writesSource: Boolean = method.direction != SyncDirection.Send
        val writesDestination: Boolean = method.direction != SyncDirection.Receive
        val policy: ConflictPolicy = enumOr(job.conflictPolicy, ConflictPolicy.Ask)
        val include: List<String> = job.includeGlobs.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val exclude: List<String> = job.excludeGlobs.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val keepVersions: Int = job.keepVersions.coerceIn(0, 10)
        val compareByHash: Boolean = job.compareByHash
        val sourceRoot: String = StoragePaths.normalize(job.localPath)
        val destinationRoot: String = StoragePaths.normalize(job.remotePath)
        val signature: String = signatureOf(job)

        /** [signature] et les adresses des deux stockages : ce pour quoi une confirmation a été donnée. */
        val confirmedFor: String = signature + listOf(sourceEntity, destinationEntity).joinToString("") {
            "\n" + listOf(it.type, it.host, it.port, it.share, it.username, it.domain).joinToString("\t")
        }
    }

    private suspend fun loadSetup(jobId: Long): Setup? {
        val job = db.jobs().get(jobId) ?: return null
        val src = db.storages().get(job.localStorageId) ?: return null
        val dst = db.storages().get(job.remoteStorageId) ?: return null
        return Setup(job, src, dst, ownerTag(installId, job.id))
    }

    /** Un côté du job : son stockage, son client, sa racine. */
    private class Side(val kind: FileComparator.SideKind, val storage: Storage, val client: StorageClient, val root: String) {
        val caps get() = client.capabilities
        fun abs(rel: String): String = StoragePaths.join(root, rel)
        fun rel(entry: RemoteEntry): String = StoragePaths.relativize(root, entry.path) ?: entry.path.trimStart('/')
        val scanParallelism: Int get() = if (storage.type == StorageType.FTP) 1 else 4
        val closed: Set<String> get() = if (storage.type == StorageType.PHONE) PHONE_CLOSED_FOLDERS else emptySet()
    }

    private inner class Session(val setup: Setup, val src: Side, val dst: Side) : AutoCloseable {
        val caseInsensitive: Boolean = src.caps.caseInsensitive || dst.caps.caseInsensitive
        val filter = GlobFilter(setup.include, setup.exclude, caseInsensitive)
        fun key(rel: String) = StoragePaths.matchKey(rel, caseInsensitive)
        fun side(kind: FileComparator.SideKind) = if (kind == FileComparator.SideKind.Source) src else dst

        override fun close() {
            runCatching { src.client.close() }
            runCatching { dst.client.close() }
        }
    }

    /** Un échec qui empêche toute la synchro (connexion, racine absente, garde-fou). */
    private class PlanFailure(val failure: RunFailure, val error: StorageError? = null) : Exception(failure.toString()) {
        fun asStorageError(): StorageError = error ?: when (failure) {
            is RunFailure.FolderMissing -> StorageError.NotFound(failure.path)
            else -> StorageError.Unsupported(failure.toString())
        }
    }

    /** Erreur de stockage d'un côté précis (pour savoir quel stockage nommer dans l'échec). */
    private class SideFailure(val storageId: Long, val root: String, val error: StorageError, cause: Throwable) :
        Exception(error.toString(), cause)

    /** Exécute [block] en attribuant ses erreurs de stockage au côté [side]. */
    private suspend fun <T> on(side: Side, block: suspend () -> T): T = try {
        block()
    } catch (e: StorageException) {
        throw SideFailure(side.storage.id, side.root, e.error, e)
    }

    /** Ouvre et teste les deux côtés ; met à jour la joignabilité des stockages. */
    private suspend fun openSession(setup: Setup, markStorages: Boolean): Session {
        if (setup.source.id == setup.destination.id && nested(setup.sourceRoot, setup.destinationRoot)) {
            throw PlanFailure(RunFailure.Unexpected(RunFailure.GUARD_NESTED), StorageError.Unsupported("dossiers imbriqués"))
        }
        val src = connect(setup, setup.source, setup.sourceRoot, FileComparator.SideKind.Source, markStorages)
        val dst = try {
            connect(setup, setup.destination, setup.destinationRoot, FileComparator.SideKind.Destination, markStorages)
        } catch (e: Throwable) {
            runCatching { src.client.close() }
            throw e
        }
        return try {
            Session(setup, src, dst)
        } catch (e: Throwable) {
            runCatching { src.client.close() }
            runCatching { dst.client.close() }
            throw e
        }
    }

    private suspend fun connect(setup: Setup, storage: Storage, root: String, kind: FileComparator.SideKind, mark: Boolean): Side {
        val client = try {
            jobClients.open(setup.job, storage)
        } catch (e: StorageException) {
            if (mark) markFailed(storage, e.error)
            throw SideFailure(storage.id, root, e.error, e)
        }
        try {
            val info = client.testConnection()
            if (mark) {
                db.storages().markOnline(storage.id, clock(), info.space?.freeBytes, info.space?.totalBytes)
                if (info.encrypted == false) db.storages().markUnencrypted(storage.id)
            }
            // Avant de lire ou d'écrire quoi que ce soit : mauvais mot de passe, ou dossier de fichiers non chiffrés.
            (client as? CryptStorageClient)?.checkFolder()
            if (kind == FileComparator.SideKind.Destination) refuseEncryptedFolder(setup.job, client, root)
        } catch (e: StorageException) {
            runCatching { client.close() }
            if (mark) markFailed(storage, e.error)
            throw SideFailure(storage.id, root, e.error, e)
        } catch (e: Throwable) {
            runCatching { client.close() } // arrêt pendant la connexion
            throw e
        }
        return Side(kind, storage, client, root)
    }

    /**
     * Un job non chiffré qui n'a encore rien synchronisé ici, sur un dossier rempli par un job chiffré : les fichiers
     * illisibles viendraient sur le téléphone, et ceux du téléphone partiraient en clair au milieu.
     */
    private suspend fun refuseEncryptedFolder(job: JobEntity, client: StorageClient, root: String) {
        if (job.encrypt || job.lastSuccessAt.let { it != null && it != DELETIONS_TO_REVIEW && it != DELETIONS_APPROVED }) return
        if (db.fileStates().forJob(job.id).isEmpty() && CryptStorageClient.holdsEncryptedFiles(client, root)) {
            throw StorageException(StorageError.FolderEncrypted(root))
        }
    }

    private suspend fun markFailed(storage: Storage, error: StorageError) {
        val status = when (error) {
            is StorageError.Unreachable -> StorageStatus.Offline
            StorageError.AuthFailed, StorageError.SecretMissing, is StorageError.KeyUnusable -> StorageStatus.AuthError
            is StorageError.FingerprintUnknown, is StorageError.FingerprintChanged -> StorageStatus.IdentityUnknown
            else -> if ((error as? StorageError.TlsError)?.names.isNullOrEmpty()) return else StorageStatus.IdentityUnknown
        }
        db.storages().markFailed(storage.id, clock(), status.name, error::class.simpleName)
    }

    // ---- Analyse : parcours, classement, plan ------------------------------------------------------------------

    private class PlanResult(
        val plan: SyncPlan,
        val srcScan: SideScan,
        val dstScan: SideScan,
        /** Empreintes calculées pendant la comparaison (rel → hash), pour l'état. */
        val srcHashes: Map<String, String>,
        val dstHashes: Map<String, String>,
        /** Aucun état connu : premier passage du job. */
        val firstSync: Boolean,
        /** Temporaires trouvés du côté que le job écrit. */
        val leftovers: List<Leftover>,
    )

    /**
     * Un `…allsync-part` trouvé par le parcours.
     *
     * @property own il porte la marque de ce job.
     * @property old bien plus ancien que le fichier le plus récent de ce stockage (jamais l'heure du téléphone).
     * @property onlyCopy « … puis supprimer » seulement : plus aucun côté n'a le fichier dont c'est le temporaire. Il
     *   est peut-être complet (renommage perdu dans une coupure de courant, original déjà supprimé) : on le garde.
     */
    private class Leftover(val side: Side, val item: ScanItem, val own: Boolean, val old: Boolean, val onlyCopy: Boolean)

    private fun leftoversOf(session: Session, side: Side, scan: SideScan, other: SideScan): List<Leftover> {
        val setup = session.setup
        val parts = scan.leftovers.filter { StoragePaths.name(it.rel).endsWith(GlobFilter.PART_SUFFIX) }
        if (parts.isEmpty()) return emptyList()
        val newest = (scan.items.values + scan.leftovers).mapNotNull { it.entry.modifiedAt }.maxOrNull()
        fun present(rel: String) = session.key(rel).let { k -> listOf(scan, other).any { k in it.items || k in it.ignored } }
        return parts.map { p ->
            val name = StoragePaths.name(p.rel)
            val owner = tempOwner(name)
            val parent = p.rel.substringBeforeLast('/', "")
            val target = tempTarget(name)
            val onlyCopy = setup.method.deletesAfterTransfer && if (target != null) {
                !present(if (parent.isEmpty()) target else "$parent/$target")
            } else {
                // Nom raccourci : on cherche le fichier qui donnerait ce temporaire.
                listOf(scan, other).none { s ->
                    s.items.values.any { tempName(StoragePaths.name(it.rel), side.caps.maxNameBytes, owner) == name }
                }
            }
            val date = p.entry.modifiedAt
            Leftover(side, p, owner == setup.tag, date != null && newest != null && newest - date > FOREIGN_TEMP_AGE_MS, onlyCopy)
        }
    }

    /** Doublons de casse, dossiers et noms illisibles d'un côté, à signaler comme erreurs de fichier (§12, Q18-19). */
    private fun scanNotes(scan: SideScan, side: Side): List<ScanNote> {
        val where = side.storage.name
        return scan.duplicates.map {
            ScanNote(it, FileErrorKind.NameNotAllowed, "même nom qu'un autre fichier à la casse près ($where)")
        } + scan.unreadable.toSortedMap().map { (rel, error) -> ScanNote(rel, kindOf(error), "dossier illisible ($where) : $error") } +
            scan.undecodable.sorted().map {
                // Dans un dossier chiffré, c'est le plus souvent un fichier qu'on y a posé en clair.
                val kind = if (side.client is CryptStorageClient) FileErrorKind.Undecryptable else FileErrorKind.NameNotAllowed
                ScanNote(it, kind, "nom illisible ($where)")
            } +
            scan.unresolvedSwaps.sorted().map {
                ScanNote(it, FileErrorKind.Other, "fichier mis de côté, nom d'origine incertain : à renommer ($where)")
            } + scan.doubled.toSortedMap().map { (real, shown) ->
                ScanNote(shown, FileErrorKind.NameNotAllowed,
                    "copie de « $real » sous un autre nom : à renommer comme sur l'autre stockage ($where)")
            }
    }

    private fun emptiedFailure(setup: Setup, emptied: Set<JobSide>): RunFailure =
        if (JobSide.Local in emptied) RunFailure.FolderEmptied(setup.source.id, setup.sourceRoot)
        else RunFailure.FolderEmptied(setup.destination.id, setup.destinationRoot)

    /**
     * Des noms de [side] qui ne diffèrent que par la casse ou la forme Unicode : un seul est synchronisé, les autres sont
     * signalés. Le fichier de la dernière synchro garde sa place, un nouveau venu n'est jamais copié sur lui en face : on
     * prend celui qui n'a pas changé depuis, sinon celui qui a le nom noté dans l'état ou celui d'en face, sinon le premier.
     */
    private fun chooseTwins(side: Side, scan: SideScan, other: SideScan, base: Map<String, FileStateEntity>): SideScan {
        if (scan.twins.isEmpty()) return scan
        val chosen = scan.twins.mapValues { (key, all) ->
            val b = base[key]
            val synced = all.filter { b != null && unchanged(side, it.entry, b) }.ifEmpty { all }
            synced.firstOrNull { it.rel == b?.path } ?: synced.firstOrNull { it.rel == other.items[key]?.rel } ?: synced.first()
        }
        val folders = chosen.filterValues { it.isDirectory }.mapValues { it.value.rel }
        return scan.copy(items = scan.items + chosen, folders = scan.folders + folders)
    }

    /** [entry] a encore, sur [side], la taille et la date de la dernière synchro. */
    private fun unchanged(side: Side, entry: RemoteEntry, base: FileStateEntity): Boolean {
        if (entry.isDirectory || base.isDirectory) return entry.isDirectory == base.isDirectory
        val (size, modified) = if (side.kind == FileComparator.SideKind.Source) base.srcSize to base.srcModified
        else base.dstSize to base.dstModified
        return entry.size == size && FileComparator.sameTime(entry.modifiedAt, modified, side.caps.mtimeToleranceMs)
    }

    /**
     * Une version 0.4 a pu recopier en face un fichier sous le nom que le serveur montrait (« CSHOFG~F » pour « Vol. 2. »).
     * Tant que cette copie est là, le vrai nom et l'autre désignent le même fichier : ni l'un ni l'autre n'est copié ni
     * supprimé, d'aucun côté, et c'est signalé. Sans elle, le fichier est comparé sous son vrai nom.
     */
    private fun holdAliases(session: Session, scan: SideScan, other: SideScan): SideScan {
        if (scan.aliases.isEmpty()) return scan
        val doubled = scan.aliases.filterValues { shown ->
            session.key(shown).let { it in other.items || it in other.folders || it in other.ignored }
        }
        return scan.copy(notFollowed = scan.notFollowed + doubled.keys + doubled.values, doubled = doubled)
    }

    /**
     * Le premier élément de [rel] que [side] refuserait (caractère interdit, trop long), sans revoir un dossier [known].
     * Un nom que le serveur montrerait sous un autre est refusé même dans un dossier qui existe déjà.
     */
    private fun refusedPart(side: Side, rel: String, known: (String) -> Boolean): String? {
        var end = rel.length
        while (end > 0) {
            val prefix = rel.substring(0, end)
            if (end < rel.length && known(prefix)) break
            end = rel.lastIndexOf('/', end - 1)
        }
        return rel.split('/').firstOrNull { side.caps.isMangled(it) }
            ?: rel.substring(end.coerceAtLeast(0)).split('/').firstOrNull { part ->
                side.caps.forbiddenNameChars.any { it in part } || bytes(part) > side.caps.maxNameBytes
            }
    }

    /** [confirmedSides] : dossiers vidés montrés par l'Analyse, puis confirmés ; un autre dossier vidé arrête tout. */
    private suspend fun buildPlan(
        session: Session,
        dryRun: Boolean,
        progress: Progress,
        started: Long,
        confirmedSides: Set<JobSide> = emptySet(),
    ): PlanResult {
        val setup = session.setup
        val jobId = setup.job.id
        val base = db.fileStates().forJob(jobId).associateBy { it.key }

        // 3. Racines : celle du côté qui envoie doit exister (jamais créer un dossier vide en face duquel tout serait
        // supprimé) ; celle du côté qui reçoit est créée au premier passage seulement.
        val creatable = creatableSide(session)
        val required = if (creatable === session.src) session.dst else session.src
        val requiredRoot = on(required) { statRoot(required) }
        if (requiredRoot == null || !requiredRoot.isDirectory) {
            throw PlanFailure(RunFailure.FolderMissing(required.storage.id, required.root))
        }
        val creatableRoot = on(creatable) { statRoot(creatable) }
        var creatableMissing = false
        if (creatableRoot == null || !creatableRoot.isDirectory) {
            if (creatableRoot != null || !firstPass(setup, base)) {
                throw PlanFailure(RunFailure.FolderMissing(creatable.storage.id, creatable.root))
            }
            if (dryRun) creatableMissing = true else on(creatable) { creatable.client.mkdirs(creatable.root) }
        }
        val srcMissing = creatableMissing && creatable === session.src
        val dstMissing = creatableMissing && creatable === session.dst

        // 4. Parcours.
        progress.phase(SyncPhase.Scanning)
        // Les deux côtés en même temps : chacun a son propre client. L'erreur de la source reste prioritaire, comme
        // quand ils passaient l'un après l'autre ; une erreur de la source arrête aussitôt le parcours en face.
        val (scannedSrc, scannedDst) = coroutineScope {
            val dstJob = async {
                runCatching {
                    if (dstMissing) SideScan.Empty else on(session.dst) {
                        Scanner(session.dst.client, setup.destinationRoot, session.filter, session.caseInsensitive,
                            session.dst.scanParallelism, retryDelaysMs = retryDelaysMs).scan()
                    }
                }
            }
            val srcResult = runCatching {
                if (srcMissing) SideScan.Empty else on(session.src) {
                    Scanner(session.src.client, setup.sourceRoot, session.filter, session.caseInsensitive,
                        session.src.scanParallelism, retryDelaysMs = retryDelaysMs, closed = session.src.closed).scan()
                }
            }
            val srcScan = srcResult.getOrElse {
                dstJob.cancel()
                throw it
            }
            srcScan to dstJob.await().getOrThrow()
        }
        var srcScan = chooseTwins(session.src, scannedSrc, scannedDst, base)
        var dstScan = chooseTwins(session.dst, scannedDst, srcScan, base)
        progress.update { it.copy(sourceFiles = srcScan.fileCount, sourceBytes = srcScan.bytes, destinationBytes = dstScan.bytes) }

        // Échanges interrompus (`.allsync-swap-*`) : on remet l'original à sa place avant de comparer. L'analyse à blanc
        // ne touche à rien : elle compte l'original comme déjà remis (sinon le fichier passerait pour supprimé).
        var pendingRecovery = false
        if (dryRun) {
            val (d, dPending) = on(session.dst) { pendingSwaps(session, session.dst, dstScan, srcScan, base) }
            val (s, sPending) = on(session.src) { pendingSwaps(session, session.src, srcScan, dstScan, base) }
            pendingRecovery = dPending || sPending
            dstScan = d
            srcScan = s
        } else {
            dstScan = on(session.dst) { recoverSwaps(session, session.dst, dstScan, srcScan, base) }
            srcScan = on(session.src) { recoverSwaps(session, session.src, srcScan, dstScan, base) }
        }
        srcScan = holdAliases(session, srcScan, dstScan)
        dstScan = holdAliases(session, dstScan, srcScan)
        // Garde-fou « côté vidé » (après la remise en place des échanges) : l'état connaît des fichiers mais un côté, lu
        // sans erreur, n'en montre aucun. L'Analyse le dit et montre ce qui serait fait ; une synchro ne le fait que
        // confirmé là. Pas pour « … puis supprimer », qui vide le côté qui envoie et ne supprime jamais en face.
        // « Envoyer uniquement » avec un téléphone vidé : rien à copier ni à supprimer, et l'état reste tel quel (si les
        // fichiers reviennent, on saura encore ce qui a changé en face).
        // Ce qui est inconnu d'un côté (illisible, lien non suivi) ne compte pas : il n'est ni vide ni supprimé.
        val unknown = UnknownKeys((srcScan.unknown + dstScan.unknown).map { session.key(it) })
        val baseFiles = base.values.count {
            !it.isDirectory && it.key !in unknown && !GlobFilter.isAlwaysSkipped(it.path) &&
                session.filter.accepts(it.path, false)
        }
        val emptied = LinkedHashSet<JobSide>()
        if (baseFiles > 0 && !setup.method.deletesAfterTransfer) {
            if (srcScan.fileCount == 0) emptied += JobSide.Local
            if (dstScan.fileCount == 0) emptied += JobSide.Remote
        }
        val nothingToSend = setup.method == SyncMethod.SendOnly && JobSide.Local in emptied
        if (nothingToSend) emptied.clear()
        if (!dryRun && !confirmedSides.containsAll(emptied)) throw PlanFailure(emptiedFailure(setup, emptied))

        val srcItems = srcScan

        // 5. Comparaison.
        progress.phase(SyncPhase.Comparing)
        val srcHashes = HashMap<String, String>()
        val dstHashes = HashMap<String, String>()
        val job = currentCoroutineContext()[Job]
        val cmp = FileComparator(
            srcTolerance = session.src.caps.mtimeToleranceMs,
            dstTolerance = session.dst.caps.mtimeToleranceMs,
            compareByHash = setup.compareByHash,
        ) { kind, item ->
            val side = session.side(kind)
            try {
                Sha256.of(side.client, side.abs(item.rel), job).also {
                    if (kind == FileComparator.SideKind.Source) srcHashes[item.rel] = it else dstHashes[item.rel] = it
                }
            } catch (e: StorageException) {
                if (e.error.connectionLevel) throw SideFailure(side.storage.id, side.root, e.error, e)
                null
            }
        }

        val keys = (srcItems.items.keys + dstScan.items.keys + base.keys).toSortedSet()
        val classified = ArrayList<Classified>(keys.size)
        val mismatched = HashSet<String>()
        val hidden = ArrayList<IgnoredFile>()
        for (key in keys) {
            val s = srcItems.items[key]
            val d = dstScan.items[key]
            if (key in unknown) {
                val seen = s ?: d
                hidden += IgnoredFile(
                    seen?.rel ?: base[key]?.path ?: key, seen?.isDirectory ?: (base[key]?.isDirectory == true),
                    seen?.takeIf { !it.isDirectory }?.entry?.size, unreadable = true,
                )
                continue
            }
            // Un nom que l'autre côté refuse n'a pas pu y être supprimé : l'état (d'une version qui ne le voyait pas) ne
            // compte pas, le fichier est « à copier » et l'erreur de nom est signalée.
            val b = base[key]?.takeUnless {
                d == null && s != null && refusedPart(session.dst, s.rel) { p -> session.key(p) in dstScan.folders } != null ||
                    s == null && d != null && refusedPart(session.src, d.rel) { p -> session.key(p) in srcItems.folders } != null
            }
            if (s == null && d == null && b != null && !session.filter.accepts(b.path, b.isDirectory)) {
                // Filtré maintenant : l'ancien état est oublié, rien n'est touché.
                classified += Classified(key, Situation.Gone, null, null, b, Newer.Unknown)
                continue
            }
            if (mismatched.any { key.startsWith("$it/") }) continue // contenu d'un conflit fichier/dossier
            val c = Classifier.classify(key, s, d, b, cmp)
            if (c.situation == Situation.TypeMismatch) mismatched += key
            classified += c
        }

        // Fichiers renommés d'un côté : renommés en face au lieu d'être recopiés puis supprimés.
        val twins = srcItems.twins.keys + dstScan.twins.keys
        val pairs = Renames(setup.method, base, classified.associateBy { it.key }, cmp, { session.side(it).caps.mtimeToleranceMs }) { c ->
            c.key !in twins && (c.base == null || session.filter.accepts(c.base.path, false))
        }.find()
        val renamed = pairs.filter { !it.done }.associate { it.new.key to it.old }
        val renamedAway = renamed.values.map { it.key }.toSet()
        // Déjà renommés des deux côtés : il ne reste que l'état à écrire.
        val renamedBefore = pairs.filter { it.done }.map { it.new.key }.toSet()
        classified.replaceAll { if (it.key in renamedBefore) it.copy(situation = Situation.Identical) else it }

        val conflictRows = db.conflicts().forJob(jobId).associateBy { it.key }
        val actions = ArrayList<PlannedAction>()
        val conflictKeys = HashSet<String>()
        val unapplicable = HashSet<String>()
        var identical = 0
        var compared = 0
        for (c in classified) {
            val isDir = (c.source ?: c.destination)?.isDirectory ?: (c.base?.isDirectory ?: false)
            if (!isDir && (c.source != null || c.destination != null)) compared++
            if (c.key in renamedAway) continue
            renamed[c.key]?.let { old ->
                actions += renameAction(c, old)
                continue
            }
            val usesPolicy = Decisions.usesPolicy(c.situation, setup.method)
            val row = conflictRows[c.key]
            // Un choix ne vaut que pour les versions montrées à l'utilisateur : sinon le conflit est de nouveau à trancher.
            val stale = row?.choice != null && !(row.reason == c.situation.conflictReason.name &&
                seen(row, c.source?.entry, c.destination?.entry, session))
            if (stale) unapplicable += c.key
            val choice = if (usesPolicy && !stale) row?.choice?.let { enumOr(it, ConflictChoice.Both) } else null
            var type = Decisions.decide(c.situation, setup.method, isDir, setup.policy, choice, c.newer)
            // « … puis supprimer » ne garde pas d'état : ce qui n'est pas déplacé est oublié.
            if (setup.method.deletesAfterTransfer && c.base != null && (type == null || type == ActionType.RecordState)) {
                type = ActionType.ForgetState
            }
            if (nothingToSend && type == ActionType.ForgetState) continue
            // Un dossier qui contient quelque chose d'inconnu n'est pas vide : il reste.
            if (isDir && (type == ActionType.DeleteOnDestination || type == ActionType.DeleteOnSource) &&
                unknown.anyUnder(c.key)
            ) {
                continue
            }
            if (usesPolicy && (type == ActionType.Conflict || choice != null)) conflictKeys += c.key
            // Choix que le moteur ne sait pas appliquer (fichier contre dossier) : le conflit reste « À trancher ».
            if (type == ActionType.Conflict && choice != null) unapplicable += c.key
            when (type) {
                // Rien à faire avec cette méthode (fichier seulement du côté qui reçoit, ou modifié là) : pas « identique ».
                null -> Unit
                ActionType.RecordState -> {
                    if (!isDir) identical++
                    if (stateOutdated(c)) actions += action(session, c, type, isDir)
                }
                ActionType.ForgetState -> if (c.base != null) actions += action(session, c, type, isDir)
                else -> actions += action(session, c, type, isDir)
            }
        }
        actions.sortWith(PlanOrder.comparator)

        // Conflits : on enregistre ceux à trancher (en gardant les choix déjà faits), on oublie ceux qui n'en sont plus.
        val now = clock()
        val byKey = classified.associateBy { it.key }
        for ((key, row) in conflictRows) {
            if (key !in conflictKeys && key !in unknown) db.conflicts().delete(row.id)
        }
        val conflicts = conflictKeys.sorted().map { key ->
            val c = byKey.getValue(key)
            val row = conflictRows[key]?.let { if (key in unapplicable) it.copy(choice = null) else it }
            val entity = conflictEntity(jobId, c, row, now, runId = null)
            val id = db.conflicts().upsert(entity)
            entity.copy(id = if (row != null) row.id else id).toModel()
        }

        // Restes à nettoyer : seulement du côté que ce job écrit.
        val leftovers = (if (setup.writesSource) leftoversOf(session, session.src, srcItems, dstScan) else emptyList()) +
            (if (setup.writesDestination) leftoversOf(session, session.dst, dstScan, srcItems) else emptyList())
        val notes = scanNotes(srcItems, session.src) + scanNotes(dstScan, session.dst) +
            leftovers.filter { it.own && it.onlyCopy }.map {
                ScanNote(it.item.rel, FileErrorKind.Other,
                    "copie interrompue gardée : ce fichier n'est plus d'aucun côté (${it.side.storage.name})")
            }

        val plan = SyncPlan(
            jobId = jobId,
            createdAt = clock(),
            durationMs = (clock() - started).coerceAtLeast(0),
            actions = actions,
            conflicts = conflicts,
            compared = compared,
            identical = identical,
            // Les doublons de casse et les dossiers illisibles sont signalés comme erreurs de fichier (§12, Q18-19).
            ignoredFiles = (srcItems.ignored + dstScan.ignored).values + hidden,
            sourceFiles = srcItems.fileCount,
            sourceBytes = srcItems.bytes,
            destinationBytes = dstScan.bytes,
            jobSignature = setup.signature,
            pendingRecovery = pendingRecovery,
            destinationFiles = dstScan.fileCount,
            firstSync = base.isEmpty(),
            notes = notes,
            sourceFolders = srcItems.folders,
            destinationFolders = dstScan.folders,
            emptiedSides = emptied,
            incomplete = srcScan.unreadable.isNotEmpty() || dstScan.unreadable.isNotEmpty() || hidden.isNotEmpty(),
            conflictKeys = conflictKeys,
        )
        return PlanResult(plan, srcItems, dstScan, srcHashes, dstHashes, firstSync = base.isEmpty(), leftovers = leftovers)
    }

    /** Les deux versions sont encore celles que la ligne [row] décrit (absence comprise). */
    private fun seen(row: ConflictEntity, source: RemoteEntry?, destination: RemoteEntry?, session: Session): Boolean {
        fun same(e: RemoteEntry?, size: Long?, modified: Long?, side: Side) = if (e == null) size == null else
            size == e.size && (e.isDirectory || FileComparator.sameTime(e.modifiedAt, modified, side.caps.mtimeToleranceMs))
        return same(source, row.srcSize, row.srcModified, session.src) &&
            same(destination, row.dstSize, row.dstModified, session.dst)
    }

    /** Le côté dont la racine peut être créée au premier passage : celui qui reçoit (le distant à double sens). */
    private fun creatableSide(session: Session): Side = if (session.setup.receives) session.src else session.dst

    /**
     * Premier passage du job : aucun état connu (et, pour « … puis supprimer », qui n'en garde pas, aucune synchro
     * réussie : sinon un dossier disparu côté réception serait recréé vide à chaque fois).
     */
    private fun firstPass(setup: Setup, base: Map<String, FileStateEntity>): Boolean =
        base.isEmpty() && (!setup.method.deletesAfterTransfer || setup.job.lastSuccessAt == null)

    private suspend fun statRoot(side: Side): RemoteEntry? = try {
        side.client.stat(side.root)
    } catch (e: StorageException) {
        if (e.error.connectionLevel) throw e
        when (e.error) {
            is StorageError.NotFound, is StorageError.NotADirectory -> null
            else -> throw e
        }
    }

    /** Un original mis de côté : [rel] là où il est, [target] là où il était. */
    private class Swap(val rel: String, val entry: RemoteEntry, val target: String, val owner: String)

    /**
     * @property sure originaux mis de côté dont le vrai nom est certain.
     * @property unresolved les autres, laissés en place et signalés ; [held] : les fichiers dont on ne sait alors plus rien.
     * @property emptyDirs dossiers d'échange vides ; [recheck] : les fichiers qui ont pu en sortir pendant le parcours.
     */
    private class Swaps(
        val sure: List<Swap> = emptyList(),
        val unresolved: List<String> = emptyList(),
        val held: Set<String> = emptySet(),
        val emptyDirs: List<String> = emptyList(),
        val recheck: Set<String> = emptySet(),
    )

    private fun swapsOf(session: Session, side: Side, scan: SideScan, other: SideScan, base: Map<String, FileStateEntity>): Swaps {
        val flat = scan.leftovers.filter { StoragePaths.name(it.rel).startsWith(GlobFilter.SWAP_PREFIX) }
        if (flat.isEmpty() && scan.swapDirs.isEmpty()) return Swaps()
        val sure = ArrayList<Swap>()
        val unresolved = ArrayList<String>()
        val held = HashSet<String>()
        val emptyDirs = ArrayList<String>()
        val recheck = HashSet<String>()
        fun parentOf(rel: String) = rel.substringBeforeLast('/', "")
        fun child(parent: String, name: String) = if (parent.isEmpty()) name else "$parent/$name"
        // Les noms connus d'un dossier, de ce côté, en face et dans l'état.
        val known by lazy {
            (scan.items.values.map { it.rel } + other.items.values.map { it.rel } + base.values.map { it.path }).toSet()
                .groupBy { session.key(parentOf(it)) }
        }
        fun namesIn(parent: String) = known[session.key(parent)].orEmpty().map { StoragePaths.name(it) }.toSet()
        fun missingIn(parent: String, accept: (String) -> Boolean) = namesIn(parent).filter(accept)
            .map { child(parent, it) }.filter { session.key(it) !in scan.items }
        for (item in flat) {
            val name = StoragePaths.name(item.rel)
            val original = name.removePrefix(GlobFilter.SWAP_PREFIX).substringAfter('-', "")
            val parent = parentOf(item.rel)
            if (original.isEmpty()) {
                unresolved += item.rel
                held += missingIn(parent) { true }
                continue
            }
            if (!maybeShortened(name, side.caps.maxNameBytes)) {
                sure += Swap(item.rel, item.entry, child(parent, original), swapOwner(name))
                continue
            }
            // Nom raccourci (jusqu'à la version 0.4), qui porte l'empreinte du nom entier : le vrai est celui qui la donne.
            val id = name.removeSuffix(original)
            val matches = namesIn(parent).filter { truncateName(id + it, side.caps.maxNameBytes) == name }
            if (matches.size == 1) {
                sure += Swap(item.rel, item.entry, child(parent, matches.single()), swapOwner(name))
            } else {
                unresolved += item.rel
                val start = session.key(original.substringBeforeLast('~')).dropLast(2)
                held += missingIn(parent) { session.key(it).startsWith(start) }
            }
        }
        for (dir in scan.swapDirs) {
            val parent = parentOf(dir.rel)
            dir.files.orEmpty().forEach { f ->
                val rel = child(dir.rel, f.name)
                sure += Swap(rel, f, child(parent, f.name), swapOwner(StoragePaths.name(dir.rel)))
            }
            // Seuls les noms trop longs passent par ces dossiers.
            val id = StoragePaths.name(dir.rel)
            fun candidates() = missingIn(parent) { bytes("$id-$it") > side.caps.maxNameBytes }
            if (dir.files == null) {
                unresolved += dir.rel
                held += candidates()
            } else if (dir.files.isEmpty()) {
                emptyDirs += dir.rel
                recheck += candidates()
            }
        }
        return Swaps(sure, unresolved, held, emptyDirs, recheck)
    }

    /** Le remplacement d'un autre s'est fini pendant le parcours : le fichier est de nouveau là, pas supprimé. */
    private suspend fun recheck(session: Session, side: Side, swaps: Swaps, items: MutableMap<String, ScanItem>) {
        for (rel in swaps.recheck) {
            val e = side.client.stat(side.abs(rel)) ?: continue
            if (session.filter.accepts(rel, e.isDirectory)) items[session.key(rel)] = ScanItem(rel, e)
        }
    }

    /** Supprime le dossier d'échange qui contenait [swapPath], s'il y en a un et qu'il est vide. */
    private suspend fun dropSwapDir(side: Side, swapPath: String) {
        val dir = StoragePaths.parent(swapPath)
        if (!StoragePaths.name(dir).startsWith(GlobFilter.SWAP_PREFIX)) return
        if (side.client.list(dir).isEmpty()) side.client.delete(dir)
    }

    /**
     * Un `.allsync-swap-<n>-<nom>` est l'original mis de côté pendant un remplacement : s'il n'y a plus de `<nom>`,
     * le remplacement a été coupé avant la fin et on remet l'original ; sinon il devient une ancienne version (ou est
     * supprimé sans versions gardées).
     *
     * Celui d'un autre job ou d'un autre téléphone est peut-être un remplacement en train de se faire : on ne remet
     * l'original que s'il manque encore après une attente, et on ne range rien d'autre. Un original qui ne peut pas être
     * remis est marqué inconnu : il existe encore, il ne faut pas le prendre pour supprimé.
     */
    private suspend fun recoverSwaps(
        session: Session,
        side: Side,
        scan: SideScan,
        other: SideScan,
        base: Map<String, FileStateEntity>,
    ): SideScan {
        val swaps = swapsOf(session, side, scan, other, base)
        val items = HashMap(scan.items)
        val unknown = UnknownKeys(scan.unknown.map { session.key(it) })
        recheck(session, side, swaps, items)
        val held = HashSet(swaps.held)
        var waited = false
        for (swap in swaps.sure) {
            val rel = swap.target
            val key = session.key(rel)
            if (key in unknown) continue
            val owner = swap.owner
            val own = owner.isEmpty() || owner == session.setup.tag
            fun found(e: RemoteEntry) {
                if (items[key] == null && session.filter.accepts(rel, e.isDirectory)) items[key] = ScanItem(rel, e)
            }
            try {
                var there = items[key]?.entry ?: side.client.stat(side.abs(rel))
                if (there == null && !own) {
                    if (!waited) delay(retryDelaysMs.lastOrNull() ?: 0)
                    waited = true
                    there = side.client.stat(side.abs(rel))
                    // Ni l'original ni son remplaçant : l'autre exécution est encore en train d'écrire.
                    if (there == null && side.client.stat(side.abs(swap.rel)) == null) {
                        held += rel
                        continue
                    }
                }
                // Mis en place depuis le parcours : présent, pas supprimé.
                there?.let(::found)
                if (there == null) {
                    side.client.rename(side.abs(swap.rel), side.abs(rel))
                    side.client.stat(side.abs(rel))?.let(::found)
                } else if (!own) {
                    continue
                } else if (session.setup.keepVersions > 0) {
                    moveToVersions(side, rel, swap.entry)
                } else {
                    side.client.delete(side.abs(swap.rel))
                }
                dropSwapDir(side, side.abs(swap.rel))
            } catch (e: StorageException) {
                if (e.error.connectionLevel) throw e
                if (items[key] == null) held += rel
            }
        }
        for (dir in swaps.emptyDirs) {
            if (swapOwner(StoragePaths.name(dir)) != session.setup.tag) continue
            try {
                dropSwapDir(side, side.abs("$dir/x"))
            } catch (e: StorageException) {
                if (e.error.connectionLevel) throw e
            }
        }
        return scan.copy(items = items, notFollowed = scan.notFollowed + held, unresolvedSwaps = swaps.unresolved)
    }

    /** Analyse à blanc : ce que [recoverSwaps] remettrait en place, sans rien toucher ; vrai s'il y a quelque chose à remettre. */
    private suspend fun pendingSwaps(
        session: Session,
        side: Side,
        scan: SideScan,
        other: SideScan,
        base: Map<String, FileStateEntity>,
    ): Pair<SideScan, Boolean> {
        val swaps = swapsOf(session, side, scan, other, base)
        val items = HashMap(scan.items)
        val unknown = UnknownKeys(scan.unknown.map { session.key(it) })
        recheck(session, side, swaps, items)
        var changed = false
        for (swap in swaps.sure) {
            val rel = swap.target
            val key = session.key(rel)
            if (key in unknown || items[key] != null) continue
            // Mis en place depuis le parcours (remplacement d'un autre en cours) : présent, pas supprimé.
            val there = side.client.stat(side.abs(rel)) ?: swap.entry.copy(path = side.abs(rel))
            if (session.filter.accepts(rel, there.isDirectory)) items[key] = ScanItem(rel, there)
            changed = true
        }
        return scan.copy(items = items, notFollowed = scan.notFollowed + swaps.held, unresolvedSwaps = swaps.unresolved) to changed
    }

    /**
     * Déplace [entry] vers `.allsync/versions/<rel>/<nom>.<AAAAMMJJ-HHmmss>.<ext>` (heure UTC) ; renvoie le nouveau
     * chemin. [onDir] reçoit le dossier de versions (pour le tri de fin d'exécution).
     */
    private suspend fun moveToVersions(on: Side, rel: String, entry: RemoteEntry, onDir: (String) -> Unit = {}): String {
        val dirRel = "${GlobFilter.INTERNAL_DIR}/versions/$rel"
        val dir = on.abs(dirRel)
        on.client.mkdirs(dir)
        val stamp = VERSION_STAMP.format(Instant.ofEpochMilli(clock()).atZone(ZoneOffset.UTC))
        var n = 1
        while (true) {
            val candidate = versionName(StoragePaths.name(rel), stamp, n, on.caps.maxNameBytes)
            val target = StoragePaths.join(dir, candidate)
            try {
                on.client.rename(entry.path, target)
                onDir(dir)
                return target
            } catch (e: StorageException) {
                if (e.error !is StorageError.AlreadyExists || n > 50) throw e
                n++
            }
        }
    }

    /** L'état enregistré ne correspond plus aux deux côtés (ou n'existe pas) : il faut l'écrire. */
    private fun stateOutdated(c: Classified): Boolean {
        val b = c.base ?: return true
        val src = c.source ?: return true
        val s = src.entry
        val d = c.destination?.entry ?: return true
        if (b.isDirectory) return false
        return b.srcSize != s.size || b.srcModified != s.modifiedAt || b.dstSize != d.size || b.dstModified != d.modifiedAt ||
            b.path != src.rel
    }

    private fun action(session: Session, c: Classified, type: ActionType, isDir: Boolean): PlannedAction {
        val s = c.source
        val d = c.destination
        val path = (if (readsDestination(session.setup, type)) d?.rel ?: s?.rel else s?.rel ?: d?.rel)
            ?: c.base?.path ?: c.key
        val alreadyCopied = !isDir && c.situation == Situation.Identical &&
            (type == ActionType.MoveToDestination && d != null || type == ActionType.MoveToSource && s != null)
        val size = actionSize(session.setup, type, s?.entry, d?.entry, alreadyCopied)
        return PlannedAction(c.key, path, type, isDir, s?.entry, d?.entry, if (isDir) 0 else size, alreadyCopied)
    }

    /** [new] d'un seul côté est [old] renommé : de l'autre côté, [old] prend le même nom. */
    private fun renameAction(new: Classified, old: Classified): PlannedAction {
        val type = if (new.source != null) ActionType.RenameOnDestination else ActionType.RenameOnSource
        val there = if (new.source != null) old.destination!! else old.source!!
        return PlannedAction(new.key, (new.source ?: new.destination!!).rel, type, false, new.source?.entry, new.destination?.entry,
            old = OldFile(old.key, there.entry))
    }

    /** L'action lit (ou vise) le côté distant : chemin et date attendue pris de ce côté. */
    private fun readsDestination(setup: Setup, type: ActionType): Boolean = when (type) {
        ActionType.CopyToSource, ActionType.MkdirOnSource, ActionType.DeleteOnDestination, ActionType.MoveToSource,
        ActionType.RenameOnSource -> true
        ActionType.KeepBoth -> setup.receives
        else -> false
    }

    /**
     * Octets à transférer. Un déplacement dont la copie est déjà faite ([alreadyCopied], voir
     * [PlannedAction.alreadyCopied]) ne transfère rien : 0.
     */
    private fun actionSize(setup: Setup, type: ActionType, s: RemoteEntry?, d: RemoteEntry?, alreadyCopied: Boolean): Long =
        when (type) {
            ActionType.CopyToDestination -> s?.size ?: 0
            ActionType.CopyToSource -> d?.size ?: 0
            ActionType.MoveToDestination -> if (alreadyCopied) 0 else s?.size ?: 0
            ActionType.MoveToSource -> if (alreadyCopied) 0 else d?.size ?: 0
            ActionType.KeepBoth -> when (setup.method.direction) {
                SyncDirection.TwoWay -> (s?.size ?: 0) + (d?.size ?: 0)
                SyncDirection.Send -> s?.size ?: 0
                SyncDirection.Receive -> d?.size ?: 0
            }
            else -> 0
        }

    private fun conflictEntity(jobId: Long, c: Classified, row: ConflictEntity?, now: Long, runId: Long?) = ConflictEntity(
        id = row?.id ?: 0,
        jobId = jobId,
        key = c.key,
        path = c.source?.rel ?: c.destination?.rel ?: c.base?.path ?: c.key,
        reason = c.situation.conflictReason.name,
        srcSize = c.source?.entry?.size,
        srcModified = c.source?.entry?.modifiedAt,
        dstSize = c.destination?.entry?.size,
        dstModified = c.destination?.entry?.modifiedAt,
        choice = row?.choice,
        detectedAt = row?.detectedAt ?: now,
        runId = runId ?: row?.runId,
    )

    // ---- Exécution ----------------------------------------------------------------------------------------------

    /** Un fichier ou dossier traité : son issue. */
    private sealed interface ItemResult {
        data object Done : ItemResult
        data class Skipped(val reason: String) : ItemResult
        data class Failed(val kind: FileErrorKind, val message: String?, val error: StorageError?) : ItemResult

        /** Rien n'a été renommé : à copier sous le nouveau nom, puis à supprimer sous l'ancien. */
        data object NotRenamed : ItemResult

        /**
         * Pas assez de place pendant que d'autres fichiers se copiaient : rien n'est décidé, à refaire seul. [next] : tout de
         * suite (le stockage est plein), sinon après les autres.
         */
        data class Alone(val next: Boolean) : ItemResult
    }

    private sealed interface CopyResult {
        val result: ItemResult

        class Copied(val from: RemoteEntry, val to: RemoteEntry, val fromRel: String, val toRel: String, val hash: String?) :
            CopyResult {
            override val result: ItemResult get() = ItemResult.Done
        }

        class NotCopied(override val result: ItemResult) : CopyResult
    }

    /** Un arrêt de toute l'exécution pendant les transferts. */
    private class FatalError(val failure: RunFailure, val settingsChanged: Boolean = false) : Exception(failure.toString())

    /** Une autre copie a échoué pour toute la synchro ([FatalError]) : celle-ci s'arrête, reprise plus tard. */
    private class StoppedCopy : Exception("arrêt")

    /** La copie en cours a été arrêtée par une longue pause : à refaire (ou à continuer) après la reprise. */
    private class PausedCopy : Exception("pause")

    /**
     * Une exécution. Pendant les transferts, plusieurs fichiers se copient à la fois ([transferAll]) : tout le code de cette
     * classe tourne alors sur un seul fil à la fois (seuls les clients passent sur d'autres), et ses champs n'ont pas besoin
     * de verrou tant qu'aucune suspension ne sépare une lecture de l'écriture qui en dépend. Le reste a le sien : [runLock],
     * [pauseLock], [roomLock], [dirLock], et [Progress], appelé aussi depuis les fils des transferts.
     */
    private inner class Execution(
        private val setup: Setup,
        private val request: SyncRequest,
        private val control: RunControl,
        listener: SyncListener,
    ) {
        private val jobId = setup.job.id

        /** Changé pendant les transferts par [saveRun] seulement. */
        private lateinit var run: RunEntity
        private val runLock = Mutex()
        private val pauseLock = Mutex()
        private val roomLock = Mutex()
        private val dirLock = Mutex()

        /** Place que prendront encore les copies en cours vers le téléphone, par ligne de `run_items`. */
        private val rooms = HashMap<Long, RoomTaken>()

        /** Ce qui arrête toute l'exécution pendant que d'autres fichiers se copient ([FatalError], ou un arrêt). */
        @Volatile private var fatal: Exception? = null
        private lateinit var progress: Progress
        private val listener = listener
        private var session: Session? = null
        private val versionDirs = LinkedHashSet<Pair<FileComparator.SideKind, String>>()
        private val usedTemps = HashSet<Pair<FileComparator.SideKind, String>>()
        /** Dossiers (clés) d'où un fichier a été renommé : leur suppression fait partie du renommage, elle n'est pas comptée. */
        private val renamedFolders = HashSet<String>()
        /** Dossiers (relatifs) d'où « … puis supprimer » a retiré un fichier : supprimés en fin d'exécution s'ils sont vides. */
        private val emptiedFolders = LinkedHashSet<Pair<FileComparator.SideKind, String>>()
        /**
         * Dossiers dont on sait, pendant cette exécution, qu'ils existent (vus au parcours, créés par une action
         * « dossier » ou par une copie), par côté et clé de comparaison du chemin complet : une copie n'appelle `mkdirs`
         * qu'une fois par dossier au lieu d'une fois par fichier (en SMB, `mkdirs` revoit chaque niveau du chemin).
         * Un dossier supprimé par l'exécution en sort ; un dossier supprimé par quelqu'un d'autre est recréé par
         * [copyFile] quand l'envoi échoue.
         */
        private val knownDirs = HashSet<Pair<FileComparator.SideKind, String>>()
        /** Dossiers réels de chaque côté : clé de comparaison → chemin relatif (voir [SyncPlan.sourceFolders]). */
        private val folders = FileComparator.SideKind.entries.associateWith { HashMap<String, String>() }
        /** Octets envoyés par cette exécution dans chaque temporaire : un nouvel essai continue au lieu de recommencer. */
        private val sentTemps = HashMap<Pair<FileComparator.SideKind, String>, Long>()
        /** Ce que cette exécution allait mettre en place sous chaque nom final (entrée du temporaire, empreinte). */
        private val placing = HashMap<Pair<FileComparator.SideKind, String>, Pair<RemoteEntry, String?>>()
        private val errorKinds = HashMap<FileErrorKind, Int>()
        private var noSpaceStreak = 0
        /** Exécution coupée par une perte de connexion dont on reprend les temporaires. */
        private var cutRunId: Long? = null
        /** [cutRunId], si c'est bien le réseau qui l'a coupée, avec les mêmes réglages. */
        private var networkCutRunId: Long? = null
        /** Ce que l'utilisateur avait confirmé pour la synchro coupée que celle-ci reprend. */
        private var approval: Confirmation? = null
        /** Le plan de cette exécution est dans `run_items` (à la place de ce qu'elle reprenait). */
        private var planWritten = false
        private var incompletePlan = false
        private var nextSeq = 0
        /** Lignes de l'exécution reprise qui avaient un temporaire, par (action, chemin). */
        private var resumeTemps: Map<Pair<String, String>, RunItemEntity> = emptyMap()

        suspend fun execute(): SyncOutcome {
            val started = clock()
            // Un plan que l'utilisateur vient de confirmer remplace l'exécution interrompue ; ses temporaires servent encore.
            val confirmedPlan = request.plan?.takeIf { it.deletionsConfirmed && request.trigger == RunTrigger.Manual && usable(it) }
            val carried = ArrayList<RunItemEntity>()
            val resumed = takeResumableRun(started, replacedBy = confirmedPlan, carried = carried)
            run = resumed?.copy(state = RunState.Running.name, phase = SyncPhase.Connecting.name, errors = 0)
                ?: RunEntity(
                    jobId = jobId,
                    trigger = request.trigger.name,
                    state = RunState.Running.name,
                    phase = SyncPhase.Connecting.name,
                    startedAt = started,
                    failureDetail = setup.signature,
                ).let { it.copy(id = db.runs().insert(it)) }
            if (resumed != null) db.runs().upsert(run)
            if (carried.isNotEmpty()) db.runs().insertItems(carried.map { it.copy(id = 0, runId = run.id) })
            // Les lignes reprises restent en base jusqu'à l'écriture du nouveau plan : une coupure d'ici là ne perd rien.
            resumeTemps = (cutRun(started) + pendingTemps(run.id)).associateBy { it.action to it.path }
            if (confirmedPlan != null) {
                // Dès maintenant : une coupure avant la comparaison ne doit pas non plus les faire redemander.
                confirm(confirmedPlan, started)
            } else {
                // Seule l'exécution qui en reprend une autre hérite de sa confirmation.
                approval = confirmations?.get(jobId)?.takeIf {
                    it.setup == setup.confirmedFor && started - it.at in 0 until RESUME_WINDOW_MS &&
                        (it.runId == resumed?.id || resumed == null && it.runId == networkCutRunId)
                }?.also { confirmations.put(jobId, it.copy(runId = run.id)) }
                if (approval == null) confirmations?.clear(jobId)
            }
            progress = Progress(run.id, jobId, run.startedAt, listener, clock).also {
                it.update { p ->
                    p.copy(
                        sentFiles = run.sent, receivedFiles = run.received, deletedFiles = run.deleted,
                        doneFiles = run.sent + run.received + run.deleted,
                    )
                }
            }
            try {
                return body(resumed != null)
            } catch (e: CancellationException) {
                withContext(NonCancellable) { stopped() }
                throw e
            } catch (e: Exception) {
                return failed(RunFailure.Unexpected(e.message ?: e.toString()))
            } finally {
                session?.close()
            }
        }

        /** Garde pour une reprise les suppressions de [plan], que l'utilisateur a confirmées, et les côtés vidés. */
        private fun confirm(plan: SyncPlan, at: Long) {
            val deletions = plan.actions.mapNotNull { a ->
                val entry = if (a.type == ActionType.DeleteOnDestination) a.destination else a.source
                if (!a.type.deletes) null
                else ConfirmedDeletion(a.type, a.key, a.isDirectory, entry?.size ?: 0, entry?.modifiedAt)
            }
            if (deletions.isEmpty() && plan.emptiedSides.isEmpty()) confirmations?.clear(jobId)
            else confirmations?.put(jobId, Confirmation(run.id, at, setup.confirmedFor, plan.emptiedSides, deletions))
        }

        /** Les suppressions de [plan] déjà confirmées avant la coupure : les mêmes fichiers, pas modifiés depuis. */
        private fun approved(plan: SyncPlan, s: Session): Set<PlannedAction> {
            val known = approval?.deletions.orEmpty().associateBy { it.type to it.key }
            if (known.isEmpty()) return emptySet()
            return plan.actions.filterTo(HashSet()) { a ->
                val c = if (a.type.deletes) known[a.type to a.key] else null
                val (entry, side) = if (a.type == ActionType.DeleteOnDestination) a.destination to s.dst else a.source to s.src
                c != null && c.isDirectory == a.isDirectory && (a.isDirectory || entry != null && entry.size == c.size &&
                    FileComparator.sameTime(entry.modifiedAt, c.modifiedAt, side.caps.mtimeToleranceMs))
            }
        }

        /** Exécution non finie du job : reprise si récente et pour les mêmes réglages, sinon abandonnée. */
        private suspend fun takeResumableRun(
            now: Long,
            replacedBy: SyncPlan?,
            carried: MutableList<RunItemEntity>,
        ): RunEntity? {
            val unfinished = db.runs().unfinished().filter { it.jobId == jobId }.sortedByDescending { it.startedAt }
            var chosen: RunEntity? = null
            for (r in unfinished) {
                val ok = chosen == null && now - r.startedAt < RESUME_WINDOW_MS && r.failureDetail == setup.signature
                if (ok && replacedBy == null) {
                    chosen = r
                } else {
                    if (ok) carried += pendingTemps(r.id)
                    cancelRun(r, now)
                }
            }
            return chosen
        }

        private suspend fun pendingTemps(runId: Long): List<RunItemEntity> =
            db.runs().items(runId).filter { it.tempPath != null && it.status == ItemStatus.Pending.name }

        /**
         * Les copies commencées par la dernière exécution, si elle a échoué sur une connexion perdue il y a peu et avec les
         * mêmes réglages. C'est une nouvelle exécution (nouvelle analyse) : seuls ses temporaires sont repris.
         */
        private suspend fun cutRun(now: Long): List<RunItemEntity> {
            val last = setup.job.lastRunId?.let { db.runs().get(it) } ?: return emptyList()
            if (last.id == run.id || last.jobId != jobId || last.state != RunState.Failed.name) return emptyList()
            cutRunId = last.id
            if (last.failureKind != UNREACHABLE || last.failureDetail != setup.signature) return emptyList()
            networkCutRunId = last.id
            return pendingTemps(last.id).filter { now - it.updatedAt < RESUME_WINDOW_MS }
        }

        /** Le plan de l'écran Analyse peut servir : même job, mêmes réglages, récent. */
        private fun usable(plan: SyncPlan): Boolean = !plan.pendingRecovery && plan.jobId == jobId &&
            plan.jobSignature == setup.signature && clock() - plan.createdAt in 0 until SyncPlan.MAX_AGE_MS

        private suspend fun body(resuming: Boolean): SyncOutcome {
            // 2. Connexion.
            val s = try {
                openSession(setup, markStorages = true)
            } catch (e: PlanFailure) {
                return failed(e.failure)
            } catch (e: SideFailure) {
                return failed(failureOf(e.error, e.storageId, e.root))
            }
            session = s

            // 3-5. Analyse (ou plan récent de l'écran Analyse).
            // Un plan qui montrait un dossier vidé n'est jamais rejoué tel quel : on relit les deux côtés (le disque était
            // peut-être seulement débranché), et la confirmation ne vaut que pour les suppressions montrées.
            val shown = request.plan?.takeIf { !resuming && usable(it) }
            val reusable = shown?.takeIf { it.emptiedSides.isEmpty() }
            val emptiedPlan = shown?.takeIf {
                it.emptiedSides.isNotEmpty() && it.deletionsConfirmed && request.trigger == RunTrigger.Manual
            }
            var srcHashes: Map<String, String> = emptyMap()
            var dstHashes: Map<String, String> = emptyMap()
            var leftovers: List<Leftover> = emptyList()
            val plan: SyncPlan
            var dstFiles = -1
            var firstSync = false
            try {
                if (reusable != null) {
                    val creatable = creatableSide(s)
                    val required = if (creatable === s.src) s.dst else s.src
                    if (on(required) { statRoot(required) }?.isDirectory != true) {
                        return failed(RunFailure.FolderMissing(required.storage.id, required.root))
                    }
                    val root = on(creatable) { statRoot(creatable) }
                    if (root?.isDirectory != true) {
                        // Comme sans plan : la racine du côté qui reçoit n'est créée qu'au tout premier passage (§5.6).
                        if (root != null || !firstPass(setup, db.fileStates().forJob(jobId).associateBy { it.key })) {
                            return failed(RunFailure.FolderMissing(creatable.storage.id, creatable.root))
                        }
                        on(creatable) { creatable.client.mkdirs(creatable.root) }
                    }
                    plan = refreshChoices(reusable)
                    dstFiles = reusable.destinationFiles
                    firstSync = reusable.firstSync
                } else {
                    val r = buildPlan(s, dryRun = false, progress = progress, started = clock(), confirmedSides = emptiedPlan?.emptiedSides ?: approval?.emptiedSides.orEmpty())
                    plan = r.plan
                    srcHashes = r.srcHashes
                    dstHashes = r.dstHashes
                    dstFiles = r.dstScan.fileCount
                    firstSync = r.firstSync
                    leftovers = r.leftovers
                    r.srcScan.items.values.forEach { if (it.isDirectory) knowDir(s.src, it.entry.path) }
                    r.dstScan.items.values.forEach { if (it.isDirectory) knowDir(s.dst, it.entry.path) }
                }
            } catch (e: PlanFailure) {
                return failed(e.failure)
            } catch (e: SideFailure) {
                return failed(failureOf(e.error, e.storageId, e.root))
            }

            // Garde-fous. Une méthode ne supprime que là où elle le dit (« … uniquement » : jamais).
            if (plan.actions.any { !allowed(it.type) }) {
                return failed(RunFailure.Unexpected("garde-fou : suppression non prévue par la méthode"))
            }
            // Seule une synchro lancée depuis l'écran Analyse, qui a montré les suppressions, passe le garde-fou. Les
            // suppressions qui suivent un déplacement vérifié (« … puis supprimer ») n'y entrent pas : ce sont des
            // déplacements, pas des suppressions.
            val seen = emptiedPlan?.let { deletionKeys(it) + it.conflictKeys }.orEmpty()
            val confirmed = reusable != null && reusable.deletionsConfirmed && request.trigger == RunTrigger.Manual ||
                emptiedPlan != null && seen.containsAll(deletionKeys(plan))
            // Reprise d'une synchro confirmée : ce qui l'avait été ne se redemande pas ; tout le reste passe les garde-fous.
            val before = if (confirmed) emptySet() else approved(plan, s)
            if (!confirmed && plan.emptiedSides.isNotEmpty() &&
                !(approval != null && plan.actions.all { !it.type.deletes || it in before })
            ) {
                return failed(emptiedFailure(setup, plan.emptiedSides))
            }
            if (!confirmed) (massDeletion(plan, dstFiles, firstSync, before) ?: firstDeletions(plan, before))?.let {
                // L'Analyse remontre tout : plus rien n'est voulu d'avance.
                if (confirmations != null) forgetApproval(jobId)
                return failed(it)
            }
            incompletePlan = plan.incomplete

            folders.getValue(s.src.kind) += plan.sourceFolders
            folders.getValue(s.dst.kind) += plan.destinationFolders

            // 6. Le plan dans run_items.
            try {
                ensureSetupCurrent()
            } catch (e: FatalError) {
                return failed(e.failure)
            }
            // Vues et voulues : si cette synchro est coupée, la suivante peut les finir sans les redemander.
            if (confirmed) confirm(plan, clock())
            if ((confirmed || before.isNotEmpty()) && firstDeletions(plan) != null) db.jobs().setLastSuccessAt(jobId, DELETIONS_APPROVED)
            applyStates(plan, srcHashes, dstHashes)
            val work = plan.actions.filter {
                it.type != ActionType.RecordState && it.type != ActionType.ForgetState && it.type != ActionType.Conflict
            }
            db.runs().deleteItems(run.id)
            db.runs().insertItems(work.mapIndexed { i, a -> itemOf(a, i) })
            planWritten = true
            cutRunId?.let { db.runs().pruneItems(it) }
            val items = db.runs().items(run.id)
            reportNotes(plan.notes, work.size)
            nextSeq = work.size + plan.notes.size
            val conflicts = plan.actions.count { it.type == ActionType.Conflict }
            progress.baseBytes(run.doneBytes)
            run = run.copy(
                phase = SyncPhase.Transferring.name,
                doneFiles = progress.value.doneFiles,
                totalFiles = progress.value.doneFiles + work.size,
                totalBytes = run.doneBytes + work.sumOf { it.size },
                unchanged = plan.identical,
                ignored = plan.ignored,
                sourceFiles = plan.sourceFiles,
                sourceBytes = plan.sourceBytes,
                destinationBytes = plan.destinationBytes,
                conflicts = conflicts,
            )
            db.runs().upsert(run)
            progress.update {
                it.copy(
                    phase = SyncPhase.Transferring, totalFiles = run.totalFiles, totalBytes = run.totalBytes,
                    doneBytes = run.doneBytes, conflicts = conflicts, sourceFiles = plan.sourceFiles,
                    sourceBytes = plan.sourceBytes, destinationBytes = plan.destinationBytes,
                )
            }
            progress.emit(force = true)

            // 7. Transferts.
            try {
                withContext(Dispatchers.IO.limitedParallelism(1)) {
                    for (group in TransferGroups.of(work.zip(items)) { it.first }) {
                        val workers = minOf(transfersAtOnce(s), group.size)
                        if (workers > 1) {
                            transferAll(group, workers)
                            parallelLosses -= setup.destination.id
                        } else {
                            group.forEach { (a, item) -> perform(a, item, s) }
                        }
                    }
                }
                if ((parallelLosses[setup.destination.id] ?: 0) < 2) oneAtATime -= setup.destination.id
            } catch (e: FatalError) {
                // Plus de place : nos vieux temporaires en prennent peut-être.
                if (e.failure is RunFailure.NoSpace) cleanLeftovers(leftovers)
                return failed(e.failure)
            }

            // 8. Fin.
            run = run.copy(phase = SyncPhase.Finalizing.name)
            progress.phase(SyncPhase.Finalizing)
            pruneVersions()
            cleanLeftovers(leftovers)
            cleanEmptiedFolders()
            expireVersions()
            return finished()
        }

        // -- ce que le parcours n'a pas pu prendre --

        /** Écrit les [notes] comme erreurs de fichier de l'exécution (bilan « Synchro terminée avec des erreurs »). */
        private suspend fun reportNotes(notes: List<ScanNote>, firstSeq: Int) {
            if (notes.isEmpty()) return
            val now = clock()
            db.runs().insertItems(
                notes.mapIndexed { i, (path, kind, message) ->
                    RunItemEntity(
                        runId = run.id, seq = firstSeq + i, path = path, action = ActionType.Conflict.name,
                        status = ItemStatus.Failed.name, errorKind = kind.name, errorMessage = message, updatedAt = now,
                    )
                },
            )
            notes.forEach { (_, kind, _) -> errorKinds[kind] = (errorKinds[kind] ?: 0) + 1 }
            run = run.copy(errors = run.errors + notes.size)
        }

        // -- garde-fous --

        /** L'action est permise par la méthode du job (suppressions et déplacements seulement là où elle le dit). */
        private fun allowed(type: ActionType): Boolean {
            val m = setup.method
            return when (type) {
                ActionType.DeleteOnDestination -> m == SyncMethod.TwoWay || m == SyncMethod.SendMirror
                ActionType.DeleteOnSource -> m == SyncMethod.TwoWay || m == SyncMethod.ReceiveMirror
                ActionType.MoveToDestination -> m == SyncMethod.SendThenDelete
                ActionType.MoveToSource -> m == SyncMethod.ReceiveThenDelete
                ActionType.RenameOnDestination -> m == SyncMethod.TwoWay || m == SyncMethod.SendMirror
                ActionType.RenameOnSource -> m == SyncMethod.TwoWay || m == SyncMethod.ReceiveMirror
                // Les copies vont dans le sens de la méthode, ou dans l'autre sur un choix explicite d'un conflit.
                else -> true
            }
        }

        private fun deletionKeys(plan: SyncPlan): Set<String> = plan.actions
            .filter { it.type.deletes }
            .map { it.key }.toSet()

        private val ActionType.renames: Boolean
            get() = this == ActionType.RenameOnDestination || this == ActionType.RenameOnSource

        private val ActionType.deletes: Boolean
            get() = this == ActionType.DeleteOnDestination || this == ActionType.DeleteOnSource

        /**
         * Suppression massive : plus de 100 fichiers et plus de la moitié d'un côté, ou tout un côté quand c'est le
         * premier passage (dossier mal choisi) ou que rien ne remplace ce qui est supprimé.
         *
         * [approved] : déjà confirmées avant une coupure. Le compte se fait comme si elles étaient faites.
         */
        private fun massDeletion(plan: SyncPlan, allDstFiles: Int, firstSync: Boolean, approved: Set<PlannedAction>): RunFailure? {
            fun files(type: ActionType, among: Collection<PlannedAction>) = among.count { it.type == type && !it.isDirectory }
            val doneDst = files(ActionType.DeleteOnDestination, approved)
            val doneSrc = files(ActionType.DeleteOnSource, approved)
            val delDst = files(ActionType.DeleteOnDestination, plan.actions) - doneDst
            val delSrc = files(ActionType.DeleteOnSource, plan.actions) - doneSrc
            val dstFiles = allDstFiles - doneDst
            val srcFiles = plan.sourceFiles - doneSrc
            val tooMany = { del: Int, known: Int -> del > MASS_DELETE_MIN && del * 2 > known }
            val keepBothTo = if (setup.receives) ActionType.CopyToSource else ActionType.CopyToDestination
            fun writes(t: ActionType, copy: ActionType) = t == copy || (t == ActionType.KeepBoth && keepBothTo == copy)
            val copiesToDst = plan.actions.any { writes(it.type, ActionType.CopyToDestination) }
            val copiesToSrc = plan.actions.any { writes(it.type, ActionType.CopyToSource) }
            val allDst = dstFiles > 0 && delDst == dstFiles && (firstSync || !copiesToDst)
            val allSrc = srcFiles > 0 && delSrc == srcFiles && (firstSync || !copiesToSrc)
            return when {
                tooMany(delDst, dstFiles) || allDst -> deletionsToReview(delDst, onPhone = false)
                tooMany(delSrc, srcFiles) || allSrc -> deletionsToReview(delSrc, onPhone = true)
                else -> null
            }
        }

        /**
         * Méthode changée pour une qui supprime ([DELETIONS_TO_REVIEW]) : la moindre suppression passe par l'Analyse, sauf
         * celles déjà confirmées ([approved]). Synchro confirmée jamais finie ([DELETIONS_APPROVED]) : pareil, et toutes si la
         * confirmation ne vaut plus (24 h, autre échec, illisible).
         */
        private fun firstDeletions(plan: SyncPlan, approved: Set<PlannedAction> = emptySet()): RunFailure? {
            val toReview = setup.job.lastSuccessAt == DELETIONS_TO_REVIEW ||
                setup.job.lastSuccessAt == DELETIONS_APPROVED && confirmations != null
            if (!toReview) return null
            val left = if (approved.isEmpty()) plan else plan.copy(actions = plan.actions - approved)
            return when {
                left.toDeleteOnRemote > 0 -> deletionsToReview(left.toDeleteOnRemote, onPhone = false)
                left.toDeleteOnLocal > 0 -> deletionsToReview(left.toDeleteOnLocal, onPhone = true)
                else -> null
            }
        }

        private fun deletionsToReview(count: Int, onPhone: Boolean): RunFailure = RunFailure.Unexpected(
            "${RunFailure.GUARD_MASS_DELETION} ($count fichiers ${if (onPhone) "sur le téléphone" else "sur le stockage distant"})",
        )

        /** Plan de l'écran Analyse : les choix faits depuis sur les conflits sont relus. */
        private suspend fun refreshChoices(plan: SyncPlan): SyncPlan {
            val rows = db.conflicts().forJob(jobId).associateBy { it.key }
            if (rows.isEmpty()) return plan
            val actions = plan.actions.map { a ->
                if (a.type.renames) return@map a
                val row = rows[a.key] ?: return@map a
                val situation = situationOf(a)
                // Choix fait sur d'autres versions que celles du plan : il ne vaut pas pour elles.
                val choice = row.choice?.takeIf { seen(row, a.source, a.destination, session!!) }
                    ?.let { enumOr(it, ConflictChoice.Both) }
                val newer = newerOf(a)
                val type = Decisions.decide(situation, setup.method, a.isDirectory, setup.policy, choice, newer)
                    ?: return@map null
                // Choix impossible à appliquer (fichier contre dossier) : de nouveau « À trancher ».
                if (type == ActionType.Conflict && choice != null) db.conflicts().setChoice(row.id, null)
                // Un conflit tranché n'est jamais une copie déjà faite : le fichier est réellement transféré.
                val size = if (a.isDirectory) 0 else actionSize(setup, type, a.source, a.destination, alreadyCopied = false)
                val path = if (readsDestination(setup, type)) {
                    a.destination?.let { session!!.dst.rel(it) } ?: a.path
                } else {
                    a.source?.let { session!!.src.rel(it) } ?: a.path
                }
                a.copy(type = type, size = size, path = path, alreadyCopied = false)
            }.filterNotNull().sortedWith(PlanOrder.comparator)
            return plan.copy(actions = actions)
        }

        private fun situationOf(a: PlannedAction): Situation = when {
            a.source != null && a.destination != null && a.source.isDirectory != a.destination.isDirectory ->
                Situation.TypeMismatch
            a.source == null -> Situation.DeletedSourceModifiedDestination
            a.destination == null -> Situation.DeletedDestinationModifiedSource
            else -> Situation.ModifiedBoth
        }

        private fun newerOf(a: PlannedAction): Newer {
            val s = session!!
            val tol = maxOf(s.src.caps.mtimeToleranceMs, s.dst.caps.mtimeToleranceMs)
            if (tol >= FileComparator.COARSE_TOLERANCE_MS) return Newer.Unknown
            val x = a.source?.modifiedAt ?: return Newer.Unknown
            val y = a.destination?.modifiedAt ?: return Newer.Unknown
            return when {
                kotlin.math.abs(x - y) <= tol -> Newer.Unknown
                x > y -> Newer.Source
                else -> Newer.Destination
            }
        }

        // -- états --

        private suspend fun applyStates(plan: SyncPlan, srcHashes: Map<String, String>, dstHashes: Map<String, String>) {
            val s = session!!
            val now = clock()
            val records = ArrayList<FileStateEntity>()
            val forgotten = ArrayList<String>()
            for (a in plan.actions) {
                when (a.type) {
                    ActionType.RecordState -> {
                        val src = a.source ?: continue
                        val dst = a.destination ?: continue
                        val srcRel = s.src.rel(src)
                        val dstRel = s.dst.rel(dst)
                        records += stateOf(a.key, srcRel, src, dst, srcHashes[srcRel], dstHashes[dstRel], now)
                    }
                    // Seulement cette ligne, même pour un dossier : chaque fichier connu qu'il contenait a sa propre action.
                    // Un dossier peut quitter la synchro sans eux (inclusion « *.jpg » : le dossier est filtré, ses photos
                    // non), et ce qui est inconnu dessous garde son état.
                    ActionType.ForgetState -> forgotten += a.key
                    else -> Unit
                }
            }
            if (records.isEmpty() && forgotten.isEmpty()) return
            // Ensemble : l'ancien nom d'un fichier renommé des deux côtés ne s'oublie pas sans noter le nouveau.
            db.withWriteTransaction {
                forgotten.forEach { db.fileStates().delete(jobId, it) }
                if (records.isNotEmpty()) db.fileStates().upsertAll(records)
            }
        }

        private fun stateOf(
            key: String,
            path: String,
            src: RemoteEntry,
            dst: RemoteEntry,
            srcHash: String?,
            dstHash: String?,
            now: Long,
        ) = FileStateEntity(
            jobId = jobId,
            key = key,
            path = path,
            isDirectory = src.isDirectory,
            srcSize = if (src.isDirectory) 0 else src.size,
            srcModified = if (src.isDirectory) null else src.modifiedAt,
            srcHash = srcHash,
            srcEtag = src.etag,
            dstSize = if (dst.isDirectory) 0 else dst.size,
            dstModified = if (dst.isDirectory) null else dst.modifiedAt,
            dstHash = dstHash,
            dstEtag = dst.etag,
            syncedAt = now,
        )

        private fun itemOf(a: PlannedAction, seq: Int): RunItemEntity {
            val expected = if (readsDestination(setup, a.type)) a.destination else a.source
            val size = when (a.type) {
                ActionType.DeleteOnDestination -> a.destination?.size ?: 0
                ActionType.DeleteOnSource -> a.source?.size ?: 0
                else -> a.size
            }
            // Un temporaire ne se reprend que si le fichier lu est celui dont il contient le début : même taille et
            // même date qu'au moment où il a été commencé. Sinon on y ajouterait la suite d'un autre contenu.
            val old = resumeTemps[a.type.name to a.path]
            val tolerance = session?.let { maxOf(it.src.caps.mtimeToleranceMs, it.dst.caps.mtimeToleranceMs) } ?: 0L
            val sameSource = old != null && old.size == size && old.expectedModified != null &&
                expected?.modifiedAt != null && FileComparator.sameTime(old.expectedModified, expected.modifiedAt, tolerance)
            return RunItemEntity(
                runId = run.id, seq = seq, path = a.path, action = a.type.name, size = size,
                tempPath = if (sameSource) old.tempPath else null,
                expectedModified = expected?.modifiedAt, updatedAt = clock(),
            )
        }

        // -- plusieurs fichiers à la fois --

        /** FTP n'a qu'un canal, et souvent peu de connexions permises : un fichier à la fois. */
        private fun transfersAtOnce(s: Session): Int = when {
            s.src.storage.type == StorageType.FTP || s.dst.storage.type == StorageType.FTP -> 1
            oneAtATime[setup.destination.id]?.let { clock() - it in 0 until ONE_AT_A_TIME_MS } == true -> 1
            else -> maxTransfers
        }

        /** Un fichier d'un groupe. [shared] : un autre s'est copié en même temps ; [alone] : à faire seul. */
        private inner class Transfer(val action: PlannedAction, val item: RunItemEntity) {
            var shared = false
            var alone = false
        }

        /**
         * Les fichiers d'un groupe, distribués dans l'ordre. Dès qu'un stockage n'a plus de place, un seul fichier à la fois
         * jusqu'à ce que l'un d'eux passe : « trois échecs de suite » garde son sens.
         */
        private inner class TransferQueue(group: List<Pair<PlannedAction, RunItemEntity>>) {
            private val waiting = ArrayDeque(group.map { (a, item) -> Transfer(a, item) })
            private val running = HashSet<Transfer>()
            private val changes = MutableStateFlow(0)

            /** Le prochain fichier, quand il peut commencer ; null quand tout est fini, ou arrêté. */
            suspend fun next(): Transfer? {
                while (true) {
                    if (fatal != null || waiting.isEmpty() && running.isEmpty()) return null
                    val first = waiting.firstOrNull()
                    if (first != null && (running.isEmpty() ||
                            !first.alone && noSpaceStreak == 0 && running.none { it.alone })
                    ) {
                        waiting.removeFirst()
                        first.shared = false
                        running += first
                        if (running.size > 1) running.forEach { it.shared = true }
                        return first
                    }
                    val seen = changes.value
                    changes.first { it != seen }
                }
            }

            fun done(t: Transfer, result: ItemResult?) {
                running -= t
                if (result is ItemResult.Alone) {
                    t.alone = true
                    if (result.next) waiting.addFirst(t) else waiting.addLast(t)
                }
                changed()
            }

            fun changed() {
                changes.value++
            }
        }

        /**
         * Copie les fichiers de [group], [workers] à la fois. Chaque copie de plus a sa propre paire de clients, ouverte ici ;
         * si le serveur la refuse, on continue avec moins, sans que ce soit une erreur. Une erreur qui arrête la synchro laisse
         * aux autres copies le temps de s'arrêter proprement ([STOP_GRACE_MS]), puis les annule. Au retour, plus rien
         * n'écrit, d'aucun côté.
         */
        private suspend fun transferAll(group: List<Pair<PlannedAction, RunItemEntity>>, workers: Int) {
            val queue = TransferQueue(group)
            val grace = CompletableDeferred<Long>()
            suspend fun work(s: Session) {
                while (true) {
                    val t = queue.next() ?: return
                    var result: ItemResult? = null
                    try {
                        result = perform(t.action, t.item, s, t)
                    } catch (e: FatalError) {
                        if (fatal == null) fatal = e
                        grace.complete(if (e.settingsChanged) 0 else STOP_GRACE_MS)
                    } catch (e: CancellationException) {
                        // Un arrêt vu par un client avant nous vaut pour toute la synchro, pas pour ce seul fichier.
                        if (fatal == null) fatal = e
                        grace.complete(0)
                        throw e
                    } catch (_: StoppedCopy) {
                        // Reste à faire : la prochaine synchro continue son temporaire.
                    } finally {
                        queue.done(t, result)
                    }
                }
            }
            coroutineScope {
                val opening = HashSet<Job>()
                val jobs = List(workers - 1) {
                    launch {
                        val s = try {
                            extraSession()
                        } finally {
                            opening -= currentCoroutineContext()[Job]!!
                        } ?: return@launch
                        try {
                            work(s)
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) { s.close() }
                        }
                    }
                }
                opening += jobs // aucune n'a commencé : elles attendent ce fil
                val main = launch { work(session!!) }
                val all = jobs + main
                val guard = launch {
                    delay(grace.await())
                    all.forEach { it.cancel() }
                }
                main.join()
                // Tout est copié (ou arrêté) avant qu'une connexion de plus soit prête : elle ne servirait à rien.
                opening.toList().forEach { it.cancel() }
                all.joinAll()
                guard.cancel()
            }
            fatal?.let {
                if ((it as? FatalError)?.failure is RunFailure.StorageUnreachable) {
                    parallelLosses.merge(setup.destination.id, 1, Int::plus)
                    oneAtATime[setup.destination.id] = clock()
                }
                throw it
            }
        }

        /** Une paire de clients de plus, ouverte comme la première ; null si ça ne se peut pas (connexions limitées…). */
        private suspend fun extraSession(): Session? {
            var s: Session? = null
            return try {
                withContext(Dispatchers.IO) { s = openSession(setup, markStorages = false) }
                s
            } catch (e: Exception) {
                withContext(NonCancellable + Dispatchers.IO) { s?.close() }
                currentCoroutineContext().ensureActive()
                null
            }
        }

        // -- une action --

        /** [transfer] : pendant [transferAll] seulement ; le résultat peut alors être [ItemResult.Alone]. */
        private suspend fun perform(a: PlannedAction, item: RunItemEntity, s: Session, transfer: Transfer? = null): ItemResult {
            checkpoint()
            // Aucune autre copie en cours : aucune place à lui réserver, ce fichier n'a personne à attendre.
            if (transfer == null || transfer.alone) rooms.clear()
            progress.start(item.id, a.path)
            progress.emit()
            val result = try {
                attempt(a, item, s)
            } catch (e: FatalError) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: StoppedCopy) {
                throw e
            } catch (e: StorageException) {
                if (e.error.connectionLevel) {
                    // Le téléphone n'a pas de connexion à perdre : l'erreur vient du distant, lu ou écrit.
                    throw FatalError(failureOf(e.error, setup.destination.id, null))
                }
                ItemResult.Failed(kindOf(e.error), e.error.toString(), e.error)
            } catch (e: IllegalStateException) {
                throw FatalError(RunFailure.Unexpected(e.message ?: "état inattendu"))
            } catch (e: Exception) {
                ItemResult.Failed(FileErrorKind.Other, e.toString(), null)
            } finally {
                rooms -= item.id
            }
            if (result == ItemResult.NotRenamed) {
                progress.drop(item.id)
                return copyInstead(a, item)
            }
            // La place prise par les copies voisines manquait peut-être seulement le temps qu'elles finissent ou échouent.
            val full = transfer?.shared == true && (result as? ItemResult.Failed)?.error == StorageError.NoSpace
            if (full || result is ItemResult.Alone) {
                progress.drop(item.id)
                return result as? ItemResult.Alone ?: ItemResult.Alone(next = true)
            }
            finish(a, item, result)
            return result
        }

        /**
         * Le renommage [a] ne se peut pas (refusé par le stockage, fichier changé depuis…) : le nouveau fichier est copié,
         * avec toutes les vérifications d'une copie, et l'ancien n'est supprimé qu'une fois la copie faite.
         */
        private suspend fun copyInstead(a: PlannedAction, item: RunItemEntity): ItemResult {
            val old = checkNotNull(a.old)
            val onRemote = a.type == ActionType.RenameOnDestination
            val copy = a.copy(
                type = if (onRemote) ActionType.CopyToDestination else ActionType.CopyToSource,
                size = (if (onRemote) a.source else a.destination)?.size ?: 0, old = null,
            )
            val deletion = PlannedAction(
                old.key, (if (onRemote) session!!.dst else session!!.src).rel(old.entry),
                if (onRemote) ActionType.DeleteOnDestination else ActionType.DeleteOnSource, false,
                source = old.entry.takeIf { !onRemote }, destination = old.entry.takeIf { onRemote },
            )
            db.runs().updateItem(item.id, ItemStatus.Skipped.name, 0, null, null, "renommage impossible", clock())
            suspend fun added(x: PlannedAction) = itemOf(x, nextSeq++).let { it.copy(id = db.runs().insertItem(it)) }
            val copyItem = added(copy)
            val deletionItem = added(deletion)
            saveRun { it.copy(totalFiles = it.totalFiles + 1, totalBytes = it.totalBytes + copy.size) }
            progress.update { it.copy(totalFiles = run.totalFiles, totalBytes = run.totalBytes) }
            val copied = perform(copy, copyItem, session!!)
            if (copied != ItemResult.Done) {
                finish(deletion, deletionItem, ItemResult.Skipped("gardé : le nouveau nom n'a pas été copié"))
                return copied
            }
            return perform(deletion, deletionItem, session!!)
        }

        /** Le stockage écrit par l'action (celui qui n'a plus de place). */
        private fun storageOf(a: PlannedAction): Long = when (a.type) {
            ActionType.CopyToSource, ActionType.MkdirOnSource, ActionType.DeleteOnSource, ActionType.MoveToSource,
            ActionType.RenameOnSource -> setup.source.id
            ActionType.KeepBoth -> if (setup.receives) setup.source.id else setup.destination.id
            else -> setup.destination.id
        }

        /** Change la ligne `runs` ; jamais deux écritures dans le désordre. */
        private suspend fun saveRun(change: (RunEntity) -> RunEntity) = runLock.withLock {
            run = change(run)
            db.runs().upsert(run)
        }

        private suspend fun finish(a: PlannedAction, item: RunItemEntity, result: ItemResult) {
            val now = clock()
            val (status, kind, message) = when (result) {
                ItemResult.Done -> Triple(ItemStatus.Done, null, null)
                is ItemResult.Skipped -> Triple(ItemStatus.Skipped, null, result.reason)
                // Refaits autrement par [perform] : n'arrivent pas ici.
                ItemResult.NotRenamed, is ItemResult.Alone -> error("résultat inattendu : $result")
                is ItemResult.Failed -> Triple(ItemStatus.Failed, result.kind, result.message)
            }
            db.runs().updateItem(item.id, status.name, if (status == ItemStatus.Done) a.size else 0, null, kind?.name, message, now)
            if (result is ItemResult.Failed) {
                errorKinds[result.kind] = (errorKinds[result.kind] ?: 0) + 1
                noSpaceStreak = when {
                    result.error == StorageError.NoSpace -> noSpaceStreak + 1
                    // Fichier trop gros, pas commencé : les suivants, plus petits, peuvent passer.
                    result.kind == FileErrorKind.NoSpace -> noSpaceStreak
                    else -> 0
                }
            } else if (result == ItemResult.Done) {
                noSpaceStreak = 0
            }
            val done = result == ItemResult.Done
            // Un déplacement dont la copie était déjà faite n'a rien transféré.
            val moved = !a.alreadyCopied
            val sent = done && !a.isDirectory && (a.type == ActionType.CopyToDestination ||
                (a.type == ActionType.MoveToDestination && moved) || (a.type == ActionType.KeepBoth && !setup.receives))
            val received = done && !a.isDirectory && (a.type == ActionType.CopyToSource ||
                (a.type == ActionType.MoveToSource && moved) || (a.type == ActionType.KeepBoth && setup.receives))
            val deleted = done && a.type.deletes && !(a.isDirectory && a.key in renamedFolders)
            // Un déplacement fini a supprimé le fichier du côté qui envoie, même si sa copie était déjà faite.
            val movedFile = done && !a.isDirectory && (a.type == ActionType.MoveToDestination || a.type == ActionType.MoveToSource)
            val bytes = if (done) a.size else 0
            saveRun {
                it.copy(
                    doneFiles = it.doneFiles + 1,
                    doneBytes = it.doneBytes + a.size,
                    sent = it.sent + if (sent) 1 else 0,
                    sentBytes = it.sentBytes + if (sent) bytes else 0,
                    received = it.received + if (received) 1 else 0,
                    receivedBytes = it.receivedBytes + if (received) bytes else 0,
                    deleted = it.deleted + if (deleted) 1 else 0,
                    moved = it.moved + if (movedFile) 1 else 0,
                    renamed = it.renamed + if (done && a.type.renames) 1 else 0,
                    errors = it.errors + if (result is ItemResult.Failed) 1 else 0,
                )
            }
            progress.fileDone(item.id, a.size)
            progress.update { p ->
                val recent = when {
                    sent -> listOf(ActivityItem(nextActivity(), StoragePaths.name(a.path), ActivityDirection.Sent, a.size))
                    received -> listOf(ActivityItem(nextActivity(), StoragePaths.name(a.path), ActivityDirection.Received, a.size))
                    else -> emptyList()
                }
                p.copy(
                    doneFiles = p.doneFiles + 1,
                    sentFiles = run.sent,
                    receivedFiles = run.received,
                    deletedFiles = run.deleted,
                    errors = run.errors,
                    recent = (recent + p.recent).take(MAX_RECENT),
                )
            }
            progress.emit(force = true)
            if (noSpaceStreak >= 3) throw FatalError(RunFailure.NoSpace(storageOf(a)))
        }

        private val activityIds = AtomicLong()
        private fun nextActivity() = activityIds.incrementAndGet()

        /**
         * Essaie l'action, avec deux nouveaux essais après une erreur passagère (1 s puis 5 s). Une copie arrêtée par une
         * longue pause est refaite après la reprise, sans compter comme un essai.
         */
        private suspend fun attempt(a: PlannedAction, item: RunItemEntity, s: Session): ItemResult {
            var tries = 0
            var firstTry = true
            while (true) {
                try {
                    return doAction(a, item, s, firstTry)
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) throw e
                    if (!e.error.transient || tries >= retryDelaysMs.size) {
                        if (a.type.renames) return ItemResult.NotRenamed
                        throw e
                    }
                    delay(retryDelaysMs[tries++])
                    firstTry = false
                    checkpoint()
                } catch (_: PausedCopy) {
                    firstTry = false
                    checkpoint()
                }
            }
        }

        /** [s] : les clients de cette copie. Seules les copies et « … puis supprimer » en ont d'autres que [session]. */
        private suspend fun doAction(a: PlannedAction, item: RunItemEntity, s: Session, firstTry: Boolean): ItemResult {
            return when (a.type) {
                ActionType.CopyToDestination -> copyAction(a, s.src, s.dst, a.source, a.destination, item, firstTry)
                ActionType.CopyToSource -> copyAction(a, s.dst, s.src, a.destination, a.source, item, firstTry)
                ActionType.MkdirOnDestination -> mkdirAction(a, s.dst)
                ActionType.MkdirOnSource -> mkdirAction(a, s.src)
                ActionType.DeleteOnDestination -> deleteAction(a, s.dst, a.destination)
                ActionType.DeleteOnSource -> deleteAction(a, s.src, a.source)
                ActionType.MoveToDestination -> moveAction(a, s.src, s.dst, a.source, a.destination, item, firstTry)
                ActionType.MoveToSource -> moveAction(a, s.dst, s.src, a.destination, a.source, item, firstTry)
                ActionType.RenameOnDestination -> renameFile(a, s.src, s.dst, a.source)
                ActionType.RenameOnSource -> renameFile(a, s.dst, s.src, a.destination)
                ActionType.KeepBoth -> keepBothAction(a, item, firstTry)
                ActionType.Conflict, ActionType.RecordState, ActionType.ForgetState -> ItemResult.Done
            }
        }

        private fun targetRel(from: Side, to: Side, fromEntry: RemoteEntry?, toEntry: RemoteEntry?, fallback: String): String =
            toEntry?.let { to.rel(it) } ?: fileIn(to, fromEntry?.let { from.rel(it) } ?: fallback)

        /** [rel] écrit avec le nom réel des dossiers qui existent déjà sur [side] (casse, forme Unicode). */
        private fun folderIn(side: Side, rel: String): String {
            val known = folders.getValue(side.kind)
            var end = rel.length
            while (end > 0) {
                known[session!!.key(rel.substring(0, end))]?.let { return it + rel.substring(end) }
                end = rel.lastIndexOf('/', end - 1)
            }
            return rel
        }

        /** Comme [folderIn] pour un fichier : son propre nom ne change pas. */
        private fun fileIn(side: Side, rel: String): String {
            val slash = rel.lastIndexOf('/')
            return if (slash <= 0) rel else folderIn(side, rel.substring(0, slash)) + rel.substring(slash)
        }

        private fun learnFolder(side: Side, rel: String) {
            val known = folders.getValue(side.kind)
            GlobFilter.ancestors("$rel/").forEach { known.putIfAbsent(session!!.key(it), it) }
        }

        private fun forgetFolder(side: Side, rel: String) {
            val key = session!!.key(rel)
            folders.getValue(side.kind).keys.removeAll { it == key || it.startsWith("$key/") }
        }

        private suspend fun copyAction(
            a: PlannedAction,
            from: Side,
            to: Side,
            fromEntry: RemoteEntry?,
            toEntry: RemoteEntry?,
            item: RunItemEntity,
            firstTry: Boolean,
        ): ItemResult {
            val fromRel = fromEntry?.let { from.rel(it) } ?: a.path
            val toRel = targetRel(from, to, fromEntry, toEntry, a.path)
            val r = copyFile(a.key, from, to, fromRel, toRel, fromEntry, toEntry, firstTry, item)
            if (r is CopyResult.Copied) {
                recordCopy(a.key, from, r)
                db.conflicts().deleteByKey(jobId, a.key)
            }
            return r.result
        }

        private suspend fun recordCopy(key: String, from: Side, r: CopyResult.Copied) {
            val srcIsFrom = from.kind == FileComparator.SideKind.Source
            val src = if (srcIsFrom) r.from else r.to
            val dst = if (srcIsFrom) r.to else r.from
            val path = if (srcIsFrom) r.fromRel else r.toRel
            val hashFrom = r.hash
            // Réglages changés pendant cette copie, ou vus par une copie voisine : cet état vaudrait pour l'ancien dossier.
            ensureSetupCurrent()
            db.fileStates().upsert(stateOf(key, path, src, dst, hashFrom, hashFrom, clock()))
        }

        private fun dirKey(side: Side, path: String) = side.kind to (if (side.caps.caseInsensitive) path.lowercase() else path)

        /** Note que [path] existe sur [side], avec ses parents jusqu'à la racine du job (`mkdirs` les a créés aussi). */
        private fun knowDir(side: Side, path: String) {
            var p = path
            while (true) {
                if (!knownDirs.add(dirKey(side, p))) return
                if (StoragePaths.relativize(side.root, p).isNullOrEmpty()) return
                p = StoragePaths.parent(p)
            }
        }

        /** [path] et tout ce qu'il contenait ne sont plus sûrs d'exister sur [side]. */
        private fun forgetDir(side: Side, path: String) {
            val (kind, key) = dirKey(side, path)
            knownDirs.removeAll { it.first == kind && (it.second == key || it.second.startsWith("$key/")) }
        }

        /** Crée le dossier [path] de [side] s'il n'est pas déjà connu ; renvoie vrai s'il l'était (aucun appel). */
        private suspend fun ensureDir(side: Side, path: String): Boolean {
            if (dirKey(side, path) in knownDirs) return true
            // Une création à la fois : deux clients qui créent le même dossier ensemble font échouer certains serveurs.
            return dirLock.withLock {
                if (dirKey(side, path) in knownDirs) return true
                side.client.mkdirs(path)
                knowDir(side, path)
                StoragePaths.relativize(side.root, path)?.let { if (it.isNotEmpty()) learnFolder(side, it) }
                false
            }
        }

        private suspend fun mkdirAction(a: PlannedAction, to: Side): ItemResult {
            val s = session!!
            val rel = folderIn(to, a.path)
            refuseInternal(rel)?.let { return it }
            checkPath(to, rel)?.let { return it }
            to.client.mkdirs(to.abs(rel))
            val other = if (to === s.dst) s.src else s.dst
            val otherRel = (if (to === s.dst) a.source else a.destination)?.let { other.rel(it) } ?: a.path
            val here = to.client.stat(to.abs(rel)) ?: return ItemResult.Failed(FileErrorKind.Other, "dossier non créé", null)
            if (here.isDirectory) {
                knowDir(to, to.abs(rel))
                learnFolder(to, rel)
            }
            val there = other.client.stat(other.abs(otherRel)) ?: RemoteEntry(other.abs(otherRel), true)
            val (src, dst) = if (to === s.dst) there to here else here to there
            if (src.isDirectory && dst.isDirectory) {
                db.fileStates().upsert(stateOf(a.key, s.src.rel(src), src, dst, null, null, clock()))
            }
            return ItemResult.Done
        }

        /**
         * Le fichier renommé du côté [from] (il y est [fromEntry]) prend le même nom du côté [on]. Rien n'est jamais
         * écrasé. L'ancien nom n'est oublié de l'état qu'en y notant le nouveau ; coupé entre le renommage et l'état, la
         * synchro suivante retrouve le fichier sous le même nom des deux côtés ([RenamePair.done]).
         */
        private suspend fun renameFile(a: PlannedAction, from: Side, on: Side, fromEntry: RemoteEntry?): ItemResult {
            check(allowed(a.type)) { "renommage non prévu par la méthode ${setup.method}" }
            val old = checkNotNull(a.old)
            val new = checkNotNull(fromEntry)
            val fromRel = from.rel(new)
            val oldRel = on.rel(old.entry)
            val newRel = fileIn(on, fromRel)
            guardWrite(oldRel)
            check(oldRel.isNotEmpty()) { "renommage de la racine refusé" }
            refuseInternal(newRel)?.let { return it }
            checkPath(on, newRel)?.let { return it }

            val source = from.client.stat(from.abs(fromRel))
            if (source == null || !sameEntry(source, new, from.caps.mtimeToleranceMs)) return ItemResult.NotRenamed
            /** Le fichier est là sous son nouveau nom, et plus sous l'ancien. */
            suspend fun there(): RemoteEntry? = on.client.stat(on.abs(newRel))?.takeIf {
                it.modifiedAt != null && sameEntry(it, old.entry, on.caps.mtimeToleranceMs)
            }
            val current = on.client.stat(on.abs(oldRel))
            val placed: RemoteEntry = if (current == null) {
                // Déjà renommé : un essai précédent dont la réponse s'est perdue.
                there() ?: return ItemResult.NotRenamed
            } else {
                if (!sameEntry(current, old.entry, on.caps.mtimeToleranceMs)) return ItemResult.NotRenamed
                val parentRel = newRel.substringBeforeLast('/', "")
                try {
                    if (parentRel.isNotEmpty()) ensureDir(on, on.abs(parentRel))
                    // Un nom pris entre-temps fait échouer le renommage : la copie qui le remplace y verra un conflit.
                    on.client.rename(on.abs(oldRel), on.abs(newRel), replace = false)
                    val same = old.entry.copy(path = on.abs(newRel), alias = null)
                    // Seul l'ETag a pu changer ; une autre version, arrivée depuis, n'est pas celle qu'on note.
                    if (same.etag == null) same else
                        on.client.stat(same.path)?.takeIf { sameEntry(it, same, on.caps.mtimeToleranceMs) } ?: same
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) throw e
                    if (parentRel.isNotEmpty()) forgetDir(on, on.abs(parentRel)) // peut-être supprimé par quelqu'un d'autre
                    if (on.client.stat(on.abs(oldRel)) != null) throw e
                    there() ?: throw e
                }
            }

            val fromIsSource = from.kind == FileComparator.SideKind.Source
            val (src, dst) = if (fromIsSource) source to placed else placed to source
            val now = clock()
            db.withWriteTransaction {
                val before = db.fileStates().get(jobId, old.key)
                db.fileStates().delete(jobId, old.key)
                db.fileStates().upsert(
                    stateOf(a.key, if (fromIsSource) fromRel else newRel, src, dst, before?.srcHash, before?.dstHash, now),
                )
                db.conflicts().deleteByKey(jobId, old.key)
                db.conflicts().deleteByKey(jobId, a.key)
            }
            renamedFolders += GlobFilter.ancestors(old.key)
            return ItemResult.Done
        }

        private suspend fun deleteAction(a: PlannedAction, on: Side, expected: RemoteEntry?): ItemResult {
            check(allowed(a.type)) { "suppression non prévue par la méthode ${setup.method}" }
            val rel = expected?.let { on.rel(it) } ?: a.path
            guardWrite(rel)
            check(rel.isNotEmpty()) { "suppression de la racine refusée" }
            val current = on.client.stat(on.abs(rel))
            if (current == null) {
                forget(a)
                return ItemResult.Done
            }
            if (expected != null && !sameEntry(current, expected, on.caps.mtimeToleranceMs)) {
                if (!current.isDirectory) {
                    val s = session!!
                    val other = if (on === s.dst) s.src else s.dst
                    val there = if (on === s.dst) a.source else a.destination
                    changedConflict(a.key, on, rel, other, there?.let { other.rel(it) } ?: fileIn(other, a.path))
                }
                return ItemResult.Skipped("modifié depuis l'analyse")
            }
            if (current.isDirectory) {
                forgetDir(on, on.abs(rel))
                try {
                    on.client.delete(on.abs(rel))
                } catch (e: StorageException) {
                    if (e.error is StorageError.DirectoryNotEmpty) return ItemResult.Skipped("dossier non vide")
                    throw e
                }
                forgetFolder(on, rel)
            } else if (setup.keepVersions > 0) {
                moveToVersions(on, rel, current)
            } else {
                on.client.delete(on.abs(rel))
            }
            forget(a)
            db.conflicts().deleteByKey(jobId, a.key)
            return ItemResult.Done
        }

        private suspend fun forget(a: PlannedAction) {
            if (a.isDirectory) db.fileStates().deleteTree(jobId, a.key, likePrefix(a.key))
            else db.fileStates().delete(jobId, a.key)
        }

        /**
         * « Les deux » : la version du côté qui reçoit est renommée « nom (conflit …).ext », puis la version du côté
         * qui envoie est copiée sous le nom d'origine ; à double sens, la copie renommée va aussi de l'autre côté ;
         * avec « … puis supprimer », le fichier envoyé est ensuite supprimé (copie vérifiée).
         */
        private suspend fun keepBothAction(a: PlannedAction, item: RunItemEntity, firstTry: Boolean): ItemResult {
            val s = session!!
            val reversed = setup.receives
            val from = if (reversed) s.dst else s.src
            val to = if (reversed) s.src else s.dst
            val fromEntry = (if (reversed) a.destination else a.source) ?: return ItemResult.Skipped("envoi absent")
            val toEntry = (if (reversed) a.source else a.destination) ?: return ItemResult.Skipped("réception absente")
            val fromRel = from.rel(fromEntry)
            val toRel = to.rel(toEntry)
            guardWrite(toRel)
            val curFrom = from.client.stat(from.abs(fromRel))
            val curTo = to.client.stat(to.abs(toRel))
            if (firstTry || curTo != null) {
                if (curFrom == null || !sameEntry(curFrom, fromEntry, from.caps.mtimeToleranceMs)) {
                    return ItemResult.Skipped("source modifiée depuis l'analyse")
                }
                if (curTo == null || !sameEntry(curTo, toEntry, to.caps.mtimeToleranceMs)) {
                    return ItemResult.Skipped("destination modifiée depuis l'analyse")
                }
            }
            val bidir = setup.method == SyncMethod.TwoWay
            val parent = toRel.substringBeforeLast('/', "")
            val conflictName = uniqueConflictName(StoragePaths.name(toRel), toEntry.modifiedAt ?: clock(), to, parent,
                from, fromParent = fromRel.substringBeforeLast('/', ""), checkFrom = bidir)
            val conflictRel = if (parent.isEmpty()) conflictName else "$parent/$conflictName"
            if (curTo != null) {
                checkName(to, conflictName)?.let { return it }
                to.client.rename(to.abs(toRel), to.abs(conflictRel))
            }
            val copied = try {
                // Le nom vient d'être libéré : un fichier qui y réapparaît est celui de quelqu'un d'autre.
                copyFile(a.key, from, to, fromRel, toRel, fromEntry, null, firstTry = true, item = item,
                    verifyFinal = setup.method.deletesAfterTransfer)
            } catch (e: Exception) {
                // Remet la version renommée à sa place si la copie n'a pas abouti.
                withContext(NonCancellable) {
                    runCatching {
                        if (to.client.stat(to.abs(toRel)) == null) to.client.rename(to.abs(conflictRel), to.abs(toRel))
                    }
                }
                throw e
            }
            if (copied !is CopyResult.Copied) {
                withContext(NonCancellable) {
                    runCatching {
                        if (to.client.stat(to.abs(toRel)) == null) to.client.rename(to.abs(conflictRel), to.abs(toRel))
                    }
                }
                return copied.result
            }
            recordCopy(a.key, from, copied)
            db.conflicts().deleteByKey(jobId, a.key)
            if (bidir) {
                val fromParent = fromRel.substringBeforeLast('/', "")
                val fromConflictRel = if (fromParent.isEmpty()) conflictName else "$fromParent/$conflictName"
                val renamed = to.client.stat(to.abs(conflictRel))
                if (renamed != null) {
                    var back: CopyResult? = null
                    while (back == null) {
                        back = try {
                            copyFile(s.key(fromConflictRel), to, from, conflictRel, fromConflictRel, renamed, null,
                                firstTry = true, item = null, line = item.id, before = copied.from.size)
                        } catch (_: PausedCopy) {
                            checkpoint()
                            null
                        }
                    }
                    if (back is CopyResult.Copied) recordCopy(s.key(fromConflictRel), to, back) else return back.result
                }
            }
            if (setup.method.deletesAfterTransfer) return deleteSent(a.key, from, fromRel, copied.from)
            return ItemResult.Done
        }

        /**
         * « … puis supprimer » (docs/spec/etape2.md §5.3) : copie du côté [from] (qui envoie) vers [to], copie
         * vérifiée (taille, + SHA-256 avec l'option), puis seulement alors suppression du fichier envoyé. Si [to] a
         * déjà le même fichier (plan : [PlannedAction.alreadyCopied]), il ne reste que la vérification et
         * la suppression ; s'il en a une autre version, rien n'est supprimé (conflit). Une coupure à n'importe quel
         * moment laisse au pire le fichier des deux côtés, jamais d'aucun.
         */
        private suspend fun moveAction(
            a: PlannedAction,
            from: Side,
            to: Side,
            fromEntry: RemoteEntry?,
            toEntry: RemoteEntry?,
            item: RunItemEntity,
            firstTry: Boolean,
        ): ItemResult {
            check(allowed(a.type)) { "déplacement non prévu par la méthode ${setup.method}" }
            val fromRel = fromEntry?.let { from.rel(it) } ?: a.path
            val toRel = targetRel(from, to, fromEntry, toEntry, a.path)
            guardWrite(fromRel)
            check(fromRel.isNotEmpty()) { "suppression de la racine refusée" }
            if (a.alreadyCopied && toEntry != null && !toEntry.isDirectory) {
                val src = from.client.stat(from.abs(fromRel)) ?: run {
                    forget(a)
                    return ItemResult.Skipped("source disparue")
                }
                val dst = to.client.stat(to.abs(toRel))
                // Les deux côtés doivent être restés ce qu'ils étaient à l'analyse, qui les a trouvés identiques.
                if (fromEntry == null || !sameEntry(src, fromEntry, from.caps.mtimeToleranceMs) || dst == null ||
                    !sameEntry(dst, toEntry, to.caps.mtimeToleranceMs)
                ) {
                    if (dst != null && !dst.isDirectory) changedConflict(a.key, from, fromRel, to, toRel)
                    return ItemResult.Skipped("modifié depuis l'analyse")
                }
                if (!verifiedCopy(from, fromRel, src, to, toRel, dst)) {
                    changedConflict(a.key, from, fromRel, to, toRel)
                    return ItemResult.Skipped("versions différentes des deux côtés")
                }
                return deleteSent(a.key, from, fromRel, src)
            }
            // Reprise d'une exécution coupée entre la copie et la suppression : la copie est déjà faite et enregistrée.
            copiedBefore(a.key, from, fromRel, to, toRel)?.let { (f, t) ->
                if (verifiedCopy(from, fromRel, f, to, toRel, t)) return deleteSent(a.key, from, fromRel, f)
            }
            val r = copyFile(a.key, from, to, fromRel, toRel, fromEntry, toEntry, firstTry, item,
                verifyFinal = true)
            if (r !is CopyResult.Copied) return r.result
            // copyFile a vérifié le temporaire (taille, empreinte avec l'option) avant de le mettre en place ; on
            // revérifie le fichier final avant de supprimer quoi que ce soit.
            if (r.to.isDirectory || r.to.size != r.from.size) {
                throw StorageException(StorageError.Io("copie de ${r.toRel} : taille ${r.to.size} au lieu de ${r.from.size}"))
            }
            // L'état des deux côtés d'abord : une coupure avant la suppression laisse un fichier « identique » que la
            // prochaine exécution supprimera, au lieu d'un conflit.
            recordCopy(a.key, from, r)
            db.conflicts().deleteByKey(jobId, a.key)
            return deleteSent(a.key, from, r.fromRel, r.from)
        }

        /**
         * Les deux fichiers sont encore ceux que l'état enregistré après une copie décrit (taille et date de chaque
         * côté) : la copie a eu lieu, seule la suppression manque. null sinon.
         */
        private suspend fun copiedBefore(
            key: String,
            from: Side,
            fromRel: String,
            to: Side,
            toRel: String,
        ): Pair<RemoteEntry, RemoteEntry>? {
            val st = db.fileStates().get(jobId, key) ?: return null
            if (st.isDirectory) return null
            val f = from.client.stat(from.abs(fromRel)) ?: return null
            val t = to.client.stat(to.abs(toRel)) ?: return null
            if (f.isDirectory || t.isDirectory) return null
            val fromIsSrc = from.kind == FileComparator.SideKind.Source
            fun matches(e: RemoteEntry, side: Side, isSrc: Boolean): Boolean {
                val size = if (isSrc) st.srcSize else st.dstSize
                val modified = if (isSrc) st.srcModified else st.dstModified
                return e.size == size && FileComparator.sameTime(e.modifiedAt, modified, side.caps.mtimeToleranceMs)
            }
            return if (matches(f, from, fromIsSrc) && matches(t, to, !fromIsSrc)) f to t else null
        }

        /** Mêmes octets des deux côtés : même taille, et même SHA-256 avec l'option « Comparer par empreinte ». */
        private suspend fun verifiedCopy(
            from: Side,
            fromRel: String,
            src: RemoteEntry,
            to: Side,
            toRel: String,
            dst: RemoteEntry,
        ): Boolean {
            if (src.isDirectory || dst.isDirectory || src.size != dst.size) return false
            if (!setup.compareByHash) return true
            val job = currentCoroutineContext()[Job]
            return Sha256.of(from.client, from.abs(fromRel), job) == Sha256.of(to.client, to.abs(toRel), job)
        }

        /**
         * Supprime le fichier envoyé [rel] du côté [from], seulement s'il est encore celui qui a été copié ([sent]) ;
         * son dossier parent sera supprimé en fin d'exécution s'il est vide (jamais la racine du job). Pas d'ancienne
         * version : le fichier est de l'autre côté.
         */
        private suspend fun deleteSent(key: String, from: Side, rel: String, sent: RemoteEntry): ItemResult {
            guardWrite(rel)
            check(rel.isNotEmpty()) { "suppression de la racine refusée" }
            val current = from.client.stat(from.abs(rel))
            if (current != null) {
                if (current.isDirectory || !sameEntry(current, sent, from.caps.mtimeToleranceMs)) {
                    // Modifié pendant l'envoi : on garde les deux, la prochaine exécution verra un conflit.
                    db.fileStates().delete(jobId, key)
                    return ItemResult.Skipped("modifié pendant l'envoi")
                }
                from.client.delete(from.abs(rel))
            }
            db.fileStates().delete(jobId, key)
            db.conflicts().deleteByKey(jobId, key)
            val parent = rel.substringBeforeLast('/', "")
            if (parent.isNotEmpty()) emptiedFolders += from.kind to parent
            return ItemResult.Done
        }

        private suspend fun uniqueConflictName(
            name: String,
            modifiedAt: Long,
            to: Side,
            toParent: String,
            from: Side,
            fromParent: String,
            checkFrom: Boolean,
        ): String {
            val stamp = CONFLICT_STAMP.format(Instant.ofEpochMilli(modifiedAt).atZone(ZoneId.systemDefault()))
            val (base, ext) = splitName(name)
            var n = 1
            while (true) {
                val candidate = if (n == 1) "$base (conflit $stamp)$ext" else "$base (conflit $stamp $n)$ext"
                val toRel = if (toParent.isEmpty()) candidate else "$toParent/$candidate"
                val fromRel = if (fromParent.isEmpty()) candidate else "$fromParent/$candidate"
                val taken = to.client.stat(to.abs(toRel)) != null ||
                    (checkFrom && from.client.stat(from.abs(fromRel)) != null)
                if (!taken) return candidate
                n++
            }
        }

        /**
         * Le fichier a changé entre l'analyse et l'action : on ne touche à rien et on le signale (sauf en Miroir). Chaque
         * côté est revu sous son propre chemin ; un choix déjà fait ne vaut pas pour ces nouvelles versions.
         */
        private suspend fun changedConflict(key: String, a: Side, aRel: String, b: Side, bRel: String) {
            if (setup.method.isMirror) return
            val existing = db.conflicts().get(jobId, key)
            suspend fun look(side: Side) = try {
                side.client.stat(side.abs(if (side === a) aRel else bRel))
            } catch (e: StorageException) {
                if (e.error.connectionLevel) throw e
                null
            }
            val aIsSource = a.kind == FileComparator.SideKind.Source
            val src = look(if (aIsSource) a else b)
            val dst = look(if (aIsSource) b else a)
            val rel = if ((src != null || dst == null) == aIsSource) aRel else bRel
            db.conflicts().upsert(
                ConflictEntity(
                    id = existing?.id ?: 0, jobId = jobId, key = key, path = rel,
                    reason = (if (src == null || dst == null) ConflictReason.DeletedOnOneSide else ConflictReason.ModifiedBothSides).name,
                    srcSize = src?.size, srcModified = src?.modifiedAt, dstSize = dst?.size, dstModified = dst?.modifiedAt,
                    choice = null, detectedAt = existing?.detectedAt ?: clock(), runId = run.id,
                ),
            )
        }

        // -- écriture sûre --

        /**
         * Copie sûre (docs/spec/etape2.md §5.7). [expectedTo] : ce que l'analyse a vu à la destination (null = rien).
         * [firstTry] faux : cette action a déjà été essayée, la destination peut aussi être ce que cet essai y a mis (réponse
         * perdue), ou rien (mise de côté par cet essai). [line] : la ligne de `run_items` qui compte ses octets et sa place, et
         * [before] les octets que cette ligne a déjà copiés ; [item] null : le temporaire n'y est pas noté, ni repris.
         */
        private suspend fun copyFile(
            key: String,
            from: Side,
            to: Side,
            fromRel: String,
            toRel: String,
            expectedFrom: RemoteEntry?,
            expectedTo: RemoteEntry?,
            firstTry: Boolean,
            item: RunItemEntity?,
            verifyFinal: Boolean = false,
            line: Long = checkNotNull(item).id,
            before: Long = 0,
        ): CopyResult {
            refuseInternal(toRel)?.let { return CopyResult.NotCopied(it) }
            val name = StoragePaths.name(toRel)
            checkPath(to, toRel)?.let { return CopyResult.NotCopied(it) }
            val mirror = setup.method.isMirror

            // 1. Revérifications.
            val src = from.client.stat(from.abs(fromRel))
                ?: return CopyResult.NotCopied(ItemResult.Skipped("source disparue"))
            if (src.isDirectory) return CopyResult.NotCopied(ItemResult.Skipped("source devenue un dossier"))
            if (expectedFrom != null && !sameEntry(src, expectedFrom, from.caps.mtimeToleranceMs)) {
                return CopyResult.NotCopied(ItemResult.Skipped("source modifiée depuis l'analyse"))
            }
            val parentRel = toRel.substringBeforeLast('/', "")
            val parentPath = to.abs(parentRel)
            val tempName = tempName(name, to.caps.maxNameBytes, setup.tag)
            val tempPath = to.abs(if (parentRel.isEmpty()) tempName else "$parentRel/$tempName")
            val finalPath = to.abs(toRel)
            val existing = to.client.stat(finalPath)
            if (existing?.isDirectory == true) return CopyResult.NotCopied(ItemResult.Skipped("un dossier porte ce nom"))
            val asPlanned = if (expectedTo == null) existing == null else
                existing != null && sameEntry(existing, expectedTo, to.caps.mtimeToleranceMs)
            if (!asPlanned) {
                if (!firstTry && existing != null) {
                    placedBefore(to, finalPath, tempPath, existing)?.let { hash ->
                        return CopyResult.Copied(src, existing, fromRel, toRel, hash.ifEmpty { null })
                    }
                }
                if (firstTry || (existing != null && !mirror)) {
                    if (existing != null) changedConflict(key, from, fromRel, to, toRel)
                    return CopyResult.NotCopied(ItemResult.Skipped("destination modifiée depuis l'analyse"))
                }
            }

            // 2-3. Temporaire.
            val parentKnown = parentRel.isNotEmpty() && ensureDir(to, parentPath)
            val tempKey = to.kind to tempPath
            usedTemps += tempKey
            val hashing = setup.compareByHash
            var offset = 0L
            if (!hashing && item != null && from.caps.resumeRead && to.caps.resumeWrite) {
                val mine = sentTemps[tempKey]
                if (mine != null || item.tempPath == tempPath) {
                    val t = to.client.stat(tempPath)
                    if (t != null && !t.isDirectory && t.size in 1..minOf(src.size, mine ?: src.size) &&
                        sameTail(from, from.abs(fromRel), to, tempPath, t.size)
                    ) {
                        offset = t.size
                    }
                }
            }
            noRoom(line, to, parentPath, tempPath, src.size, offset)?.let { return CopyResult.NotCopied(it) }
            if (item != null) {
                db.runs().updateItem(item.id, ItemStatus.Pending.name, offset, tempPath, null, null, clock())
            }
            var digest = if (hashing) MessageDigest.getInstance("SHA-256") else null
            suspend fun transfer(base: Long) {
                val job = currentCoroutineContext()[Job]
                val input = from.client.openRead(from.abs(fromRel), base)
                val room = rooms[line]
                val stream = TransferInputStream(input, digest, job, control.paused, maxOpenPauseMs, { fatal != null }) { n ->
                    room?.wrote(n)
                    progress.live(line, before + base + n)
                }
                try {
                    to.client.upload(tempPath, stream, src.size - base, append = base > 0)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (stream.pausedTooLong) throw PausedCopy()
                    if (stream.stopped) throw StoppedCopy()
                    // Un temporaire qui a rempli le stockage le laisserait plein.
                    if ((e as? StorageException)?.error == StorageError.NoSpace) {
                        withContext(NonCancellable) { runCatching { to.client.delete(tempPath) } }
                    }
                    throw e
                } finally {
                    // Des octets lus : le temporaire a été ouvert par cet essai, son contenu est à nous.
                    if (stream.count > 0) sentTemps[tempKey] = base + stream.count
                    // Fermer attend parfois le serveur : pas sur le fil que partagent les autres copies.
                    withContext(NonCancellable + Dispatchers.IO) { runCatching { input.close() } }
                }
            }
            if (offset < src.size || src.size == 0L) {
                try {
                    transfer(offset)
                } catch (e: StorageException) {
                    // Dossier vu au parcours ou créé plus tôt dans l'exécution, puis supprimé entre-temps par quelqu'un
                    // d'autre : on le recrée et on recommence l'envoi, comme quand `mkdirs` passait à chaque fichier.
                    if (!parentKnown || e.error.connectionLevel) throw e
                    forgetDir(to, parentPath)
                    // Il est là : l'erreur vient d'ailleurs, sauf si une copie voisine vient de le recréer (« introuvable »).
                    if (to.client.stat(parentPath)?.isDirectory == true && e.error !is StorageError.NotFound) throw e
                    ensureDir(to, parentPath)
                    offset = 0
                    digest = if (hashing) MessageDigest.getInstance("SHA-256") else null
                    transfer(0)
                }
            }

            // 4. Vérification. L'empreinte d'abord : la date de la source, posée ensuite, ferait passer le temporaire pour
            // un vieux reste aux yeux d'un autre job.
            var hash: String? = null
            if (digest != null) {
                hash = Sha256.hex(digest.digest())
                val reread = try {
                    Sha256.of(to.client, tempPath, currentCoroutineContext()[Job])
                } catch (e: StorageException) {
                    if (e.error is StorageError.NotFound) throw StorageException(StorageError.Io("temporaire absent"), e)
                    throw e
                }
                if (reread != hash) {
                    runCatching { to.client.delete(tempPath) }
                    throw StorageException(StorageError.Io("empreinte différente après envoi"))
                }
            }

            // 5. Date, posée avant de relire l'entrée : le `stat` du temporaire donne alors à la fois sa taille et la date
            // que le serveur a réellement enregistrée (arrondie, ou refusée), celle que l'état doit retenir.
            if (to.caps.setModified && src.modifiedAt != null) {
                try {
                    to.client.setModified(tempPath, src.modifiedAt)
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) throw e
                }
            }
            val temp = to.client.stat(tempPath) ?: throw StorageException(StorageError.Io("temporaire absent"))
            if (temp.size != src.size) {
                runCatching { to.client.delete(tempPath) }
                throw StorageException(StorageError.Io("taille ${temp.size} au lieu de ${src.size}"))
            }

            // 6-7. Remplacement. Un fichier déjà là est d'abord mis de côté sous `.allsync-swap-*` dans le même
            // dossier (sauf remplacement atomique sans version à garder) : une coupure à ce moment laisse l'original
            // retrouvable, et la prochaine exécution le remet en place avant de comparer (recoverSwaps).
            // Rien à la destination au début de la copie : on tente directement le renommage sans écrasement, qui
            // échoue si un fichier est apparu pendant l'envoi ; on le revoit alors.
            placing[to.kind to finalPath] = temp to hash
            var current = if (existing == null) null else to.client.stat(finalPath)
            var placed = false
            if (current == null) {
                try {
                    to.client.rename(tempPath, finalPath, replace = false)
                    placed = true
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) throw e
                    current = to.client.stat(finalPath) ?: throw e
                    // Renommage fait mais réponse perdue : c'est notre fichier.
                    placed = placedBefore(to, finalPath, tempPath, current) != null
                }
            }
            if (!placed) {
                val there = current!!
                // Créé ou modifié par quelqu'un d'autre pendant l'envoi : conflit, rien n'est écrasé. En Miroir, le côté
                // qui envoie fait foi : l'autre version est remplacée (et gardée en version).
                val changed = existing == null || !sameEntry(there, existing, to.caps.mtimeToleranceMs)
                if (there.isDirectory || (changed && !mirror)) {
                    runCatching { to.client.delete(tempPath) }
                    if (there.isDirectory) return CopyResult.NotCopied(ItemResult.Skipped("un dossier porte ce nom"))
                    changedConflict(key, from, fromRel, to, toRel)
                    return CopyResult.NotCopied(ItemResult.Skipped("destination modifiée pendant l'envoi"))
                }
                if (setup.keepVersions == 0 && to.caps.atomicReplace) {
                    to.client.rename(tempPath, finalPath, replace = true)
                } else {
                    val swapPath = swapReplace(to, tempPath, finalPath, parentRel, name)
                    try {
                        if (setup.keepVersions > 0) {
                            moveToVersions(to, toRel, there.copy(path = swapPath))
                        } else {
                            to.client.delete(swapPath)
                        }
                        dropSwapDir(to, swapPath)
                    } catch (e: StorageException) {
                        // Le nouveau fichier est en place ; l'ancien reste en `.allsync-swap-*`, rangé au prochain passage.
                        if (e.error.connectionLevel) throw e
                    }
                }
            }

            // 8. État. Un renommage garde la taille et la date : le `stat` du temporaire suffit pour une simple copie.
            // On relit le fichier final en WebDAV (ETag connu), où l'ETag peut changer avec le déplacement, et quand
            // la source sera supprimée ensuite ([verifyFinal]) : c'est ce fichier-là, pas le temporaire, qui doit
            // être vérifié avant de supprimer quoi que ce soit.
            val written = if (temp.etag == null && !verifyFinal) temp.copy(path = finalPath) else
                to.client.stat(finalPath) ?: throw StorageException(StorageError.Io("fichier final absent"))
            return CopyResult.Copied(src, written, fromRel, toRel, hash)
        }

        /**
         * [current], trouvé sous le nom final, est ce qu'un essai précédent de cette exécution y a mis : même taille et même
         * date que son temporaire, qui a disparu, et même empreinte avec l'option. Renvoie cette empreinte ("" sans
         * l'option), ou null si ce n'est pas notre fichier.
         */
        private suspend fun placedBefore(to: Side, finalPath: String, tempPath: String, current: RemoteEntry): String? {
            val (entry, hash) = placing[to.kind to finalPath] ?: return null
            if (current.isDirectory || !sameEntry(current, entry, to.caps.mtimeToleranceMs)) return null
            if (to.client.stat(tempPath) != null) return null
            if (hash == null) return ""
            return hash.takeIf { Sha256.of(to.client, finalPath, currentCoroutineContext()[Job]) == it }
        }

        /**
         * Les derniers octets du temporaire (16 Mio au plus) sont ceux de la source : une taille plausible ne suffit pas
         * pour continuer une copie coupée, un bloc envoyé en avance a pu être écrit sans celui d'avant.
         */
        private suspend fun sameTail(from: Side, fromPath: String, to: Side, tempPath: String, size: Long): Boolean {
            val start = (size - RESUME_CHECK_BYTES).coerceAtLeast(0)
            if (start > 0 && !to.caps.resumeRead) return false
            val job = currentCoroutineContext()[Job]
            return try {
                withContext(Dispatchers.IO) { from.client.openRead(fromPath, start).use { a ->
                    to.client.openRead(tempPath, start).use { b ->
                        var left = size - start
                        while (left > 0) {
                            if (job != null && !job.isActive) throw CancellationException("arrêt")
                            val n = minOf(left, Sha256.BUFFER.toLong()).toInt()
                            val x = readFully(a, n) ?: return@withContext false
                            if (!x.contentEquals(readFully(b, n) ?: return@withContext false)) return@withContext false
                            left -= n
                        }
                        true
                    }
                } }
            } catch (e: StorageException) {
                if (e.error.connectionLevel) throw e
                false
            } catch (_: java.io.IOException) {
                false
            }
        }

        /** Exactement [n] octets, ou null si le flux finit avant. */
        private fun readFully(input: java.io.InputStream, n: Int): ByteArray? {
            val buf = ByteArray(n)
            var got = 0
            while (got < n) {
                val r = input.read(buf, got, n - got)
                if (r < 0) return null
                got += r
            }
            return buf
        }

        /**
         * Copie vers le téléphone : pas assez de place pour ce fichier, inutile de remplir l'appareil pour le voir. La place que
         * les copies en cours vont encore prendre est comptée ; si c'est elle qui manque, ce fichier attend son tour, seul.
         */
        private suspend fun noRoom(
            id: Long, to: Side, parentPath: String, tempPath: String, size: Long, offset: Long,
        ): ItemResult? {
            if (to.storage.type != StorageType.PHONE) return null
            val need = size - offset
            // Voir la place et la prendre d'un seul tenant : deux gros fichiers ne comptent pas la même.
            return roomLock.withLock {
                suspend fun short(others: Long): Boolean {
                    val free = try {
                        to.client.space(parentPath)?.freeBytes
                    } catch (e: StorageException) {
                        if (e.error.connectionLevel) throw e
                        null
                    }
                    return free != null && need + others + FREE_MARGIN_BYTES > free
                }
                rooms -= id
                if (need > FREE_MARGIN_BYTES) {
                    var short = short(0)
                    if (short && offset == 0L) {
                        // Un temporaire inutilisable de ce même fichier prend peut-être la place qui manque.
                        runCatching { to.client.delete(tempPath) }
                        short = short(0)
                    }
                    if (short) return ItemResult.Failed(FileErrorKind.NoSpace, "place insuffisante sur le téléphone", null)
                    val others = rooms.values.sumOf { it.left }
                    if (others > 0 && short(others)) return ItemResult.Alone(next = false)
                }
                rooms[id] = RoomTaken(need)
                null
            }
        }

        /**
         * Met [finalPath] de côté, puis met le temporaire à sa place ; renvoie où est l'ancien fichier. Il s'appelle
         * `.allsync-swap-<n>-<nom>` ; si ce nom ne tient pas, il garde le sien dans un dossier `.allsync-swap-<n>/` : après
         * une coupure, on retrouve toujours le nom d'origine en entier.
         */
        private suspend fun swapReplace(to: Side, tempPath: String, finalPath: String, parentRel: String, name: String): String {
            val id = GlobFilter.SWAP_PREFIX + (if (setup.tag.isEmpty()) "" else setup.tag + ".") +
                java.lang.Long.toHexString(clock() xor System.nanoTime()).takeLast(8)
            fun at(rel: String) = to.abs(if (parentRel.isEmpty()) rel else "$parentRel/$rel")
            val swapPath = if (bytes("$id-$name") <= to.caps.maxNameBytes) at("$id-$name") else {
                to.client.mkdirs(at(id))
                at("$id/$name")
            }
            try {
                to.client.rename(finalPath, swapPath)
                to.client.rename(tempPath, finalPath)
            } catch (e: Throwable) {
                // Même après un arrêt : sinon seule la prochaine exécution remettrait l'original.
                withContext(NonCancellable) {
                    runCatching { if (to.client.stat(finalPath) == null) to.client.rename(swapPath, finalPath) }
                    runCatching { dropSwapDir(to, swapPath) }
                }
                throw e
            }
            return swapPath
        }

        private suspend fun moveToVersions(on: Side, rel: String, entry: RemoteEntry): String {
            // La partie commune à plusieurs fichiers est créée à l'avance, une seule fois.
            ensureDir(on, StoragePaths.parent(on.abs("${GlobFilter.INTERNAL_DIR}/versions/$rel")))
            return this@DefaultSyncEngine.moveToVersions(on, rel, entry) { versionDirs += on.kind to it }
        }

        private fun checkName(to: Side, name: String): ItemResult? {
            return if (refusedPart(to, name) { false } != null) ItemResult.Failed(FileErrorKind.NameNotAllowed, "nom refusé : $name", StorageError.NameNotAllowed(name)) else null
        }

        /** Comme [checkName] pour chaque dossier de [rel] qui n'existe pas encore sur [to], et pour son dernier élément. */
        private fun checkPath(to: Side, rel: String): ItemResult? =
            refusedPart(to, rel) { session!!.key(it) in folders.getValue(to.kind) }?.let { part ->
                ItemResult.Failed(FileErrorKind.NameNotAllowed, "nom refusé : $part", StorageError.NameNotAllowed(part))
            }

        /** Jamais d'écriture hors de la racine du job ni dans `.allsync/` (sauf versions). */
        private fun guardWrite(rel: String) {
            check(!GlobFilter.isInsideInternal(rel)) { "écriture dans .allsync refusée : $rel" }
            StoragePaths.normalize(rel) // refuse « .. »
        }

        /** Comme [guardWrite] pour ce qui crée : un nom piégé ne fait échouer que ce fichier, pas toute la synchro. */
        private fun refuseInternal(rel: String): ItemResult? {
            if (GlobFilter.isInsideInternal(rel)) {
                return ItemResult.Failed(FileErrorKind.NameNotAllowed, "nom réservé : $rel", StorageError.NameNotAllowed(rel))
            }
            StoragePaths.normalize(rel) // refuse « .. »
            return null
        }

        // -- fin --

        private suspend fun pruneVersions() {
            if (setup.keepVersions <= 0) return
            val s = session ?: return
            for ((kind, dir) in versionDirs) {
                val side = s.side(kind)
                try {
                    val files = side.client.list(dir).filter { !it.isDirectory && it.skipped == null }
                        .sortedWith(versionOrder.reversed())
                    files.drop(setup.keepVersions).forEach { side.client.delete(it.path) }
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) return
                }
            }
        }

        /**
         * Anciennes versions de plus de [VERSIONS_MAX_AGE_MS], fichiers supprimés compris : une fois par jour au plus, à la
         * première synchro du jour réussie sans erreur ni conflit. L'âge vient de l'horodatage du nom (un fichier mis de côté
         * garde sa date de modification, souvent ancienne) ; ce qui n'a pas exactement le nom d'une version reste.
         */
        private suspend fun expireVersions() {
            val now = clock()
            if (run.errors > 0 || db.conflicts().forJob(jobId).any { it.choice == null }) return
            val last = db.runs().lastSuccessAt(jobId)
            if (last != null && Math.floorDiv(last, DAY_MS) == Math.floorDiv(now, DAY_MS)) return
            val s = session ?: return
            for (side in listOfNotNull(s.src.takeIf { setup.writesSource }, s.dst.takeIf { setup.writesDestination })) {
                try {
                    expireIn(side, side.abs("${GlobFilter.INTERNAL_DIR}/versions"), now, depth = 0)
                } catch (_: FatalError) {
                    return // réglages changés entre-temps : la synchro, elle, est finie
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) return // sinon : pas encore d'anciennes versions
                }
            }
        }

        /** Vrai si [dir] a perdu un fichier ou un dossier ; il est supprimé s'il en devient vide (jamais la racine). */
        private suspend fun expireIn(side: Side, dir: String, now: Long, depth: Int): Boolean {
            checkpoint()
            val entries = side.client.list(dir).filter { it.skipped == null }
            var removed = false
            for (e in entries) {
                try {
                    if (e.isDirectory) {
                        if (depth < Scanner.MAX_DEPTH && expireIn(side, e.path, now, depth + 1)) removed = true
                    } else if (depth > 0) {
                        val at = versionTime(StoragePaths.name(dir), e.name, side.caps.maxNameBytes) ?: continue
                        if (now - at <= VERSIONS_MAX_AGE_MS) continue
                        side.client.delete(e.path)
                        removed = true
                    }
                } catch (ex: StorageException) {
                    if (ex.error.connectionLevel) throw ex
                }
            }
            if (removed && depth > 0 && side.client.list(dir).isEmpty()) {
                side.client.delete(dir)
                return true
            }
            return false
        }

        /**
         * Supprime les temporaires oubliés : ceux de ce job tout de suite ; ceux d'un autre job, d'un autre téléphone ou
         * d'une ancienne version de l'app seulement s'ils sont vieux et n'ont pas bougé depuis le parcours (quelqu'un
         * les écrit peut-être) ; jamais ce qui est peut-être la dernière copie d'un fichier ([Leftover.onlyCopy]).
         */
        private suspend fun cleanLeftovers(leftovers: List<Leftover>) {
            for (l in leftovers) {
                val path = l.item.entry.path
                if (l.onlyCopy || (l.side.kind to path) in usedTemps) continue
                if (!l.own && !l.old) continue
                try {
                    if (!l.own) {
                        val now = l.side.client.stat(path) ?: continue
                        if (now.size != l.item.entry.size || now.modifiedAt != l.item.entry.modifiedAt) continue
                    }
                    l.side.client.delete(path)
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) return
                }
            }
        }

        /**
         * Les sous-dossiers vidés par « … puis supprimer » sont supprimés, les plus profonds d'abord, en remontant
         * tant qu'ils sont vides ; jamais la racine du job, jamais un dossier où il reste quelque chose (fichier
         * filtré, caché, ou ajouté entre-temps).
         */
        private suspend fun cleanEmptiedFolders() {
            if (emptiedFolders.isEmpty()) return
            val s = session ?: return
            val candidates = LinkedHashSet<Pair<FileComparator.SideKind, String>>()
            for ((kind, dir) in emptiedFolders) {
                var d = dir
                while (d.isNotEmpty()) {
                    candidates += kind to d
                    d = d.substringBeforeLast('/', "")
                }
            }
            for ((kind, rel) in candidates.sortedByDescending { it.second.count { c -> c == '/' } }) {
                if (rel.isEmpty() || GlobFilter.isInsideInternal(rel)) continue
                val side = s.side(kind)
                try {
                    val path = side.abs(rel)
                    if (side.client.stat(path)?.isDirectory != true) continue
                    if (side.client.list(path).isNotEmpty()) continue
                    forgetDir(side, path)
                    side.client.delete(path)
                    forgetFolder(side, rel)
                    db.fileStates().deleteTree(jobId, s.key(rel), likePrefix(s.key(rel)))
                } catch (e: StorageException) {
                    if (e.error.connectionLevel) return
                }
            }
        }

        private suspend fun checkpoint() {
            if (fatal != null) throw StoppedCopy()
            if (control.paused.value) {
                // Une seule copie note la pause et sa fin, les autres attendent derrière.
                pauseLock.withLock {
                    if (control.paused.value) {
                        saveRun { it.copy(state = RunState.Paused.name) }
                        progress.emit(force = true)
                        control.checkpoint()
                        saveRun { it.copy(state = RunState.Running.name) }
                    }
                }
                if (fatal != null) throw StoppedCopy()
            }
            currentCoroutineContext()[Job]?.let { if (!it.isActive) throw CancellationException("arrêt") }
            ensureSetupCurrent()
        }

        /**
         * Le job ou un de ses stockages a changé de cible pendant l'exécution (autre dossier, autre serveur) : on
         * s'arrête avant d'écrire un état qui ne vaudrait que pour l'ancienne cible (il ferait croire à des
         * suppressions à la prochaine synchro).
         */
        private suspend fun ensureSetupCurrent() {
            val job = db.jobs().get(jobId)
            val changed = job == null || signatureOf(job) != setup.signature ||
                listOf(setup.job.localStorageId, setup.job.remoteStorageId).any { id ->
                    val now = db.storages().get(id)
                    val before = if (id == setup.job.localStorageId) setup.sourceEntity else setup.destinationEntity
                    now == null || now.targetDiffers(before)
                } || session?.let { !jobClients.samePassword(job, it.dst.client) } == true
            if (changed) throw FatalError(RunFailure.Unexpected("réglages du job modifiés pendant la synchro"), settingsChanged = true)
        }

        private suspend fun finished(): SyncOutcome {
            val now = clock()
            val pending = db.conflicts().forJob(jobId).count { it.choice == null }
            val state = when {
                pending > 0 -> RunState.Conflicts
                run.errors > 0 -> RunState.Partial
                else -> RunState.Success
            }
            run = run.copy(
                state = state.name, endedAt = now, conflicts = pending, failureKind = null, failureStorageId = null,
                failureDetail = null, mainErrorKind = errorKinds.maxByOrNull { it.value }?.key?.name,
            )
            db.runs().upsert(run)
            // Confirmées pour cette synchro, ou pour celle qu'elle reprend.
            val approved = confirmations == null || confirmations.get(jobId) != null
            confirmations?.clear(jobId)
            db.runs().pruneItems(run.id)
            db.withWriteTransaction {
                // Des suppressions restent à montrer si cette synchro n'a pas tout lu, ou si la méthode vient de changer.
                val job = db.jobs().get(jobId)
                val pendingReview = job?.lastSuccessAt == DELETIONS_TO_REVIEW ||
                    job?.lastSuccessAt == DELETIONS_APPROVED && !approved
                val toReview = pendingReview && (incompletePlan || signatureOf(job!!) != setup.signature)
                db.jobs().setLastRun(jobId, run.id, now, if (toReview) DELETIONS_TO_REVIEW else now)
            }
            progress.update { it.copy(conflicts = pending, currentPath = null) }
            progress.emit(force = true)
            return SyncOutcome(run.id, jobId, state)
        }

        private suspend fun failed(failure: RunFailure): SyncOutcome {
            val now = clock()
            val (kind, sid, detail) = failure.toColumns()
            // Connexion perdue : les copies commencées restent notées, la prochaine exécution les continuera (cutRun). La
            // signature des réglages va dans `failure_detail`, inutilisé pour cette sorte d'échec.
            val resumable = failure is RunFailure.StorageUnreachable
            val temps = when {
                !resumable -> emptyList()
                planWritten -> pendingTemps(run.id)
                else -> resumeTemps.values.toList()
            }
            run = run.copy(
                state = RunState.Failed.name, endedAt = now, failureKind = kind, failureStorageId = sid,
                failureDetail = if (resumable) setup.signature else detail,
                mainErrorKind = errorKinds.maxByOrNull { it.value }?.key?.name,
            )
            db.runs().upsert(run)
            db.runs().pruneItems(run.id)
            if (temps.isNotEmpty()) db.runs().insertItems(temps.map { it.copy(id = 0, runId = run.id) })
            cutRunId?.let { db.runs().pruneItems(it) }
            db.jobs().setLastRun(jobId, run.id, now, null)
            // Coupée par le réseau, elle se reprendra ; un autre échec demande de regarder de nouveau.
            if (!resumable) confirmations?.clear(jobId)
            return SyncOutcome(run.id, jobId, RunState.Failed, failure)
        }

        /** Arrêt (coroutine annulée) : Cancelled si l'utilisateur l'a voulu, Interrupted sinon (reprise plus tard). */
        private suspend fun stopped() {
            if (!::run.isInitialized) return
            val state = if (control.stopReason == StopReason.User) RunState.Cancelled else RunState.Interrupted
            run = run.copy(state = state.name, endedAt = if (state == RunState.Cancelled) clock() else null)
            if (state == RunState.Cancelled) run = run.copy(failureDetail = null)
            db.runs().upsert(run)
            if (state == RunState.Cancelled) db.runs().pruneItems(run.id)
            if (state == RunState.Cancelled) {
                forgetApproval(jobId)
                confirmations?.clear(jobId)
            }
        }
    }

    companion object {
        /** Une exécution interrompue se reprend pendant 24 h. */
        const val RESUME_WINDOW_MS = 24 * 3_600_000L

        /** Fermés à toutes les apps depuis Android 11, même avec l'accès à tous les fichiers. */
        private val PHONE_CLOSED_FOLDERS = setOf("/Android/data", "/Android/obb")

        /** Garde-fou de suppression massive : plus de 100 fichiers et plus de la moitié d'un côté. */
        const val MASS_DELETE_MIN = 100

        const val MAX_RECENT = 20

        /** Fichiers copiés en même temps (docs/spec/etape2.md §5.1), chacun avec ses propres connexions. */
        const val MAX_TRANSFERS = 3
        const val ONE_AT_A_TIME_MS = 24 * 3_600_000L

        /** Une erreur arrête la synchro : temps laissé aux autres copies pour finir leur dernière opération et leur état. */
        private const val STOP_GRACE_MS = 5_000L

        private const val MAX_EXTENSION_BYTES = 64

        private const val DAY_MS = 24 * 3_600_000L

        /** Une ancienne version est gardée 30 jours. */
        const val VERSIONS_MAX_AGE_MS = 30 * DAY_MS

        /** `failure_kind` de [RunFailure.StorageUnreachable]. */
        private val UNREACHABLE = RunFailure.StorageUnreachable(0).toColumns().first

        /**
         * Fin d'un temporaire comparée à la source avant de continuer une copie coupée. Doit rester au-dessus de ce qu'un
         * client envoie d'avance (SMB : 4 × 2 Mio ; SFTP : 64 × 32 Kio) : un bloc jamais écrit ne peut être que là.
         */
        const val RESUME_CHECK_BYTES = 16L shl 20

        /** Place laissée libre sur le téléphone ; les fichiers plus petits que ça sont toujours tentés. */
        const val FREE_MARGIN_BYTES = 16L shl 20

        /** Un temporaire qui n'est pas à ce job n'est nettoyé qu'au-delà. */
        const val FOREIGN_TEMP_AGE_MS = 7 * 24 * 3_600_000L

        private val CONFLICT_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")
        private val VERSION_STAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        /** Empreinte des réglages qui changent le plan. */
        internal fun signatureOf(job: JobEntity): String {
            val text = listOf(
                job.localStorageId, job.localPath, job.remoteStorageId, job.remotePath, job.method,
                job.includeGlobs, job.excludeGlobs, job.conflictPolicy, job.compareByHash,
            ).joinToString("\u0000") + if (job.encrypt) "\u0000chiffré" else "" // sinon, la même qu'avant la v0.8
            val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            return "sig:" + Sha256.hex(d).take(16)
        }

        private val VERSION_NAME = Regex("""\.(\d{8}-\d{6})(?:-(\d+))?""")

        /**
         * Ordre des anciennes versions, de la plus ancienne à la plus récente : par horodatage du nom puis par numéro
         * (`a.20261220-101500.txt` < `a.20261220-101500-2.txt`), et pas par ordre alphabétique (où `-` passe avant `.`).
         */
        internal val versionOrder: Comparator<RemoteEntry> = compareBy<RemoteEntry>(
            { VERSION_NAME.findAll(it.name).lastOrNull()?.groupValues?.get(1) ?: "" },
            { VERSION_NAME.findAll(it.name).lastOrNull()?.groupValues?.get(2)?.toIntOrNull() ?: 1 },
            { it.modifiedAt ?: 0L },
            { it.name },
        )

        /** `<nom>.<horodatage>[-<n>].<ext>` ; trop long, le nom est raccourci mais l'horodatage reste. */
        internal fun versionName(name: String, stamp: String, n: Int, maxBytes: Int): String {
            val mark = if (n == 1) ".$stamp" else ".$stamp-$n"
            val (base, ext) = splitName(name)
            val full = "$base$mark$ext"
            return when {
                bytes(full) <= maxBytes -> full
                bytes(ext) <= MAX_EXTENSION_BYTES -> truncateName(full, maxBytes, keepSuffix = "$mark$ext")
                else -> truncateName("$name$mark", maxBytes, keepSuffix = mark)
            }
        }

        /** Quand [file] est devenu une ancienne version de [name], null si ce n'est pas exactement un nom de version. */
        internal fun versionTime(name: String, file: String, maxBytes: Int): Long? =
            VERSION_NAME.findAll(file).firstNotNullOfOrNull { m ->
                val (stamp, n) = m.destructured
                val number = if (n.isEmpty()) 1 else n.toIntOrNull()?.takeIf { it > 1 } ?: return@firstNotNullOfOrNull null
                if (!versionName(name, stamp, number, maxBytes).equals(file, ignoreCase = true)) return@firstNotNullOfOrNull null
                runCatching { LocalDateTime.parse(stamp, VERSION_STAMP).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
            }

        internal fun nested(a: String, b: String): Boolean =
            StoragePaths.relativize(a, b) != null || StoragePaths.relativize(b, a) != null

        /** `IMG.jpg` → (`IMG`, `.jpg`) ; `.bashrc` et `README` n'ont pas d'extension. */
        internal fun splitName(name: String): Pair<String, String> {
            val i = name.lastIndexOf('.')
            return if (i <= 0) name to "" else name.substring(0, i) to name.substring(i)
        }

        /** Marque d'un job sur ce téléphone, toujours la même (la reprise doit retrouver ses temporaires). */
        internal fun ownerTag(installId: String, jobId: Long): String = if (installId.isEmpty()) "" else
            Sha256.hex(MessageDigest.getInstance("SHA-256").digest("$installId\u0000$jobId".toByteArray())).take(8)

        /** `.<nom>.<marque>.allsync-part`, nom raccourci s'il dépasse la longueur permise. */
        internal fun tempName(name: String, maxBytes: Int, tag: String): String {
            val suffix = (if (tag.isEmpty()) "" else ".$tag") + GlobFilter.PART_SUFFIX
            return truncateName(".$name$suffix", maxBytes, keepSuffix = suffix)
        }

        private val TEMP_NAME = Regex("""\.(.+?)(?:\.([0-9a-f]{8}))?\.allsync-part""")
        private val SHORTENED = Regex(""".*~[0-9a-f]{8}""")

        /** La marque d'un temporaire, "" sans marque (versions 0.1 à 0.4). */
        internal fun tempOwner(tempName: String): String = TEMP_NAME.matchEntire(tempName)?.groupValues?.get(2).orEmpty()

        /** Le fichier dont c'est le temporaire, null si son nom a été raccourci ou n'est pas reconnu. */
        internal fun tempTarget(tempName: String): String? =
            TEMP_NAME.matchEntire(tempName)?.groupValues?.get(1)?.takeIf { !SHORTENED.matches(it) }

        /** La marque d'un `.allsync-swap-<marque>.<n>-<nom>`, "" pour l'ancien format `.allsync-swap-<n>-<nom>`. */
        internal fun swapOwner(swapName: String): String =
            swapName.removePrefix(GlobFilter.SWAP_PREFIX).substringBefore('-').substringBefore('.', "")

        internal fun bytes(name: String): Int = name.toByteArray(Charsets.UTF_8).size

        /** [name] est peut-être passé par [truncateName] : il en a la forme et la longueur (jamais d'erreur dans ce sens). */
        internal fun maybeShortened(name: String, maxBytes: Int): Boolean =
            bytes(name) >= maxBytes - 8 && Regex(""".*~[0-9a-f]{8}(\..*)?""", RegexOption.DOT_MATCHES_ALL).matches(name)

        internal fun truncateName(name: String, maxBytes: Int, keepSuffix: String = ""): String {
            if (bytes(name) <= maxBytes) return name
            val tag = "~" + Sha256.hex(MessageDigest.getInstance("SHA-256").digest(name.toByteArray())).take(8)
            val (base, ext) = if (keepSuffix.isNotEmpty() && name.endsWith(keepSuffix)) {
                name.removeSuffix(keepSuffix) to keepSuffix
            } else {
                // Une « extension » interminable n'en est pas une : sans ça, il ne resterait rien à raccourcir.
                splitName(name).let { if (bytes(it.second) > MAX_EXTENSION_BYTES) name to "" else it }
            }
            var b = base
            while (b.isNotEmpty() && bytes(b + tag + ext) > maxBytes) {
                b = b.dropLast(if (b.length > 1 && Character.isSurrogatePair(b[b.length - 2], b.last())) 2 else 1)
            }
            return b + tag + ext
        }

        /** Préfixe LIKE d'un dossier (`%` et `_` échappés), pour [com.allsync.data.db.FileStateDao.deleteTree]. */
        internal fun likePrefix(key: String): String =
            key.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "/"

        internal fun sameEntry(a: RemoteEntry, b: RemoteEntry, tolerance: Long): Boolean =
            a.isDirectory == b.isDirectory && (a.isDirectory || (a.size == b.size &&
                FileComparator.sameTime(a.modifiedAt, b.modifiedAt, tolerance)))

        internal fun kindOf(error: StorageError): FileErrorKind = when (error) {
            is StorageError.AccessDenied -> FileErrorKind.AccessDenied
            is StorageError.NotFound -> FileErrorKind.NotFound
            StorageError.NoSpace -> FileErrorKind.NoSpace
            is StorageError.TooLarge -> FileErrorKind.TooLarge
            is StorageError.NameNotAllowed -> FileErrorKind.NameNotAllowed
            is StorageError.Undecryptable -> FileErrorKind.Undecryptable
            is StorageError.Io, is StorageError.Protocol, is StorageError.Unreachable -> FileErrorKind.Network
            else -> FileErrorKind.Other
        }

        internal fun failureOf(error: StorageError, storageId: Long, path: String?): RunFailure = when (error) {
            is StorageError.Unreachable -> RunFailure.StorageUnreachable(storageId)
            StorageError.LocalNetworkDenied -> RunFailure.LocalNetworkDenied
            StorageError.AuthFailed, StorageError.SecretMissing, is StorageError.KeyUnusable -> RunFailure.AuthRejected(storageId)
            is StorageError.TlsError ->
                when {
                    error.names.isNotEmpty() -> RunFailure.CertificateMismatch(storageId, error.names)
                    error.detail == StorageError.TlsError.SESSION_REUSE -> RunFailure.Unexpected(RunFailure.TLS_SESSION_REUSE)
                    error.detail == StorageError.TlsError.UNSUPPORTED -> RunFailure.Unexpected(RunFailure.TLS_UNSUPPORTED)
                    else -> RunFailure.IdentityChanged(storageId)
                }
            is StorageError.FingerprintUnknown -> RunFailure.IdentityUnknown(storageId)
            is StorageError.FingerprintChanged -> RunFailure.IdentityChanged(storageId)
            is StorageError.ShareNotFound -> RunFailure.FolderMissing(storageId, path ?: error.share.orEmpty())
            is StorageError.NotFound -> RunFailure.FolderMissing(storageId, path ?: error.path)
            is StorageError.NotADirectory -> RunFailure.FolderMissing(storageId, path ?: error.path)
            StorageError.AllFilesAccessMissing -> RunFailure.AllFilesAccessMissing
            StorageError.NoSpace -> RunFailure.NoSpace(storageId)
            StorageError.EncryptionPasswordMissing -> RunFailure.Unexpected(RunFailure.ENCRYPTION_PASSWORD_MISSING)
            is StorageError.EncryptedFolderUnreadable -> RunFailure.Unexpected(RunFailure.ENCRYPTED_FOLDER_UNREADABLE)
            is StorageError.FolderEncrypted -> RunFailure.Unexpected(RunFailure.FOLDER_ENCRYPTED)
            else -> RunFailure.Unexpected(error.toString())
        }
    }
}

/** Avancement d'une exécution, émis au plus toutes les 250 ms et à chaque fichier fini. */
internal class Progress(
    runId: Long,
    jobId: Long,
    startedAt: Long,
    private val listener: SyncListener,
    private val clock: () -> Long,
) {
    @Volatile
    var value = SyncProgress(runId = runId, jobId = jobId, startedAt = startedAt, phase = SyncPhase.Connecting)
        private set
    private val lock = Any()

    /** Un seul envoi à la fois, dans l'ordre : l'écran ne reçoit jamais un avancement plus ancien que le précédent. */
    private val emitLock = Any()
    private var lastEmit = 0L
    private var completedBytes = 0L

    /** Fichiers en cours : octets faits et chemin, par ligne de `run_items`. */
    private val current = LinkedHashMap<Long, Pair<Long, String?>>()
    private val samples = ArrayDeque<Pair<Long, Long>>()

    fun update(block: (SyncProgress) -> SyncProgress) = synchronized(lock) { value = block(value) }

    fun phase(phase: SyncPhase) {
        update { it.copy(phase = phase) }
        emit(force = true)
    }

    /** Octets déjà comptés avant le premier transfert (reprise). */
    fun baseBytes(bytes: Long) = synchronized(lock) { completedBytes = bytes }

    fun start(id: Long, path: String) = synchronized(lock) {
        current[id] = 0L to path
        value = value.copy(currentPath = path)
    }

    /** Octets du fichier [id] (appelé depuis le fil du transfert). */
    fun live(id: Long, bytesInFile: Long) {
        synchronized(lock) {
            current[id] = bytesInFile to current[id]?.second
            count()
        }
        emit()
    }

    fun fileDone(id: Long, size: Long) = synchronized(lock) {
        completedBytes += size
        drop(id)
        count()
    }

    /** Le fichier [id] n'est plus en cours, sans être fait. */
    fun drop(id: Long) = synchronized(lock) {
        current -= id
        value = value.copy(currentPath = current.values.lastOrNull { it.second != null }?.second)
    }

    /** Somme de tous les fichiers en cours ; un nouvel essai qui recommence un fichier ne fait pas reculer l'avancement. */
    private fun count() {
        val total = (completedBytes + current.values.sumOf { it.first }).coerceAtMost(value.totalBytes).coerceAtLeast(value.doneBytes)
        value = value.copy(doneBytes = total, bytesPerSecond = speed(total))
    }

    private fun speed(total: Long): Long {
        val now = clock()
        samples.addLast(now to total)
        while (samples.size > 2 && now - samples.first().first > 5_000) samples.removeFirst()
        val (t0, b0) = samples.first()
        val dt = now - t0
        return if (dt < 500) value.bytesPerSecond else ((total - b0) * 1000 / dt).coerceAtLeast(0)
    }

    fun emit(force: Boolean = false) {
        val now = clock()
        synchronized(emitLock) {
            val snapshot = synchronized(lock) {
                if (!force && now - lastEmit < 250) return
                lastEmit = now
                value
            }
            listener.onProgress(snapshot)
        }
    }
}
