package com.allsync.data.model

import com.allsync.sync.ActionType
import com.allsync.sync.Decisions
import com.allsync.sync.Newer
import com.allsync.sync.Situation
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
    /** Un fichier d'un côté, un dossier de l'autre : aucun choix ne peut s'appliquer, le conflit reste « À trancher ». */
    val fileAgainstFolder: Boolean = false,
) {
    /** Tranché, et le moteur sait appliquer ce choix. */
    val settled: Boolean get() = choice != null && !fileAgainstFolder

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

/** Ce que devient la version déjà présente du côté qui reçoit un fichier. */
enum class TransferKind {
    /** Le fichier n'y est pas. */
    New,

    /** Elle est remplacée. */
    Replaces,

    /** « Les deux » : elle est gardée sous un autre nom. */
    KeepsBoth,
}

/** Un fichier que la synchro copiera : [path] dans le dossier du job, taille null si inconnue. */
data class TransferFile(val path: String, val sizeBytes: Long?, val kind: TransferKind = TransferKind.New)

/** Pourquoi la synchro supprimera un fichier. */
enum class DeletionCause {
    /** Il n'est plus de l'autre côté (miroir, double sens), ou un conflit est tranché ainsi. */
    Gone,

    /** « … puis supprimer » : une fois sa copie faite et vérifiée. */
    AfterCopy,

    /** « … puis supprimer », la copie est déjà en face : il ne reste qu'à la vérifier. */
    AlreadyCopied,
}

/** Un fichier que la synchro supprimera : [path] dans le dossier du job, taille null si inconnue. */
data class DeletedFile(val path: String, val sizeBytes: Long?, val cause: DeletionCause = DeletionCause.Gone)

/** Un fichier renommé (ou déplacé) d'un côté, à renommer de l'autre de [oldPath] en [newPath]. */
data class RenamedFile(val oldPath: String, val newPath: String)

/**
 * Un élément que la synchro laisse de côté : exclu par les filtres du job (un dossier exclu compte pour un, avec tout ce
 * qu'il contient), ou [unreadable] : illisible, ou lien non suivi, d'un des deux côtés.
 */
data class IgnoredFile(val path: String, val isDirectory: Boolean, val sizeBytes: Long?, val unreadable: Boolean = false)

/** Tout ce que la synchro copiera et supprimera, fichier par fichier, trié par chemin. */
data class SyncEffects(
    val sends: List<TransferFile> = emptyList(),
    val receives: List<TransferFile> = emptyList(),
    val deletedOnRemote: List<DeletedFile> = emptyList(),
    val deletedOnLocal: List<DeletedFile> = emptyList(),
) {
    fun transfers(to: Side): List<TransferFile> = if (to == Side.Remote) sends else receives
    fun deletions(on: Side): List<DeletedFile> = if (on == Side.Remote) deletedOnRemote else deletedOnLocal
}

/** Construit un [SyncEffects] action par action. */
class SyncEffectsBuilder(private val method: SyncMethod) {
    private val transfers = mapOf(Side.Remote to ArrayList<TransferFile>(), Side.Local to ArrayList())
    private val deletions = mapOf(Side.Remote to ArrayList<DeletedFile>(), Side.Local to ArrayList())

    /**
     * Ce que fait l'action [type] du fichier [path], présent ou non sur le téléphone ([onLocal], de taille [localSize]) et
     * sur le stockage distant. Faux si elle ne copie et ne supprime rien.
     */
    fun add(
        type: ActionType,
        path: String,
        onLocal: Boolean,
        localSize: Long?,
        onRemote: Boolean,
        remoteSize: Long?,
        alreadyCopied: Boolean = false,
    ): Boolean {
        fun copy(to: Side, keepBoth: Boolean = false) {
            val replaced = if (to == Side.Remote) onRemote else onLocal
            val kind = if (keepBoth) TransferKind.KeepsBoth else if (replaced) TransferKind.Replaces else TransferKind.New
            transfers.getValue(to) += TransferFile(path, if (to == Side.Remote) localSize else remoteSize, kind)
        }
        fun delete(on: Side, cause: DeletionCause = DeletionCause.Gone) {
            deletions.getValue(on) += DeletedFile(path, if (on == Side.Remote) remoteSize else localSize, cause)
        }
        fun move(to: Side) {
            if (!alreadyCopied) copy(to)
            delete(to.other, if (alreadyCopied) DeletionCause.AlreadyCopied else DeletionCause.AfterCopy)
        }
        when (type) {
            ActionType.CopyToDestination -> copy(Side.Remote)
            ActionType.CopyToSource -> copy(Side.Local)
            ActionType.MoveToDestination -> move(Side.Remote)
            ActionType.MoveToSource -> move(Side.Local)
            ActionType.DeleteOnDestination -> delete(Side.Remote)
            ActionType.DeleteOnSource -> delete(Side.Local)
            // La version du côté qui reçoit change de nom ; à double sens, elle est aussi copiée en face.
            ActionType.KeepBoth -> {
                if (method.direction != SyncDirection.Receive) copy(Side.Remote, keepBoth = true)
                if (method.direction != SyncDirection.Send) copy(Side.Local, keepBoth = true)
                if (method.deletesAfterTransfer) {
                    delete(if (method.direction == SyncDirection.Send) Side.Local else Side.Remote, DeletionCause.AfterCopy)
                }
            }
            ActionType.MkdirOnDestination, ActionType.MkdirOnSource, ActionType.RenameOnDestination, ActionType.RenameOnSource,
            ActionType.Conflict, ActionType.RecordState, ActionType.ForgetState -> return false
        }
        return true
    }

    fun build() = SyncEffects(
        transfers.getValue(Side.Remote).sortedWith(ByTransferPath), transfers.getValue(Side.Local).sortedWith(ByTransferPath),
        deletions.getValue(Side.Remote).sortedWith(ByDeletedPath), deletions.getValue(Side.Local).sortedWith(ByDeletedPath),
    )
}

private val ByTransferPath = compareBy<TransferFile, String>(String.CASE_INSENSITIVE_ORDER) { it.path }
private val ByDeletedPath = compareBy<DeletedFile, String>(String.CASE_INSENSITIVE_ORDER) { it.path }

/** Résultat d'une analyse (comparaison à blanc) d'un job. */
data class Analysis(
    val jobId: Long,
    /** La méthode du job : elle dit ce que devient un conflit une fois tranché. */
    val method: SyncMethod,
    val comparedFiles: Int,
    val duration: Duration,
    val conflicts: List<Conflict>,
    val identical: Int,
    /** Ce qui sera copié et supprimé, sans les [conflicts] (voir [transfers] et [deletions], qui les comprennent). */
    val planned: SyncEffects = SyncEffects(),
    /** Fichiers que « Synchroniser » traitera, sans les renommages ni les conflits : un fichier déplacé compte une fois. */
    val plannedFiles: Int = 0,
    /** Fichiers renommés ou déplacés d'un côté, à renommer sur le stockage distant au lieu d'y être recopiés. */
    val renamedOnRemote: List<RenamedFile> = emptyList(),
    /** Comme [renamedOnRemote], sur le téléphone. */
    val renamedOnLocal: List<RenamedFile> = emptyList(),
    val ignored: List<IgnoredFile> = emptyList(),
    /** Quand elle a été faite, null si inconnu (données fictives). */
    val createdAt: LocalDateTime? = null,
    /**
     * Côtés dont le dossier n'a plus aucun fichier alors que la dernière synchro en avait vu : à dire avant
     * « Synchroniser », qui le confirme (possible même quand [filesToSync] vaut 0 : les deux côtés sont vides).
     */
    val emptiedSides: Set<Side> = emptySet(),
) {
    /** Ce que font les conflits déjà tranchés : la même table de décision que le moteur. */
    private val settled: SyncEffects by lazy(LazyThreadSafetyMode.PUBLICATION) {
        val effects = SyncEffectsBuilder(method)
        for (c in conflicts) {
            if (!c.settled) continue
            val situation = when {
                c.reason != ConflictReason.DeletedOnOneSide -> Situation.ModifiedBoth
                c.local == null -> Situation.DeletedSourceModifiedDestination
                else -> Situation.DeletedDestinationModifiedSource
            }
            val type = Decisions.decide(situation, method, isDirectory = false, ConflictPolicy.Ask, c.choice, Newer.Unknown) ?: continue
            val deleted = c.reason == ConflictReason.DeletedOnOneSide
            effects.add(
                type, c.fileName, onLocal = !deleted || c.local != null, c.local?.sizeBytes,
                onRemote = !deleted || c.remote != null, c.remote?.sizeBytes,
            )
        }
        effects.build()
    }

    /** Fichiers copiés vers le côté [to], conflits tranchés compris, par chemin. */
    fun transfers(to: Side): List<TransferFile> = merged(planned.transfers(to), settled.transfers(to), ByTransferPath)

    /** Fichiers supprimés du côté [on], conflits tranchés compris, par chemin. */
    fun deletions(on: Side): List<DeletedFile> = merged(planned.deletions(on), settled.deletions(on), ByDeletedPath)

    fun transferCount(to: Side): Int = planned.transfers(to).size + settled.transfers(to).size
    fun deletionCount(on: Side): Int = planned.deletions(on).size + settled.deletions(on).size

    /** Octets à copier vers le côté [to] (tailles connues). */
    fun transferBytes(to: Side): Long =
        planned.transfers(to).sumOf { it.sizeBytes ?: 0L } + settled.transfers(to).sumOf { it.sizeBytes ?: 0L }

    fun renamed(on: Side): List<RenamedFile> = if (on == Side.Remote) renamedOnRemote else renamedOnLocal

    /** Conflits que la synchro laissera de côté. */
    val pendingConflicts: Int get() = conflicts.count { !it.settled }

    /** Fichiers que [choice], appliqué aux conflits encore à trancher, ferait supprimer. */
    fun deletionsIfAll(choice: ConflictChoice): Int = conflicts.count { it.choice == null && it.deletesWith(choice) }

    /** Fichiers que « Synchroniser N fichiers » traitera, chacun une seule fois : à copier, à renommer, à supprimer, conflits tranchés. */
    val filesToSync: Int get() = plannedFiles + renamedOnRemote.size + renamedOnLocal.size + conflicts.count { it.settled }

    private fun <T> merged(a: List<T>, b: List<T>, order: Comparator<T>): List<T> = if (b.isEmpty()) a else (a + b).sortedWith(order)
}
