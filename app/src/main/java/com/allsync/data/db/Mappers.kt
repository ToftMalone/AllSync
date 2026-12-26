package com.allsync.data.db

import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.Endpoint
import com.allsync.data.model.FileError
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.FileVersion
import com.allsync.data.model.Filters
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobOptions
import com.allsync.data.model.JobStatus
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.data.model.keepingPin
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncRun
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.Triggers
import com.allsync.sync.RunState
import com.allsync.sync.SyncPhase
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/*
 * Conversions entre les lignes Room et les modèles de l'app. Les énumérations inconnues (base écrite par une version
 * plus récente) retombent sur la valeur la plus prudente.
 */

fun Long.toLocalDateTime(): LocalDateTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(this), ZoneId.systemDefault())

fun LocalDateTime.toEpochMs(): Long = atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

inline fun <reified E : Enum<E>> enumOr(name: String?, default: E): E =
    name?.let { n -> enumValues<E>().firstOrNull { it.name == n } } ?: default

// ---- Stockages ------------------------------------------------------------------------------------------------------

fun StorageEntity.toModel(): Storage {
    val t = enumOr(type, StorageType.PHONE)
    return Storage(
        id = id,
        type = t,
        name = name,
        host = host,
        port = port,
        username = username,
        share = share,
        secure = secure,
        auth = enumOr(auth, StorageAuth.Password),
        freeBytes = freeBytes,
        totalBytes = totalBytes,
        status = enumOr(status, StorageStatus.Unknown),
        lastSeenAt = lastSeenAt?.toLocalDateTime(),
        domain = domain,
        implicitTls = implicitTls,
        passiveMode = passiveMode,
        pinnedFingerprint = pinnedFingerprint,
        offlineSince = offlineSince?.toLocalDateTime(),
        alertIgnoredAt = alertIgnoredAt?.toLocalDateTime(),
        connectedUnencrypted = lastError == UNENCRYPTED_MARK,
    )
}

/**
 * La ligne à enregistrer pour [this], en gardant de [existing] ce que le formulaire ne connaît pas (joignabilité,
 * espace, position). Si l'adresse change (type, hôte, port, partage, utilisateur), l'état de joignabilité et
 * l'empreinte épinglée repartent de zéro (sauf l'empreinte SFTP, voir [keepingPin]).
 */
fun Storage.toEntity(existing: StorageEntity?, position: Int, now: Long): StorageEntity {
    val sameTarget = existing != null && existing.type == type.name && existing.host == host &&
        existing.port == port && existing.share == share && existing.username == username
    val keep = if (sameTarget) existing else null
    return StorageEntity(
        id = id,
        type = type.name,
        name = name.trim(),
        host = host?.trim(),
        port = port,
        username = username,
        share = share,
        domain = domain,
        secure = secure,
        implicitTls = implicitTls,
        passiveMode = passiveMode,
        auth = auth.name,
        pinnedFingerprint = keepingPin(existing?.toModel()).pinnedFingerprint ?: keep?.pinnedFingerprint,
        freeBytes = keep?.freeBytes ?: freeBytes,
        totalBytes = keep?.totalBytes ?: totalBytes,
        status = keep?.status ?: StorageStatus.Unknown.name,
        lastSeenAt = keep?.lastSeenAt,
        lastCheckAt = keep?.lastCheckAt,
        offlineSince = keep?.offlineSince,
        lastError = keep?.lastError,
        alertIgnoredAt = keep?.alertIgnoredAt,
        position = existing?.position ?: position,
        createdAt = existing?.createdAt ?: now,
    )
}

// ---- Jobs -----------------------------------------------------------------------------------------------------------

private fun globs(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

/** Le job sans son état calculé (status, conflits en attente : voir `RealRepository`). */
fun JobEntity.toModel(
    status: JobStatus = JobStatus.Idle,
    pendingConflicts: Int = 0,
    choicesToApply: Int = 0,
): Job = Job(
    id = id,
    name = name,
    remote = Endpoint(remoteStorageId, remotePath),
    local = Endpoint(localStorageId, localPath),
    // Valeur inconnue (base écrite par une version plus récente) : la plus prudente, qui ne supprime rien.
    method = enumOr(method, SyncMethod.SendOnly),
    triggers = Triggers(
        scheduled = scheduled,
        interval = SyncInterval.of(intervalMinutes),
        dailyAt = dailyAt?.takeIf { it in Triggers.DAY_MINUTES },
        wifiOnly = wifiOnly,
        chargingOnly = chargingOnly,
        onNewFile = onNewFile,
    ),
    filters = Filters(include = globs(includeGlobs), exclude = globs(excludeGlobs)),
    options = JobOptions(
        conflictPolicy = enumOr(conflictPolicy, ConflictPolicy.Ask),
        keepVersions = keepVersions,
        compareByHash = compareByHash,
        encrypt = encrypt,
        notify = enumOr(notifyWhen, NotifyWhen.OnError),
    ),
    status = status,
    lastRunAt = lastRunAt?.toLocalDateTime(),
    lastRunId = lastRunId,
    pendingConflicts = pendingConflicts,
    choicesToApply = choicesToApply,
    nextRunAt = nextRunAt?.toLocalDateTime(),
    enabled = enabled && invalidReason == null,
    invalidReason = invalidReason?.let { enumOr(it, JobInvalidReason.BothRemote) },
)

/** La ligne à enregistrer pour [this], en gardant de [existing] ce que le moteur et le planificateur y ont écrit. */
fun Job.toEntity(existing: JobEntity?, position: Int, now: Long): JobEntity = JobEntity(
    id = id,
    name = name.trim(),
    remoteStorageId = remote.storageId,
    remotePath = remote.path,
    localStorageId = local.storageId,
    localPath = local.path,
    method = method.name,
    enabled = enabled && invalidReason == null,
    scheduled = triggers.scheduled,
    intervalMinutes = triggers.interval.minutes,
    dailyAt = triggers.dailyAt,
    wifiOnly = triggers.wifiOnly,
    chargingOnly = triggers.chargingOnly,
    onNewFile = triggers.onNewFile,
    includeGlobs = filters.include.joinToString("\n"),
    excludeGlobs = filters.exclude.joinToString("\n"),
    conflictPolicy = options.conflictPolicy.name,
    keepVersions = options.keepVersions.coerceIn(0, 10),
    compareByHash = options.compareByHash,
    encrypt = options.encrypt,
    notifyWhen = options.notify.name,
    position = existing?.position ?: position,
    createdAt = existing?.createdAt ?: now,
    lastRunId = existing?.lastRunId,
    lastRunAt = existing?.lastRunAt,
    lastSuccessAt = existing?.lastSuccessAt,
    nextRunAt = existing?.nextRunAt,
    invalidReason = invalidReason?.name,
)

/**
 * Vrai si [other] désigne un autre endroit (type, adresse, port, partage ou chemin de base, compte) : les fichiers vus
 * à travers ce stockage ne sont plus les mêmes, l'état des jobs qui l'utilisent ne veut plus rien dire.
 */
fun StorageEntity.targetDiffers(other: StorageEntity): Boolean =
    type != other.type || host?.trim()?.lowercase() != other.host?.trim()?.lowercase() || port != other.port ||
        share?.trim()?.trim('/') != other.share?.trim()?.trim('/') || username?.trim() != other.username?.trim() ||
        domain?.trim()?.lowercase() != other.domain?.trim()?.lowercase()

/** Vrai si le dossier distant ou le dossier local ont changé, ou le chiffrement : l'état de la dernière synchro doit être oublié. */
fun JobEntity.endpointsDiffer(other: JobEntity): Boolean =
    remoteStorageId != other.remoteStorageId || remotePath != other.remotePath ||
        localStorageId != other.localStorageId || localPath != other.localPath || encrypt != other.encrypt

// ---- Exécutions -----------------------------------------------------------------------------------------------------

/** Colonnes (kind, storageId, detail) d'un échec. */
fun RunFailure.toColumns(): Triple<String, Long?, String?> = when (this) {
    is RunFailure.StorageUnreachable -> Triple("StorageUnreachable", storageId, null)
    is RunFailure.AuthRejected -> Triple("AuthRejected", storageId, null)
    is RunFailure.IdentityChanged -> Triple("IdentityChanged", storageId, null)
    is RunFailure.IdentityUnknown -> Triple("IdentityUnknown", storageId, null)
    is RunFailure.CertificateMismatch -> Triple("CertificateMismatch", storageId, names.joinToString(","))
    is RunFailure.FolderMissing -> Triple("FolderMissing", storageId, path)
    is RunFailure.FolderEmptied -> Triple("FolderEmptied", storageId, path)
    is RunFailure.NoSpace -> Triple("NoSpace", storageId, null)
    RunFailure.AllFilesAccessMissing -> Triple("AllFilesAccessMissing", null, null)
    RunFailure.LocalNetworkDenied -> Triple("LocalNetworkDenied", null, null)
    RunFailure.Interrupted -> Triple("Interrupted", null, null)
    is RunFailure.Unexpected -> Triple("Unexpected", null, message)
}

fun runFailureOf(kind: String?, storageId: Long?, detail: String?): RunFailure? {
    val sid = storageId ?: -1L
    return when (kind) {
        null -> null
        "StorageUnreachable" -> RunFailure.StorageUnreachable(sid)
        "AuthRejected" -> RunFailure.AuthRejected(sid)
        "IdentityChanged" -> RunFailure.IdentityChanged(sid)
        "IdentityUnknown" -> RunFailure.IdentityUnknown(sid)
        "CertificateMismatch" ->
            RunFailure.CertificateMismatch(sid, detail.orEmpty().split(',').filter { it.isNotEmpty() })
        "FolderMissing" -> RunFailure.FolderMissing(sid, detail.orEmpty())
        "FolderEmptied" -> RunFailure.FolderEmptied(sid, detail.orEmpty())
        "NoSpace" -> RunFailure.NoSpace(sid)
        "AllFilesAccessMissing" -> RunFailure.AllFilesAccessMissing
        "LocalNetworkDenied" -> RunFailure.LocalNetworkDenied
        "Interrupted" -> RunFailure.Interrupted
        else -> RunFailure.Unexpected(detail ?: kind)
    }
}

fun RunEntity.runState(): RunState = enumOr(state, RunState.Failed)

/** Une exécution interrompue, telle que l'interface la montre en attendant sa reprise. */
fun RunEntity.toSyncRun(paused: Boolean) = SyncRun(
    runId = id,
    jobId = jobId,
    startedAt = startedAt.toLocalDateTime(),
    totalFiles = totalFiles,
    doneFiles = doneFiles,
    sentFiles = sent,
    receivedFiles = received,
    conflicts = conflicts,
    bytesPerSecond = 0,
    sourceFiles = sourceFiles,
    sourceBytes = sourceBytes,
    destinationBytes = destinationBytes,
    paused = paused,
    phase = if (paused) enumOr(phase, SyncPhase.Connecting) else SyncPhase.Connecting,
    deletedFiles = deleted,
    errors = errors,
    totalBytes = totalBytes,
    doneBytes = doneBytes,
    atRest = true,
)

/** Ligne d'historique d'une exécution terminée. */
fun RunEntity.toHistoryEntry(): HistoryEntry {
    val end = endedAt ?: startedAt
    val outcome = when (runState()) {
        RunState.Success, RunState.Partial -> RunOutcome.Success
        RunState.Conflicts -> RunOutcome.Conflicts
        else -> RunOutcome.Failed
    }
    return HistoryEntry(
        runId = id,
        jobId = jobId,
        at = end.toLocalDateTime(),
        duration = Duration.ofMillis((end - startedAt).coerceAtLeast(0)),
        outcome = outcome,
        automatic = enumOr(trigger, RunTrigger.Manual).automatic,
        sent = sent,
        sentBytes = sentBytes,
        received = received,
        receivedBytes = receivedBytes,
        conflicts = conflicts,
        errors = errors,
        unchanged = unchanged,
        failure = runFailureOf(failureKind, failureStorageId, failureDetail),
        retryAt = retryAt?.toLocalDateTime(),
        nextRunAt = nextRunAt?.toLocalDateTime(),
        deleted = deleted,
        moved = moved,
        renamed = renamed,
        mainErrorKind = mainErrorKind?.let { enumOr(it, FileErrorKind.Other) },
    )
}

fun RunItemEntity.toFileError(): FileError =
    FileError(path = path, kind = enumOr(errorKind, FileErrorKind.Other), message = errorMessage)

// ---- Conflits -------------------------------------------------------------------------------------------------------

fun ConflictEntity.toModel(): Conflict = Conflict(
    id = id,
    fileName = path,
    reason = enumOr(reason, ConflictReason.ModifiedBothSides),
    local = srcSize?.let { FileVersion((srcModified ?: 0L).toLocalDateTime(), it) },
    remote = dstSize?.let { FileVersion((dstModified ?: 0L).toLocalDateTime(), it) },
    choice = choice?.let { enumOr<ConflictChoice>(it, ConflictChoice.Both) },
)
