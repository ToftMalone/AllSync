package com.allsync.data.model

import java.time.Duration
import java.time.LocalDateTime

/** Pourquoi deux versions d'un fichier s'opposent. */
enum class ConflictReason {
    /** Modifié des deux côtés depuis la dernière synchro. */
    ModifiedBothSides,

    /** Renommé sur la destination. */
    RenamedOnDestination,

    /** Supprimé d'un côté, modifié de l'autre. */
    DeletedOnOneSide,
}

/** La version à garder d'un fichier en conflit (« Téléphone », « NAS », « Les deux »). */
enum class ConflictChoice { Source, Destination, Both }

/** Une version d'un fichier d'un côté du job. */
data class FileVersion(val modifiedAt: LocalDateTime, val sizeBytes: Long)

/** Un conflit à trancher. [choice] null tant qu'il n'est pas tranché (« À trancher »). */
data class Conflict(
    val id: Long,
    val fileName: String,
    val reason: ConflictReason,
    val source: FileVersion?,
    val destination: FileVersion?,
    val choice: ConflictChoice? = null,
) {
    val kind: FileKind get() = FileKind.of(fileName)

    /** Le côté le plus récent, null si égalité ou version manquante. */
    val newerSide: Side?
        get() {
            val s = source?.modifiedAt ?: return null
            val d = destination?.modifiedAt ?: return null
            return when {
                s.isAfter(d) -> Side.Source
                d.isAfter(s) -> Side.Destination
                else -> null
            }
        }
}

/** Résultat d'une analyse (comparaison à blanc) d'un job. */
data class Analysis(
    val jobId: Long,
    val comparedFiles: Int,
    val duration: Duration,
    val toCopy: Int,
    val conflicts: List<Conflict>,
    val ignored: Int,
    val identical: Int,
    /** Fichiers qui seront supprimés côté destination (Miroir, Bidirectionnel). */
    val toDeleteOnDestination: Int = 0,
    /** Fichiers qui seront supprimés côté source (Bidirectionnel). */
    val toDeleteOnSource: Int = 0,
) {
    val toDelete: Int get() = toDeleteOnDestination + toDeleteOnSource

    /** Fichiers que « Synchroniser N fichiers » traitera : à copier, à supprimer, conflits tranchés. */
    val filesToSync: Int get() = toCopy + toDelete + conflicts.count { it.choice != null }

    val unresolvedConflicts: Int get() = conflicts.count { it.choice == null }
}
