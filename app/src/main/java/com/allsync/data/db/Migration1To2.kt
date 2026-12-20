package com.allsync.data.db

import androidx.room3.migration.Migration
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.execSQL
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.SyncMethod

/**
 * Les jobs de la v0.1 (schéma v1 : `source` / `destination` + `mode` Miroir / Bidirectionnel / Sauvegarde) dans le
 * modèle v2 (dossier distant / dossier local + 7 méthodes). La même règle sert à la migration Room ([Migration1To2])
 * et à l'import d'un ancien export JSON (version 1).
 *
 * | v1 | v2 |
 * |---|---|
 * | Bidirectionnel | À double sens |
 * | Sauvegarde téléphone → distant | Envoyer uniquement |
 * | Sauvegarde distant → téléphone | Réception uniquement |
 * | Miroir téléphone → distant | Envoi miroir |
 * | Miroir distant → téléphone | Réception miroir |
 * | téléphone ↔ téléphone, distant ↔ distant | gardé, désactivé, [JobInvalidReason] (à recréer) |
 *
 * « Échangé » ([Converted.swapped]) : la source v1 était le distant, donc tout ce qui était rangé « côté source »
 * (état de synchro, conflits, politique « … gagne », compteurs envoyés / reçus) passe « côté distant ».
 */
object LegacyJobs {
    data class Converted(
        val method: SyncMethod,
        /** Vrai si la source v1 était le stockage distant : local = ancienne destination, distant = ancienne source. */
        val swapped: Boolean,
        val invalid: JobInvalidReason?,
    )

    fun convert(mode: String, sourceIsPhone: Boolean, destinationIsPhone: Boolean): Converted {
        val invalid = when {
            sourceIsPhone && destinationIsPhone -> JobInvalidReason.BothOnPhone
            !sourceIsPhone && !destinationIsPhone -> JobInvalidReason.BothRemote
            else -> null
        }
        val swapped = invalid == null && !sourceIsPhone
        val method = when (mode) {
            "Bidirectionnel" -> SyncMethod.TwoWay
            "Miroir" -> if (swapped) SyncMethod.ReceiveMirror else SyncMethod.SendMirror
            // « Sauvegarde », et toute valeur inconnue (relue prudemment en Sauvegarde par la v0.1).
            else -> if (swapped) SyncMethod.ReceiveOnly else SyncMethod.SendOnly
        }
        return Converted(method, swapped, invalid)
    }

    /** « La source gagne » / « La destination gagne » de la v1, côté local ou distant selon [swapped]. */
    fun policy(policy: String, swapped: Boolean): String = when (policy) {
        "SourceWins" -> if (swapped) ConflictPolicy.RemoteWins.name else ConflictPolicy.LocalWins.name
        "DestinationWins" -> if (swapped) ConflictPolicy.LocalWins.name else ConflictPolicy.RemoteWins.name
        else -> policy
    }
}

/**
 * Migration Room 1 → 2 (docs/spec/etape2.md §3.8), écrite à la main, sans recréer de table (un `DROP TABLE jobs`
 * viderait en cascade l'état, l'historique et les conflits) :
 *
 * 1. table temporaire `allsync_m12` : pour chaque job, sa méthode, s'il est échangé (source v1 = distant) ou invalide, selon le
 *    type des deux stockages (même règle que [LegacyJobs]) ;
 * 2. `jobs` : colonnes renommées (`source_*` → `local_*`, `destination_*` → `remote_*`, `mode` → `method`), puis
 *    local et distant échangés pour les jobs échangés ; « … gagne » converti ; `invalid_reason` ajoutée, jobs invalides
 *    désactivés ; index renommés ;
 * 3. `job_file_state` et `conflicts` : côtés `src_*` / `dst_*` échangés pour les jobs échangés (en v2, `src` = local,
 *    `dst` = distant), choix `Source` / `Destination` → `Local` / `Remote` ; l'état est gardé tel quel, sans rien
 *    recopier ;
 * 4. `runs` : envoyés / reçus échangés pour les jobs échangés (historique juste) ; les exécutions non finies sont
 *    abandonnées (leur plan suit l'ancien sens) — les fichiers déjà copiés et leur état restent.
 */
object Migration1To2 : Migration(1, 2) {
    override suspend fun migrate(connection: SQLiteConnection) {
        val phone = "'PHONE'"
        connection.execSQL(
            """
            CREATE TEMP TABLE allsync_m12 AS SELECT j.id AS job_id,
              (COALESCE(s.type, '') = $phone) AS src_phone,
              (COALESCE(d.type, '') = $phone) AS dst_phone,
              j.mode AS mode
            FROM jobs j LEFT JOIN storages s ON s.id = j.source_storage_id LEFT JOIN storages d ON d.id = j.destination_storage_id
            """.trimIndent(),
        )
        connection.execSQL("ALTER TABLE allsync_m12 ADD COLUMN swapped INTEGER NOT NULL DEFAULT 0")
        connection.execSQL("ALTER TABLE allsync_m12 ADD COLUMN invalid TEXT")
        connection.execSQL("ALTER TABLE allsync_m12 ADD COLUMN method TEXT")
        connection.execSQL(
            """
            UPDATE allsync_m12 SET
              invalid = CASE WHEN src_phone AND dst_phone THEN '${JobInvalidReason.BothOnPhone.name}'
                             WHEN NOT src_phone AND NOT dst_phone THEN '${JobInvalidReason.BothRemote.name}' END,
              swapped = CASE WHEN NOT src_phone AND dst_phone THEN 1 ELSE 0 END
            """.trimIndent(),
        )
        connection.execSQL(
            """
            UPDATE allsync_m12 SET method = CASE
              WHEN mode = 'Bidirectionnel' THEN '${SyncMethod.TwoWay.name}'
              WHEN mode = 'Miroir' THEN CASE WHEN swapped THEN '${SyncMethod.ReceiveMirror.name}' ELSE '${SyncMethod.SendMirror.name}' END
              ELSE CASE WHEN swapped THEN '${SyncMethod.ReceiveOnly.name}' ELSE '${SyncMethod.SendOnly.name}' END
            END
            """.trimIndent(),
        )

        // jobs
        connection.execSQL("ALTER TABLE jobs RENAME COLUMN source_storage_id TO local_storage_id")
        connection.execSQL("ALTER TABLE jobs RENAME COLUMN source_path TO local_path")
        connection.execSQL("ALTER TABLE jobs RENAME COLUMN destination_storage_id TO remote_storage_id")
        connection.execSQL("ALTER TABLE jobs RENAME COLUMN destination_path TO remote_path")
        connection.execSQL("ALTER TABLE jobs RENAME COLUMN mode TO method")
        connection.execSQL("ALTER TABLE jobs ADD COLUMN invalid_reason TEXT")
        val swappedJobs = "(SELECT job_id FROM allsync_m12 WHERE swapped)"
        // Dans un UPDATE, chaque expression lit les valeurs d'avant : l'échange se fait en une instruction.
        connection.execSQL(
            """
            UPDATE jobs SET local_storage_id = remote_storage_id, remote_storage_id = local_storage_id,
              local_path = remote_path, remote_path = local_path
            WHERE id IN $swappedJobs
            """.trimIndent(),
        )
        connection.execSQL(
            """
            UPDATE jobs SET conflict_policy = CASE
              WHEN conflict_policy = 'SourceWins' THEN
                CASE WHEN id IN $swappedJobs THEN '${ConflictPolicy.RemoteWins.name}' ELSE '${ConflictPolicy.LocalWins.name}' END
              WHEN conflict_policy = 'DestinationWins' THEN
                CASE WHEN id IN $swappedJobs THEN '${ConflictPolicy.LocalWins.name}' ELSE '${ConflictPolicy.RemoteWins.name}' END
              ELSE conflict_policy END
            """.trimIndent(),
        )
        connection.execSQL("UPDATE jobs SET method = (SELECT method FROM allsync_m12 WHERE allsync_m12.job_id = jobs.id)")
        connection.execSQL(
            """
            UPDATE jobs SET invalid_reason = (SELECT invalid FROM allsync_m12 WHERE allsync_m12.job_id = jobs.id), enabled = 0,
              next_run_at = NULL
            WHERE id IN (SELECT job_id FROM allsync_m12 WHERE invalid IS NOT NULL)
            """.trimIndent(),
        )
        connection.execSQL("DROP INDEX IF EXISTS index_jobs_source_storage_id")
        connection.execSQL("DROP INDEX IF EXISTS index_jobs_destination_storage_id")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_remote_storage_id` ON `jobs` (`remote_storage_id`)")
        connection.execSQL("CREATE INDEX IF NOT EXISTS `index_jobs_local_storage_id` ON `jobs` (`local_storage_id`)")

        // job_file_state : src = local, dst = distant.
        connection.execSQL(
            """
            UPDATE job_file_state SET
              src_size = dst_size, dst_size = src_size,
              src_modified = dst_modified, dst_modified = src_modified,
              src_hash = dst_hash, dst_hash = src_hash,
              src_etag = dst_etag, dst_etag = src_etag
            WHERE job_id IN $swappedJobs
            """.trimIndent(),
        )

        // conflicts
        connection.execSQL(
            """
            UPDATE conflicts SET
              src_size = dst_size, dst_size = src_size,
              src_modified = dst_modified, dst_modified = src_modified
            WHERE job_id IN $swappedJobs
            """.trimIndent(),
        )
        connection.execSQL(
            """
            UPDATE conflicts SET choice = CASE
              WHEN choice = 'Source' THEN CASE WHEN job_id IN $swappedJobs THEN 'Remote' ELSE 'Local' END
              WHEN choice = 'Destination' THEN CASE WHEN job_id IN $swappedJobs THEN 'Local' ELSE 'Remote' END
              ELSE choice END
            """.trimIndent(),
        )

        // runs : nouveau compteur des fichiers déplacés (« … puis supprimer »), 0 pour l'historique v0.1.
        connection.execSQL("ALTER TABLE runs ADD COLUMN moved INTEGER NOT NULL DEFAULT 0")
        // runs : historique des jobs échangés (envoyé = du téléphone vers le distant).
        connection.execSQL(
            """
            UPDATE runs SET sent = received, received = sent, sent_bytes = received_bytes, received_bytes = sent_bytes,
              source_bytes = destination_bytes, destination_bytes = source_bytes
            WHERE job_id IN $swappedJobs
            """.trimIndent(),
        )
        // Exécutions non finies : leur plan (run_items) suit l'ancien sens, on ne les reprend pas.
        val unfinished = "(SELECT id FROM runs WHERE state IN ('Running', 'Paused', 'Interrupted'))"
        connection.execSQL("DELETE FROM run_items WHERE status != 'Failed' AND run_id IN $unfinished")
        connection.execSQL(
            """
            UPDATE runs SET state = 'Cancelled', ended_at = COALESCE(ended_at, started_at), failure_detail = NULL
            WHERE id IN $unfinished
            """.trimIndent(),
        )
        connection.execSQL("DROP TABLE allsync_m12")
    }
}
