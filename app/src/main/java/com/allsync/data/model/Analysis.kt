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
enum class ConflictChoice {
    /** La version du téléphone (dossier local). */
    Local,

    /** La version du stockage distant. */
    Remote,
    Both,
}

/** Une version d'un fichier d'un côté du job. */
data class FileVersion(val modifiedAt: LocalDateTime, val sizeBytes: Long)

/**
 * Un conflit à trancher. [choice] null tant qu'il n'est pas tranché (« À trancher »). [local] = version du téléphone,
 * [remote] = version du stockage distant (null = absente de ce côté).
 */
data class Conflict(
    val id: Long,
    val fileName: String,
    val reason: ConflictReason,
    val local: FileVersion?,
    val remote: FileVersion?,
    val choice: ConflictChoice? = null,
) {
    val kind: FileKind get() = FileKind.of(fileName)

    /** Garder la version de ce côté-là supprime le fichier en face : il a été supprimé de ce côté. */
    fun deletesWith(choice: ConflictChoice?): Boolean = reason == ConflictReason.DeletedOnOneSide && when (choice) {
        ConflictChoice.Local -> local == null
        ConflictChoice.Remote -> remote == null
        ConflictChoice.Both, null -> false
    }

    /** Le côté le plus récent, null si égalité ou version manquante. */
    val newerSide: Side?
        get() {
            val s = local?.modifiedAt ?: return null
            val d = remote?.modifiedAt ?: return null
            return when {
                s.isAfter(d) -> Side.Local
                d.isAfter(s) -> Side.Remote
                else -> null
            }
        }
}

/** Un fichier que la synchro supprimera : [path] dans le dossier du job, taille null si inconnue. */
data class DeletedFile(val path: String, val sizeBytes: Long?)

/** Résultat d'une analyse (comparaison à blanc) d'un job. */
data class Analysis(
    val jobId: Long,
    val comparedFiles: Int,
    val duration: Duration,
    val toCopy: Int,
    val conflicts: List<Conflict>,
    val ignored: Int,
    val identical: Int,
    /** Fichiers qui seront supprimés sur le stockage distant (Envoi miroir, À double sens). */
    val deletedOnRemote: List<DeletedFile> = emptyList(),
    /** Fichiers qui seront supprimés sur le téléphone (Réception miroir, À double sens). */
    val deletedOnLocal: List<DeletedFile> = emptyList(),
    /**
     * Parmi [toCopy], fichiers déplacés (« Envoyer puis supprimer », « Réception puis suppression ») : copiés, vérifiés,
     * puis supprimés du côté qui envoie. Ces suppressions-là ne sont pas comptées dans [toDelete].
     */
    val toMove: Int = 0,
    /** Fichiers renommés ou déplacés d'un côté, à renommer sur le stockage distant au lieu d'y être recopiés. */
    val toRenameOnRemote: Int = 0,
    /** Comme [toRenameOnRemote], sur le téléphone. */
    val toRenameOnLocal: Int = 0,
    /** Quand elle a été faite, null si inconnu (données fictives). */
    val createdAt: LocalDateTime? = null,
    /**
     * Côtés dont le dossier n'a plus aucun fichier alors que la dernière synchro en avait vu : à dire avant
     * « Synchroniser », qui le confirme (possible même quand [filesToSync] vaut 0 : les deux côtés sont vides).
     */
    val emptiedSides: Set<Side> = emptySet(),
) {
    val toDeleteOnRemote: Int get() = deletedOnRemote.size
    val toDeleteOnLocal: Int get() = deletedOnLocal.size
    val toDelete: Int get() = toDeleteOnRemote + toDeleteOnLocal
    val toRename: Int get() = toRenameOnRemote + toRenameOnLocal

    /** Tout ce qui sera supprimé sur le stockage distant, conflits tranchés pour une version supprimée compris. */
    val allDeletionsOnRemote: Int get() =
        toDeleteOnRemote + conflicts.count { it.deletesOn(Side.Remote) }

    /** Tout ce qui sera supprimé sur le téléphone, conflits tranchés pour une version supprimée compris. */
    val allDeletionsOnLocal: Int get() =
        toDeleteOnLocal + conflicts.count { it.deletesOn(Side.Local) }

    /** Les fichiers comptés par [allDeletionsOnRemote] ou [allDeletionsOnLocal], par chemin. */
    fun allDeletedFiles(side: Side): List<DeletedFile> {
        val planned = if (side == Side.Remote) deletedOnRemote else deletedOnLocal
        val chosen = conflicts.filter { it.deletesOn(side) }.map { c ->
            DeletedFile(c.fileName, (if (side == Side.Remote) c.remote else c.local)?.sizeBytes)
        }
        return (planned + chosen).sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.path })
    }

    /** Tranché pour la version supprimée de l'autre côté : le fichier de [side] part. */
    private fun Conflict.deletesOn(side: Side): Boolean =
        choice == (if (side == Side.Remote) ConflictChoice.Local else ConflictChoice.Remote) && deletesWith(choice)

    /** Fichiers que [choice], appliqué aux conflits encore à trancher, ferait supprimer. */
    fun deletionsIfAll(choice: ConflictChoice): Int = conflicts.count { it.choice == null && it.deletesWith(choice) }

    /** Fichiers que « Synchroniser N fichiers » traitera : à copier, à renommer, à supprimer, conflits tranchés. */
    val filesToSync: Int get() = toCopy + toRename + toDelete + conflicts.count { it.choice != null }
}
