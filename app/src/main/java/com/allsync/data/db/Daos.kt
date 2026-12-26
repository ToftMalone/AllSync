package com.allsync.data.db

import androidx.room3.ColumnInfo
import androidx.room3.Dao
import androidx.room3.Insert
import androidx.room3.Query
import androidx.room3.Upsert
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/*
 * DAO d'AllSync (docs/spec/etape2.md §3). Ownership : StorageDao/JobDao → dépôt (RealRepository) ; FileStateDao,
 * RunDao, ConflictDao → moteur en écriture, dépôt en lecture. Ajouter une requête est permis (sans changer le
 * schéma) ; en changer une existante demande l'accord des autres lots.
 */

/** Valeur de `storages.last_error` d'un stockage joint sans chiffrement alors qu'il aurait pu l'être (SMB). */
const val UNENCRYPTED_MARK = "Unencrypted"

@Dao
interface StorageDao {
    @Query("SELECT * FROM storages ORDER BY position, id")
    fun observeAll(): Flow<List<StorageEntity>>

    @Query("SELECT * FROM storages ORDER BY position, id")
    suspend fun all(): List<StorageEntity>

    @Query("SELECT * FROM storages WHERE id = :id")
    suspend fun get(id: Long): StorageEntity?

    @Insert
    suspend fun insert(storage: StorageEntity): Long

    @Upsert
    suspend fun upsert(storage: StorageEntity): Long

    @Query("DELETE FROM storages WHERE id = :id")
    suspend fun delete(id: Long): Int

    @Query("SELECT COUNT(*) FROM jobs WHERE remote_storage_id = :id OR local_storage_id = :id")
    suspend fun jobCount(id: Long): Int

    /** Le stockage a répondu : en ligne, espace mis à jour s'il est connu, alerte « ignorée » oubliée. */
    @Query(
        """UPDATE storages SET status = 'Online', last_seen_at = :at, last_check_at = :at, offline_since = NULL,
           last_error = NULL, alert_ignored_at = NULL,
           free_bytes = COALESCE(:freeBytes, free_bytes), total_bytes = COALESCE(:totalBytes, total_bytes)
           WHERE id = :id""",
    )
    suspend fun markOnline(id: Long, at: Long, freeBytes: Long?, totalBytes: Long?)

    /** Après [markOnline] : la connexion a dû se faire sans chiffrement (SMB), montré dans le détail du stockage. */
    @Query("UPDATE storages SET last_error = '$UNENCRYPTED_MARK' WHERE id = :id")
    suspend fun markUnencrypted(id: Long)

    /** Le stockage n'a pas répondu ([status] = Offline) ou a refusé les identifiants ([status] = AuthError). */
    @Query(
        """UPDATE storages SET status = :status, last_check_at = :at, last_error = :error,
           offline_since = COALESCE(offline_since, :at) WHERE id = :id""",
    )
    suspend fun markFailed(id: Long, at: Long, status: String, error: String?)

    /**
     * [markFailed] pour une vérification commencée à [startedAt], à côté des synchros : sans effet si le stockage a
     * répondu à quelqu'un d'autre depuis (un essai peut mettre plus d'une minute à échouer).
     */
    @Query(
        """UPDATE storages SET status = :status, last_check_at = :at, last_error = :error,
           offline_since = COALESCE(offline_since, :at)
           WHERE id = :id AND COALESCE(last_seen_at, 0) NOT BETWEEN :startedAt + 1 AND :at""",
    )
    suspend fun markCheckFailed(id: Long, startedAt: Long, at: Long, status: String, error: String?)

    @Query("UPDATE storages SET alert_ignored_at = :at WHERE id = :id")
    suspend fun setAlertIgnored(id: Long, at: Long?)

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM storages")
    suspend fun nextPosition(): Int
}

@Dao
interface JobDao {
    @Query("SELECT * FROM jobs ORDER BY position, id")
    fun observeAll(): Flow<List<JobEntity>>

    @Query("SELECT * FROM jobs ORDER BY position, id")
    suspend fun all(): List<JobEntity>

    @Query("SELECT * FROM jobs WHERE id = :id")
    suspend fun get(id: Long): JobEntity?

    @Insert
    suspend fun insert(job: JobEntity): Long

    @Upsert
    suspend fun upsert(job: JobEntity): Long

    @Query("DELETE FROM jobs WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("UPDATE jobs SET enabled = :enabled WHERE id = :id")
    suspend fun setEnabled(id: Long, enabled: Boolean)

    /** Fin d'une exécution (écrit par le moteur). [successAt] null = échec, garde la dernière réussite. */
    @Query(
        """UPDATE jobs SET last_run_id = :runId, last_run_at = :at,
           last_success_at = COALESCE(:successAt, last_success_at) WHERE id = :id""",
    )
    suspend fun setLastRun(id: Long, runId: Long, at: Long, successAt: Long?)

    /** Réglages changés (null = de nouveau un premier passage), ou suppressions à montrer confirmées ou arrêtées. */
    @Query("UPDATE jobs SET last_success_at = :at WHERE id = :id")
    suspend fun setLastSuccessAt(id: Long, at: Long?)

    /** Écrit par le planificateur. */
    @Query("UPDATE jobs SET next_run_at = :at WHERE id = :id")
    suspend fun setNextRunAt(id: Long, at: Long?)

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM jobs")
    suspend fun nextPosition(): Int
}

@Dao
interface FileStateDao {
    @Query("SELECT * FROM job_file_state WHERE job_id = :jobId")
    suspend fun forJob(jobId: Long): List<FileStateEntity>

    @Query("SELECT * FROM job_file_state WHERE job_id = :jobId AND key = :key")
    suspend fun get(jobId: Long, key: String): FileStateEntity?

    @Upsert
    suspend fun upsert(state: FileStateEntity)

    @Upsert
    suspend fun upsertAll(states: List<FileStateEntity>)

    @Query("DELETE FROM job_file_state WHERE job_id = :jobId AND key = :key")
    suspend fun delete(jobId: Long, key: String)

    /** Oublie un dossier et tout ce qu'il contient ([prefix] = clé du dossier suivie de `/`). */
    @Query("DELETE FROM job_file_state WHERE job_id = :jobId AND (key = :key OR key LIKE :prefix || '%' ESCAPE '\\')")
    suspend fun deleteTree(jobId: Long, key: String, prefix: String)

    /** Dossier distant ou local du job changé : l'ancien état ne veut plus rien dire. */
    @Query("DELETE FROM job_file_state WHERE job_id = :jobId")
    suspend fun clear(jobId: Long)
}

/** Résumé des exécutions terminées, bien moins cher à relire que leurs lignes ([RunDao.observeHistory]). */
data class HistoryMark(
    val count: Int,
    @ColumnInfo(name = "last_ended_at") val lastEndedAt: Long?,
    val ids: Double,
    val retries: Double,
)

/** Exécutions (historique et reprise) et leurs actions (`run_items`). */
@Dao
interface RunDao {
    @Insert
    suspend fun insert(run: RunEntity): Long

    @Upsert
    suspend fun upsert(run: RunEntity)

    @Query("SELECT * FROM runs WHERE id = :id")
    suspend fun get(id: Long): RunEntity?

    /** Une exécution du job a pu écrire : toutes, sauf les échecs qui n'ont fini aucun fichier. */
    @Query("SELECT EXISTS(SELECT 1 FROM runs WHERE job_id = :jobId AND (state != 'Failed' OR done_files > 0))")
    suspend fun mayHaveWritten(jobId: Long): Boolean

    /** La dernière exécution commencée du job, quel que soit son état. */
    @Query("SELECT MAX(id) FROM runs WHERE job_id = :jobId")
    suspend fun lastStarted(jobId: Long): Long?

    /** Fin de la dernière exécution du job réussie sans erreur ni conflit. */
    @Query("SELECT MAX(ended_at) FROM runs WHERE job_id = :jobId AND state = 'Success'")
    suspend fun lastSuccessAt(jobId: Long): Long?

    /** Historique : exécutions terminées (ni en cours, ni interrompues, ni annulées), la plus récente en premier. */
    @Query(
        """SELECT * FROM runs WHERE state IN ('Success', 'Partial', 'Conflicts', 'Failed')
           ORDER BY ended_at DESC, id DESC LIMIT :limit""",
    )
    suspend fun history(limit: Int): List<RunEntity>

    /**
     * [history], relue seulement quand [observeHistoryMark] change : une synchro réécrit sa ligne à chaque fichier, et
     * relire 2 000 lignes chaque fois occupait le processeur du début à la fin pour un résultat identique.
     */
    fun observeHistory(limit: Int = 2_000): Flow<List<RunEntity>> =
        observeHistoryMark().distinctUntilChanged().map { history(limit) }

    /** Change dès qu'une exécution terminée arrive, disparaît ou reçoit un nouvel essai ([setRetryAt]). */
    @Query(
        """SELECT COUNT(*) AS count, MAX(ended_at) AS last_ended_at, TOTAL(id) AS ids, TOTAL(retry_at) AS retries
           FROM runs WHERE state IN ('Success', 'Partial', 'Conflicts', 'Failed')""",
    )
    fun observeHistoryMark(): Flow<HistoryMark>

    /** La dernière exécution terminée de chaque job, même sortie de [observeHistory] (plafonné) ; absente si purgée. */
    @Query("SELECT runs.* FROM runs INNER JOIN jobs ON jobs.last_run_id = runs.id")
    fun observeLastRuns(): Flow<List<RunEntity>>

    @Query(
        """SELECT COUNT(*) FROM runs WHERE state IN ('Success', 'Partial', 'Conflicts', 'Failed')
           AND ended_at >= :since""",
    )
    fun observeCountSince(since: Long): Flow<Int>

    /** Exécutions à reprendre : interrompues, ou restées « en cours » après la mort du processus. */
    @Query("SELECT * FROM runs WHERE state IN ('Running', 'Paused', 'Interrupted') ORDER BY started_at")
    suspend fun unfinished(): List<RunEntity>

    /** [unfinished], observées : l'avancement montré d'une synchro en pause que le système a arrêtée. */
    @Query("SELECT * FROM runs WHERE state IN ('Running', 'Paused', 'Interrupted') ORDER BY started_at")
    fun observeUnfinished(): Flow<List<RunEntity>>

    @Query("SELECT * FROM runs WHERE job_id = :jobId AND state IN ('Running', 'Paused', 'Interrupted') ORDER BY started_at DESC LIMIT 1")
    suspend fun unfinishedForJob(jobId: Long): RunEntity?

    @Query("UPDATE runs SET state = :state WHERE id = :id")
    suspend fun setState(id: Long, state: String)

    /** Nouvel essai automatique prévu après un échec passager (écrit par `SyncWorker`). */
    @Query("UPDATE runs SET retry_at = :at WHERE id = :id")
    suspend fun setRetryAt(id: Long, at: Long?)

    /** Conservation de l'historique (90 jours, Q37). */
    @Query("DELETE FROM runs WHERE ended_at IS NOT NULL AND ended_at < :before")
    suspend fun deleteEndedBefore(before: Long): Int

    // ---- run_items (plan et point de reprise) ----

    @Insert
    suspend fun insertItems(items: List<RunItemEntity>)

    /** Une action de plus pendant l'exécution (renommage impossible, fait autrement) ; renvoie son id. */
    @Insert
    suspend fun insertItem(item: RunItemEntity): Long

    @Query("SELECT * FROM run_items WHERE run_id = :runId ORDER BY seq")
    suspend fun items(runId: Long): List<RunItemEntity>

    @Query("SELECT * FROM run_items WHERE run_id = :runId AND status = 'Failed' ORDER BY seq")
    suspend fun failedItems(runId: Long): List<RunItemEntity>

    @Query(
        """UPDATE run_items SET status = :status, bytes_done = :bytesDone, temp_path = :tempPath,
           error_kind = :errorKind, error_message = :errorMessage, updated_at = :at WHERE id = :id""",
    )
    suspend fun updateItem(
        id: Long,
        status: String,
        bytesDone: Long,
        tempPath: String?,
        errorKind: String?,
        errorMessage: String?,
        at: Long,
    )

    /** Reprise : l'ancien plan est remplacé par celui de la nouvelle comparaison. */
    @Query("DELETE FROM run_items WHERE run_id = :runId")
    suspend fun deleteItems(runId: Long)

    /** Une fois l'exécution terminée, seules les erreurs restent utiles (« fichiers non copiés »). */
    @Query("DELETE FROM run_items WHERE run_id = :runId AND status != 'Failed'")
    suspend fun pruneItems(runId: Long)
}

@Dao
interface ConflictDao {
    @Query("SELECT * FROM conflicts ORDER BY job_id, path")
    fun observeAll(): Flow<List<ConflictEntity>>

    @Query("SELECT * FROM conflicts WHERE job_id = :jobId ORDER BY path")
    suspend fun forJob(jobId: Long): List<ConflictEntity>

    @Query("SELECT * FROM conflicts WHERE job_id = :jobId AND key = :key")
    suspend fun get(jobId: Long, key: String): ConflictEntity?

    @Upsert
    suspend fun upsert(conflict: ConflictEntity): Long

    @Query("UPDATE conflicts SET choice = :choice WHERE id = :id")
    suspend fun setChoice(id: Long, choice: String?)

    /** « Règle pour tous » : [choice] à tous les conflits du job encore à trancher, d'un seul coup. */
    @Query("UPDATE conflicts SET choice = :choice WHERE job_id = :jobId AND choice IS NULL")
    suspend fun setChoiceForPending(jobId: Long, choice: String)

    @Query("DELETE FROM conflicts WHERE id = :id")
    suspend fun delete(id: Long)

    @Query("DELETE FROM conflicts WHERE job_id = :jobId AND key = :key")
    suspend fun deleteByKey(jobId: Long, key: String)

    @Query("DELETE FROM conflicts WHERE job_id = :jobId")
    suspend fun clear(jobId: Long)
}
