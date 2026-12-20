package com.allsync.sync

import com.allsync.data.db.FileStateEntity
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.SyncMode
import com.allsync.storage.RemoteEntry
import kotlin.math.abs

/** Une entrée trouvée par le parcours d'un côté, avec son chemin relatif à la racine du job. */
internal data class ScanItem(val rel: String, val entry: RemoteEntry) {
    val isDirectory: Boolean get() = entry.isDirectory
}

/** Ce qu'a trouvé le parcours d'un côté. */
internal class SideScan(
    /** Par clé de comparaison. */
    val items: Map<String, ScanItem>,
    /** Clés filtrées (comptées « Ignorés », jamais touchées). */
    val ignored: Set<String>,
    /** Fichiers temporaires et échanges laissés par une exécution précédente (`…allsync-part`, `.allsync-swap-*`). */
    val leftovers: List<ScanItem>,
    /** Chemins dont la clé était déjà prise (« A.jpg » et « a.jpg » vers un stockage insensible à la casse). */
    val duplicates: List<String>,
    /** Sous-dossiers illisibles (droits) : leur contenu n'est ni comparé ni touché, des deux côtés. */
    val unreadable: List<String> = emptyList(),
) {
    val fileCount: Int get() = items.values.count { !it.isDirectory }
    val bytes: Long get() = items.values.sumOf { if (it.isDirectory) 0L else it.entry.size }

    companion object {
        val Empty = SideScan(emptyMap(), emptySet(), emptyList(), emptyList())
    }
}

/** Situation d'une clé par rapport au dernier état synchronisé (docs/spec/etape2.md §5.2). */
internal enum class Situation {
    Identical,
    NewSource,
    NewDestination,
    ModifiedSource,
    ModifiedDestination,
    DeletedSource,
    DeletedDestination,

    /** Modifié (ou créé) des deux côtés, différemment. */
    ModifiedBoth,

    /** Supprimé côté source, modifié côté destination. */
    DeletedSourceModifiedDestination,

    /** Supprimé côté destination, modifié côté source. */
    DeletedDestinationModifiedSource,

    /** Fichier d'un côté, dossier de l'autre : jamais résolu automatiquement. */
    TypeMismatch,

    /** Disparu des deux côtés. */
    Gone,
    ;

    val isConflict: Boolean
        get() = this == ModifiedBoth || this == DeletedSourceModifiedDestination ||
            this == DeletedDestinationModifiedSource || this == TypeMismatch

    val conflictReason: ConflictReason
        get() = if (this == DeletedSourceModifiedDestination || this == DeletedDestinationModifiedSource) {
            ConflictReason.DeletedOnOneSide
        } else {
            ConflictReason.ModifiedBothSides
        }
}

/** Le côté le plus récent d'un conflit, pour « Le plus récent gagne ». */
internal enum class Newer { Source, Destination, Unknown }

/**
 * La table de décision (docs/spec/etape2.md §5.3 et §5.5), sans effet de bord : ce qu'il faut faire d'une clé selon sa
 * situation, le mode, la politique du job et le choix éventuel de l'utilisateur. null = rien (ni action ni état).
 */
internal object Decisions {
    fun decide(
        situation: Situation,
        mode: SyncMode,
        isDirectory: Boolean,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
    ): ActionType? {
        val toDst = if (isDirectory) ActionType.MkdirOnDestination else ActionType.CopyToDestination
        val toSrc = if (isDirectory) ActionType.MkdirOnSource else ActionType.CopyToSource
        val result = when (situation) {
            Situation.Identical -> ActionType.RecordState
            Situation.Gone -> ActionType.ForgetState
            Situation.TypeMismatch -> ActionType.Conflict
            Situation.NewSource, Situation.ModifiedSource -> toDst
            Situation.NewDestination -> when (mode) {
                SyncMode.Miroir -> ActionType.DeleteOnDestination
                SyncMode.Bidirectionnel -> toSrc
                SyncMode.Sauvegarde -> null
            }
            Situation.ModifiedDestination -> when (mode) {
                SyncMode.Miroir -> toDst
                SyncMode.Bidirectionnel -> toSrc
                SyncMode.Sauvegarde -> null
            }
            Situation.DeletedSource -> when (mode) {
                SyncMode.Miroir, SyncMode.Bidirectionnel -> ActionType.DeleteOnDestination
                SyncMode.Sauvegarde -> ActionType.ForgetState
            }
            Situation.DeletedDestination -> when (mode) {
                SyncMode.Miroir, SyncMode.Sauvegarde -> toDst
                SyncMode.Bidirectionnel -> ActionType.DeleteOnSource
            }
            Situation.ModifiedBoth -> when (mode) {
                SyncMode.Miroir -> toDst
                else -> resolve(situation, mode, policy, choice, newer, isDirectory)
            }
            Situation.DeletedSourceModifiedDestination -> when (mode) {
                SyncMode.Miroir -> ActionType.DeleteOnDestination
                SyncMode.Sauvegarde -> ActionType.ForgetState
                SyncMode.Bidirectionnel -> resolve(situation, mode, policy, choice, newer, isDirectory)
            }
            Situation.DeletedDestinationModifiedSource -> when (mode) {
                SyncMode.Miroir, SyncMode.Sauvegarde -> toDst
                SyncMode.Bidirectionnel -> resolve(situation, mode, policy, choice, newer, isDirectory)
            }
        }
        // Sauvegarde ne supprime jamais rien (assertion de la spec) : on ne produit aucune suppression.
        if (mode == SyncMode.Sauvegarde && (result == ActionType.DeleteOnDestination || result == ActionType.DeleteOnSource)) {
            return null
        }
        return result
    }

    /** Vrai si la situation passe par la politique de conflit dans ce mode (et peut donc devenir « À trancher »). */
    fun usesPolicy(situation: Situation, mode: SyncMode): Boolean = when (situation) {
        Situation.TypeMismatch -> true
        Situation.ModifiedBoth -> mode != SyncMode.Miroir
        Situation.DeletedSourceModifiedDestination, Situation.DeletedDestinationModifiedSource ->
            mode == SyncMode.Bidirectionnel
        else -> false
    }

    private fun resolve(
        situation: Situation,
        mode: SyncMode,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
        isDirectory: Boolean,
    ): ActionType? {
        val explicit = choice != null
        val effective = when (choice) {
            ConflictChoice.Source -> ConflictPolicy.SourceWins
            ConflictChoice.Destination -> ConflictPolicy.DestinationWins
            ConflictChoice.Both -> ConflictPolicy.KeepBoth
            null -> policy
        }
        val toDst = if (isDirectory) ActionType.MkdirOnDestination else ActionType.CopyToDestination
        val toSrc = if (isDirectory) ActionType.MkdirOnSource else ActionType.CopyToSource
        return when (effective) {
            ConflictPolicy.Ask -> ActionType.Conflict
            ConflictPolicy.NewestWins -> when {
                situation != Situation.ModifiedBoth -> ActionType.Conflict // une suppression n'est jamais « plus récente »
                newer == Newer.Source -> resolve(situation, mode, ConflictPolicy.SourceWins, null, newer, isDirectory)
                newer == Newer.Destination -> resolve(situation, mode, ConflictPolicy.DestinationWins, null, newer, isDirectory)
                else -> ActionType.Conflict
            }
            ConflictPolicy.SourceWins -> when (situation) {
                Situation.DeletedSourceModifiedDestination -> ActionType.DeleteOnDestination
                else -> toDst
            }
            ConflictPolicy.DestinationWins -> when (situation) {
                Situation.ModifiedBoth ->
                    if (mode == SyncMode.Bidirectionnel || explicit) toSrc else null
                Situation.DeletedSourceModifiedDestination -> toSrc
                Situation.DeletedDestinationModifiedSource -> ActionType.DeleteOnSource
                else -> null
            }
            ConflictPolicy.KeepBoth -> when (situation) {
                Situation.ModifiedBoth -> if (isDirectory) ActionType.Conflict else ActionType.KeepBoth
                Situation.DeletedSourceModifiedDestination -> toSrc
                Situation.DeletedDestinationModifiedSource -> toDst
                else -> ActionType.Conflict
            }
        }
    }
}

/** Règles de comparaison (tolérance des dates, empreintes). */
internal class FileComparator(
    private val srcTolerance: Long,
    private val dstTolerance: Long,
    val compareByHash: Boolean,
    /** Empreinte SHA-256 d'un fichier d'un côté (null si illisible) ; appelée seulement quand il le faut. */
    private val hasher: suspend (side: SideKind, item: ScanItem) -> String?,
) {
    enum class SideKind { Source, Destination }

    private val pairTolerance = maxOf(srcTolerance, dstTolerance)
    private val hashes = HashMap<Pair<SideKind, String>, String?>()

    suspend fun hashOf(side: SideKind, item: ScanItem): String? =
        hashes.getOrPut(side to item.rel) { hasher(side, item) }

    /** Empreinte connue sans rien lire : celle de l'état si le fichier n'a bougé ni en taille ni en date. */
    fun cachedHash(side: SideKind, item: ScanItem, base: FileStateEntity?): String? {
        hashes[side to item.rel]?.let { return it }
        base ?: return null
        val (size, modified, hash) = if (side == SideKind.Source) {
            Triple(base.srcSize, base.srcModified, base.srcHash)
        } else {
            Triple(base.dstSize, base.dstModified, base.dstHash)
        }
        val tol = if (side == SideKind.Source) srcTolerance else dstTolerance
        return if (hash != null && size == item.entry.size && sameTime(item.entry.modifiedAt, modified, tol)) hash else null
    }

    /** Le fichier de ce côté a changé depuis [base]. */
    suspend fun changed(side: SideKind, item: ScanItem, base: FileStateEntity?): Boolean {
        base ?: return true
        if (base.isDirectory != item.isDirectory) return true
        if (item.isDirectory) return false
        val (size, modified, hash, etag) = if (side == SideKind.Source) {
            Quad(base.srcSize, base.srcModified, base.srcHash, base.srcEtag)
        } else {
            Quad(base.dstSize, base.dstModified, base.dstHash, base.dstEtag)
        }
        if (item.entry.size != size) return true
        val tol = if (side == SideKind.Source) srcTolerance else dstTolerance
        val e = item.entry
        if (e.modifiedAt == null && modified == null && e.etag != null && etag != null) return e.etag != etag
        if (sameTime(e.modifiedAt, modified, tol)) return false
        if (compareByHash && hash != null) return hashOf(side, item) != hash
        return true
    }

    /** Les deux fichiers ont le même contenu (même taille, et même date ou, avec l'option, même empreinte). */
    suspend fun same(s: ScanItem, d: ScanItem, base: FileStateEntity?): Boolean {
        if (s.isDirectory || d.isDirectory) return s.isDirectory && d.isDirectory
        if (s.entry.size != d.entry.size) return false
        if (compareByHash) {
            val hs = cachedHash(SideKind.Source, s, base) ?: hashOf(SideKind.Source, s)
            val hd = cachedHash(SideKind.Destination, d, base) ?: hashOf(SideKind.Destination, d)
            if (hs != null && hd != null) return hs == hd
        }
        val a = s.entry.modifiedAt
        val b = d.entry.modifiedAt
        return a != null && b != null && abs(a - b) <= pairTolerance
    }

    fun newer(s: ScanItem?, d: ScanItem?): Newer {
        val a = s?.entry?.modifiedAt ?: return Newer.Unknown
        val b = d?.entry?.modifiedAt ?: return Newer.Unknown
        return when {
            // Dates grossières (FTP sans MLSD ni MDTM : LIST, à la minute, fuseau du serveur inconnu) : elles peuvent
            // être décalées de plusieurs heures, « le plus récent » n'est pas fiable, le conflit reste à trancher.
            pairTolerance >= COARSE_TOLERANCE_MS -> Newer.Unknown
            abs(a - b) <= pairTolerance -> Newer.Unknown
            a > b -> Newer.Source
            else -> Newer.Destination
        }
    }

    private data class Quad(val size: Long, val modified: Long?, val hash: String?, val etag: String?)

    companion object {
        /** À partir de cette tolérance, les dates d'un côté ne servent pas à désigner le plus récent. */
        const val COARSE_TOLERANCE_MS = 60_000L

        fun sameTime(a: Long?, b: Long?, tolerance: Long): Boolean = when {
            a == null && b == null -> true
            a == null || b == null -> false
            else -> abs(a - b) <= tolerance
        }
    }
}

/** Une clé classée. */
internal data class Classified(
    val key: String,
    val situation: Situation,
    val source: ScanItem?,
    val destination: ScanItem?,
    val base: FileStateEntity?,
    val newer: Newer,
)

/** Classement trois points (docs/spec/etape2.md §5.2). */
internal object Classifier {
    suspend fun classify(
        key: String,
        s: ScanItem?,
        d: ScanItem?,
        b: FileStateEntity?,
        cmp: FileComparator,
    ): Classified {
        val situation = when {
            s == null && d == null -> Situation.Gone
            s != null && d != null && s.isDirectory != d.isDirectory -> Situation.TypeMismatch
            b == null && s != null && d == null -> Situation.NewSource
            b == null && s == null && d != null -> Situation.NewDestination
            b == null -> if (cmp.same(s!!, d!!, null)) Situation.Identical else Situation.ModifiedBoth
            s != null && d != null -> {
                val sc = cmp.changed(FileComparator.SideKind.Source, s, b)
                val dc = cmp.changed(FileComparator.SideKind.Destination, d, b)
                when {
                    !sc && !dc -> Situation.Identical
                    sc && !dc -> Situation.ModifiedSource
                    !sc && dc -> Situation.ModifiedDestination
                    cmp.same(s, d, b) -> Situation.Identical
                    else -> Situation.ModifiedBoth
                }
            }
            s == null -> {
                if (d!!.isDirectory || !cmp.changed(FileComparator.SideKind.Destination, d, b)) {
                    Situation.DeletedSource
                } else {
                    Situation.DeletedSourceModifiedDestination
                }
            }
            else -> {
                if (s.isDirectory || !cmp.changed(FileComparator.SideKind.Source, s, b)) {
                    Situation.DeletedDestination
                } else {
                    Situation.DeletedDestinationModifiedSource
                }
            }
        }
        return Classified(key, situation, s, d, b, cmp.newer(s, d))
    }
}

/** Ordre d'exécution du plan (docs/spec/etape2.md §5.6). */
internal object PlanOrder {
    private fun depth(path: String) = path.count { it == '/' }

    private fun rank(a: PlannedAction): Int = when (a.type) {
        ActionType.MkdirOnDestination, ActionType.MkdirOnSource -> 0
        ActionType.KeepBoth -> 1
        ActionType.CopyToDestination, ActionType.CopyToSource -> 2
        ActionType.Conflict -> 3
        ActionType.DeleteOnDestination, ActionType.DeleteOnSource -> if (a.isDirectory) 5 else 4
        ActionType.RecordState, ActionType.ForgetState -> 6
    }

    val comparator: kotlin.Comparator<PlannedAction> = kotlin.Comparator { x, y ->
        val r = rank(x).compareTo(rank(y))
        if (r != 0) return@Comparator r
        when (rank(x)) {
            0 -> depth(x.path).compareTo(depth(y.path)).takeIf { it != 0 } ?: x.path.compareTo(y.path)
            5 -> depth(y.path).compareTo(depth(x.path)).takeIf { it != 0 } ?: x.path.compareTo(y.path)
            else -> x.path.compareTo(y.path)
        }
    }
}
