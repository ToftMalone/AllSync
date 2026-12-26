package com.allsync.data.db

import androidx.room3.ColumnInfo
import androidx.room3.Entity
import androidx.room3.ForeignKey
import androidx.room3.Index
import androidx.room3.PrimaryKey

/*
 * Schéma Room v2 d'AllSync (docs/spec/etape2.md §3). Conventions :
 * - dates en millisecondes epoch UTC (Long), converties en LocalDateTime par les mappers (Mappers.kt) ;
 * - énumérations en TEXT (nom de la constante Kotlin), relues avec un repli sûr si une valeur est inconnue ;
 * - chemins de stockage absolus (`/DCIM`) dans storages/jobs, chemins RELATIFS à la racine du job (`2026/IMG_1.jpg`,
 *   sans `/` initial) dans job_file_state, run_items et conflicts.
 * Toute modification = nouvelle version + Migration écrite à la main + schéma exporté dans app/schemas.
 */

/**
 * [JobEntity.lastSuccessAt] d'un job passé à une autre méthode qui supprime : tout ce qu'un côté n'a plus (jamais reporté,
 * ou déplacé par « … puis supprimer ») serait supprimé en face d'un coup. Tant que cette valeur reste, le moteur s'arrête à la
 * moindre suppression et l'Analyse la montre. Pas null : le job n'est pas à son premier passage.
 */
const val DELETIONS_TO_REVIEW = 0L

/**
 * [JobEntity.lastSuccessAt] tant que la synchro confirmée depuis l'Analyse n'est pas finie : coupée, elle finit sans
 * redemander les suppressions que `ConfirmedDeletions` a gardées, et celles-là seulement ; arrêtée par l'utilisateur, même après une reprise, elle redevient [DELETIONS_TO_REVIEW].
 */
const val DELETIONS_APPROVED = 1L

/** Un stockage (téléphone ou serveur). Aucun secret ici : ils sont dans le coffre (secrets/). */
@Entity(tableName = "storages")
data class StorageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    /** [com.allsync.data.model.StorageType]. */
    val type: String,
    val name: String,
    val host: String? = null,
    val port: Int? = null,
    val username: String? = null,
    /** Partage SMB, ou chemin de base WebDAV (`/remote.php/dav/files/thomas`). */
    val share: String? = null,
    val domain: String? = null,
    /** FTPS / HTTPS. */
    val secure: Boolean = false,
    @ColumnInfo(name = "implicit_tls") val implicitTls: Boolean = false,
    @ColumnInfo(name = "passive_mode") val passiveMode: Boolean = true,
    /** [com.allsync.data.model.StorageAuth]. */
    val auth: String,
    @ColumnInfo(name = "pinned_fingerprint") val pinnedFingerprint: String? = null,
    @ColumnInfo(name = "free_bytes") val freeBytes: Long? = null,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long? = null,
    /** [com.allsync.data.model.StorageStatus]. */
    val status: String = "Unknown",
    /** Dernière réponse réussie. */
    @ColumnInfo(name = "last_seen_at") val lastSeenAt: Long? = null,
    /** Dernier test (réussi ou non). */
    @ColumnInfo(name = "last_check_at") val lastCheckAt: Long? = null,
    @ColumnInfo(name = "offline_since") val offlineSince: Long? = null,
    /** Nom simple du dernier [com.allsync.storage.StorageError] de connexion, pour le détail. */
    @ColumnInfo(name = "last_error") val lastError: String? = null,
    @ColumnInfo(name = "alert_ignored_at") val alertIgnoredAt: Long? = null,
    val position: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long = 0,
)

/**
 * Un job : un dossier distant ([remoteStorageId], [remotePath]) et un dossier local sur le téléphone ([localStorageId],
 * [localPath]). Les stockages utilisés ne peuvent pas être supprimés (RESTRICT, Q57). v2 : remplace source/destination
 * et `mode` (migration 1 → 2, [Migration1To2]).
 */
@Entity(
    tableName = "jobs",
    foreignKeys = [
        ForeignKey(StorageEntity::class, ["id"], ["remote_storage_id"], onDelete = ForeignKey.RESTRICT),
        ForeignKey(StorageEntity::class, ["id"], ["local_storage_id"], onDelete = ForeignKey.RESTRICT),
    ],
    indices = [Index("remote_storage_id"), Index("local_storage_id")],
)
data class JobEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    @ColumnInfo(name = "remote_storage_id") val remoteStorageId: Long,
    @ColumnInfo(name = "remote_path") val remotePath: String,
    @ColumnInfo(name = "local_storage_id") val localStorageId: Long,
    @ColumnInfo(name = "local_path") val localPath: String,
    /** [com.allsync.data.model.SyncMethod]. */
    val method: String,
    val enabled: Boolean = true,
    val scheduled: Boolean = true,
    @ColumnInfo(name = "interval_minutes") val intervalMinutes: Long = 60,
    /** Heure fixe de chaque jour, en minutes depuis minuit (heure du téléphone) ; null = tous les [intervalMinutes]. */
    @ColumnInfo(name = "daily_at") val dailyAt: Int? = null,
    @ColumnInfo(name = "wifi_only") val wifiOnly: Boolean = true,
    @ColumnInfo(name = "charging_only") val chargingOnly: Boolean = false,
    @ColumnInfo(name = "on_new_file") val onNewFile: Boolean = false,
    /** Motifs glob, un par ligne. */
    @ColumnInfo(name = "include_globs") val includeGlobs: String = "",
    @ColumnInfo(name = "exclude_globs") val excludeGlobs: String = "",
    /** [com.allsync.data.model.ConflictPolicy]. */
    @ColumnInfo(name = "conflict_policy") val conflictPolicy: String = "Ask",
    @ColumnInfo(name = "keep_versions") val keepVersions: Int = 5,
    @ColumnInfo(name = "compare_by_hash") val compareByHash: Boolean = false,
    /** Fichiers chiffrés sur le stockage distant ; le mot de passe est dans le coffre, jamais ici. */
    @ColumnInfo(name = "encrypt", defaultValue = "0") val encrypt: Boolean = false,
    /** [com.allsync.data.model.NotifyWhen]. */
    @ColumnInfo(name = "notify_when") val notifyWhen: String = "OnError",
    val position: Int = 0,
    @ColumnInfo(name = "created_at") val createdAt: Long = 0,
    /** Dernière exécution terminée (ligne d'historique), null si jamais lancé. */
    @ColumnInfo(name = "last_run_id") val lastRunId: Long? = null,
    @ColumnInfo(name = "last_run_at") val lastRunAt: Long? = null,
    /**
     * Fin de la dernière synchro allée au bout, null si aucune depuis la création du job ou le changement d'un de ses
     * dossiers (premier passage : le dossier qui reçoit peut être créé), ou [DELETIONS_TO_REVIEW], [DELETIONS_APPROVED].
     */
    @ColumnInfo(name = "last_success_at") val lastSuccessAt: Long? = null,
    /** Prochaine synchro planifiée, calculée par le planificateur. */
    @ColumnInfo(name = "next_run_at") val nextRunAt: Long? = null,
    /** [com.allsync.data.model.JobInvalidReason] : job v0.1 à recréer (désactivé, ne tourne plus), sinon null. */
    @ColumnInfo(name = "invalid_reason") val invalidReason: String? = null,
)

/**
 * L'état de la dernière synchro réussie d'un fichier ou dossier d'un job : la base de la comparaison à trois points
 * (avant / source / destination) du moteur. Une ligne par chemin relatif, écrite seulement quand les deux côtés sont
 * identiques après la synchro de CE chemin.
 *
 * @property key clé de comparaison ([com.allsync.storage.StoragePaths.matchKey] : NFC, minuscules si un côté est
 *   insensible à la casse).
 * @property path chemin relatif tel qu'écrit côté local (casse d'origine).
 *
 * Les colonnes `src_*` décrivent le dossier LOCAL (téléphone) et `dst_*` le dossier DISTANT, quelle que soit la méthode
 * (v2 ; en v1 elles suivaient la source et la destination du job, la migration 1 → 2 les a réordonnées).
 */
@Entity(
    tableName = "job_file_state",
    primaryKeys = ["job_id", "key"],
    foreignKeys = [ForeignKey(JobEntity::class, ["id"], ["job_id"], onDelete = ForeignKey.CASCADE)],
)
data class FileStateEntity(
    @ColumnInfo(name = "job_id") val jobId: Long,
    val key: String,
    val path: String,
    @ColumnInfo(name = "is_directory") val isDirectory: Boolean,
    @ColumnInfo(name = "src_size") val srcSize: Long,
    @ColumnInfo(name = "src_modified") val srcModified: Long?,
    @ColumnInfo(name = "src_hash") val srcHash: String? = null,
    @ColumnInfo(name = "src_etag") val srcEtag: String? = null,
    @ColumnInfo(name = "dst_size") val dstSize: Long,
    @ColumnInfo(name = "dst_modified") val dstModified: Long?,
    @ColumnInfo(name = "dst_hash") val dstHash: String? = null,
    @ColumnInfo(name = "dst_etag") val dstEtag: String? = null,
    @ColumnInfo(name = "synced_at") val syncedAt: Long,
)

/**
 * Une exécution (synchro) d'un job : ligne d'historique une fois terminée, point de reprise tant qu'elle est
 * RUNNING/PAUSED/INTERRUPTED.
 */
@Entity(
    tableName = "runs",
    foreignKeys = [ForeignKey(JobEntity::class, ["id"], ["job_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("job_id"), Index("ended_at"), Index("state")],
)
data class RunEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "job_id") val jobId: Long,
    /** [com.allsync.data.model.RunTrigger]. */
    val trigger: String,
    /** [com.allsync.sync.RunState]. */
    val state: String,
    /** [com.allsync.sync.SyncPhase] atteinte (reprise : on recommence la phase). */
    val phase: String = "Connecting",
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "ended_at") val endedAt: Long? = null,
    @ColumnInfo(name = "total_files") val totalFiles: Int = 0,
    @ColumnInfo(name = "done_files") val doneFiles: Int = 0,
    @ColumnInfo(name = "total_bytes") val totalBytes: Long = 0,
    @ColumnInfo(name = "done_bytes") val doneBytes: Long = 0,
    val sent: Int = 0,
    @ColumnInfo(name = "sent_bytes") val sentBytes: Long = 0,
    val received: Int = 0,
    @ColumnInfo(name = "received_bytes") val receivedBytes: Long = 0,
    val deleted: Int = 0,
    /** Fichiers déplacés (« … puis supprimer ») : copie vérifiée puis suppression du côté qui envoie, copie déjà faite comprise. */
    @ColumnInfo(defaultValue = "0") val moved: Int = 0,
    /** Fichiers renommés ou déplacés sur place au lieu d'être recopiés. */
    @ColumnInfo(defaultValue = "0") val renamed: Int = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val unchanged: Int = 0,
    val ignored: Int = 0,
    @ColumnInfo(name = "source_files") val sourceFiles: Int = 0,
    @ColumnInfo(name = "source_bytes") val sourceBytes: Long = 0,
    @ColumnInfo(name = "destination_bytes") val destinationBytes: Long = 0,
    /** Nom de la classe de [com.allsync.data.model.RunFailure] (`StorageUnreachable`…), null si pas d'échec. */
    @ColumnInfo(name = "failure_kind") val failureKind: String? = null,
    @ColumnInfo(name = "failure_storage_id") val failureStorageId: Long? = null,
    /** Chemin (FolderMissing) ou message technique (Unexpected). */
    @ColumnInfo(name = "failure_detail") val failureDetail: String? = null,
    /** [com.allsync.data.model.FileErrorKind] la plus fréquente parmi les erreurs de fichier. */
    @ColumnInfo(name = "main_error_kind") val mainErrorKind: String? = null,
    @ColumnInfo(name = "retry_at") val retryAt: Long? = null,
    @ColumnInfo(name = "next_run_at") val nextRunAt: Long? = null,
    /** Exécution interrompue que celle-ci reprend (même plan, mêmes run_items), sinon null. */
    @ColumnInfo(name = "resume_of") val resumeOf: Long? = null,
)

/**
 * Une action du plan d'une exécution : le point de reprise fichier par fichier. Le plan entier est écrit (PENDING)
 * avant le premier transfert ; chaque action passe à DONE/FAILED/SKIPPED dès qu'elle est finie.
 *
 * @property seq ordre d'exécution dans le plan.
 * @property tempPath fichier `…allsync-part` en cours d'écriture côté cible (reprise d'un envoi partiel).
 * @property bytesDone octets déjà écrits dans [tempPath].
 */
@Entity(
    tableName = "run_items",
    foreignKeys = [ForeignKey(RunEntity::class, ["id"], ["run_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("run_id", "seq"), Index("run_id", "status")],
)
data class RunItemEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "run_id") val runId: Long,
    val seq: Int,
    val path: String,
    /** [com.allsync.sync.ActionType]. */
    val action: String,
    /** [com.allsync.sync.ItemStatus]. */
    val status: String = "Pending",
    val size: Long = 0,
    @ColumnInfo(name = "bytes_done") val bytesDone: Long = 0,
    @ColumnInfo(name = "temp_path") val tempPath: String? = null,
    /** Date du fichier source au moment du plan : s'il a changé depuis, l'action est replanifiée. */
    @ColumnInfo(name = "expected_modified") val expectedModified: Long? = null,
    /** [com.allsync.data.model.FileErrorKind]. */
    @ColumnInfo(name = "error_kind") val errorKind: String? = null,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "updated_at") val updatedAt: Long = 0,
)

/**
 * Un conflit en attente de décision (ou décidé, en attente de la prochaine synchro). `src_*` = version locale
 * (téléphone), `dst_*` = version distante ; [choice] vaut `Local`, `Remote` ou `Both`.
 */
@Entity(
    tableName = "conflicts",
    foreignKeys = [ForeignKey(JobEntity::class, ["id"], ["job_id"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["job_id", "key"], unique = true)],
)
data class ConflictEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "job_id") val jobId: Long,
    val key: String,
    val path: String,
    /** [com.allsync.data.model.ConflictReason]. */
    val reason: String,
    @ColumnInfo(name = "src_size") val srcSize: Long? = null,
    @ColumnInfo(name = "src_modified") val srcModified: Long? = null,
    @ColumnInfo(name = "dst_size") val dstSize: Long? = null,
    @ColumnInfo(name = "dst_modified") val dstModified: Long? = null,
    /** [com.allsync.data.model.ConflictChoice] (`Local`, `Remote`, `Both`), null = « À trancher ». */
    val choice: String? = null,
    @ColumnInfo(name = "detected_at") val detectedAt: Long,
    @ColumnInfo(name = "run_id") val runId: Long? = null,
)
