package com.allsync.sync

import com.allsync.data.db.FileStateEntity
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageError
import kotlin.math.abs

/** Une entrée trouvée par le parcours d'un côté, avec son chemin relatif à la racine du job. */
internal data class ScanItem(val rel: String, val entry: RemoteEntry) {
    val isDirectory: Boolean get() = entry.isDirectory
}

/** Ce qu'a trouvé le parcours d'un côté. */
internal data class SideScan(
    /** Par clé de comparaison. */
    val items: Map<String, ScanItem>,
    /** Éléments filtrés (« ignorés », jamais touchés), par clé de comparaison. */
    val ignored: Map<String, IgnoredFile>,
    /** Fichiers temporaires et échanges laissés par une exécution précédente (`…allsync-part`, `.allsync-swap-*`). */
    val leftovers: List<ScanItem>,
    /**
     * Éléments de même clé (« A.jpg » et « a.jpg » vers un stockage insensible à la casse), par ordre de nom : [items] n'en
     * garde qu'un, le premier tant que le moteur n'a pas choisi mieux.
     */
    val twins: Map<String, List<ScanItem>>,
    /** Sous-dossiers illisibles, avec l'erreur : leur contenu n'est ni comparé ni touché, des deux côtés. */
    val unreadable: Map<String, StorageError> = emptyMap(),
    /**
     * Éléments que le stockage a signalés sans pouvoir les suivre (lien vers un dossier, lien cassé…), dossiers supprimés
     * pendant le parcours ou qu'Android ferme à toutes les apps : ce qui est à ce chemin ou dessous est inconnu, pas absent.
     * Laissé de côté des deux côtés, sans erreur ; l'état est gardé.
     */
    val notFollowed: Set<String> = emptySet(),
    /** Comme [notFollowed], pour un nom que le stockage n'a pas su décoder : en plus, signalé comme erreur de fichier. */
    val undecodable: Set<String> = emptySet(),
    /** Tous les dossiers vus, filtrés ou non : clé de comparaison → chemin relatif réel. */
    val folders: Map<String, String> = emptyMap(),
    /** Dossiers `.allsync-swap-*` : un fichier au nom long mis de côté sous son vrai nom pendant un remplacement. */
    val swapDirs: List<SwapDir> = emptyList(),
    /** Originaux mis de côté dont le vrai nom n'est pas certain : laissés en place et signalés (chemins relatifs). */
    val unresolvedSwaps: List<String> = emptyList(),
    /** Éléments que le serveur montre sous un autre nom ([RemoteEntry.alias]) : chemin réel → chemin montré. */
    val aliases: Map<String, String> = emptyMap(),
    /** Parmi [aliases], ceux que l'autre côté a aussi sous le nom montré (copie d'une version 0.4) : laissés tels quels. */
    val doubled: Map<String, String> = emptyMap(),
) {
    /** Chemins dont le contenu est inconnu de ce côté. */
    val unknown: Set<String> get() = unreadable.keys + notFollowed + undecodable

    /** Parmi [twins], les chemins laissés de côté parce qu'un autre a pris leur clé. */
    val duplicates: List<String>
        get() = twins.flatMap { (key, all) -> all.map { it.rel }.filter { it != items[key]?.rel } }.sorted()

    val fileCount: Int get() = items.values.count { !it.isDirectory }
    val bytes: Long get() = items.values.sumOf { if (it.isDirectory) 0L else it.entry.size }

    companion object {
        val Empty = SideScan(emptyMap(), emptyMap(), emptyList(), emptyMap())
    }
}

/** Un dossier d'échange et ce qu'il contient ([files] null : illisible). */
internal class SwapDir(val rel: String, val files: List<RemoteEntry>?)

/** Clés dont un côté ne sait rien : la clé elle-même et tout ce qui est dessous. */
internal class UnknownKeys(keys: Collection<String>) {
    private val roots = keys.toSet()
    private val parents = roots.flatMap { GlobFilter.ancestors(it).toList() }.toSet()

    operator fun contains(key: String): Boolean =
        roots.isNotEmpty() && (key in roots || GlobFilter.ancestors(key).any { it in roots })

    /** Une de ces clés est dans le dossier [dir]. */
    fun anyUnder(dir: String): Boolean = dir in parents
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
 * situation, la méthode, la politique du job et le choix éventuel de l'utilisateur. null = rien (ni action ni état).
 *
 * Le moteur range toujours le dossier local en « source » (S) et le distant en « destination » (D). Les méthodes de
 * réception sont décidées en miroir : on retourne la situation (S ↔ D), on décide comme la méthode d'envoi
 * équivalente, puis on retourne l'action. Ainsi « Réception miroir » est exactement « Envoi miroir » dans l'autre
 * sens, et « Téléphone gagne » désigne toujours le téléphone.
 */
internal object Decisions {
    /** Ce que fait une méthode, vue dans le sens de l'envoi (S = côté qui envoie, D = côté qui reçoit). */
    private enum class Rule { TwoWay, CopyOnly, Mirror, Move }

    private fun rule(method: SyncMethod): Rule = when {
        method == SyncMethod.TwoWay -> Rule.TwoWay
        method.isMirror -> Rule.Mirror
        method.deletesAfterTransfer -> Rule.Move
        else -> Rule.CopyOnly
    }

    private fun reversed(method: SyncMethod) = method.direction == SyncDirection.Receive

    fun decide(
        situation: Situation,
        method: SyncMethod,
        isDirectory: Boolean,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
    ): ActionType? {
        if (!reversed(method)) return decideSend(situation, rule(method), isDirectory, policy, choice, newer)
        return decideSend(mirror(situation), rule(method), isDirectory, mirror(policy), choice?.let(::mirror), mirror(newer))
            ?.let(::mirror)
    }

    /** Vrai si la situation passe par la politique de conflit avec cette méthode (et peut devenir « À trancher »). */
    fun usesPolicy(situation: Situation, method: SyncMethod): Boolean {
        val sit = if (reversed(method)) mirror(situation) else situation
        return when (sit) {
            Situation.TypeMismatch -> true
            Situation.ModifiedBoth -> rule(method) != Rule.Mirror
            Situation.ModifiedDestination -> rule(method) == Rule.Move
            Situation.DeletedSourceModifiedDestination, Situation.DeletedDestinationModifiedSource ->
                rule(method) == Rule.TwoWay
            else -> false
        }
    }

    /** Dans le sens de l'envoi : S envoie vers D. */
    private fun decideSend(
        situation: Situation,
        rule: Rule,
        isDirectory: Boolean,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
    ): ActionType? {
        val toDst = if (isDirectory) ActionType.MkdirOnDestination else ActionType.CopyToDestination
        val toSrc = if (isDirectory) ActionType.MkdirOnSource else ActionType.CopyToSource
        if (rule == Rule.Move) return decideMove(situation, isDirectory, policy, choice, newer)
        val result = when (situation) {
            Situation.Identical -> ActionType.RecordState
            Situation.Gone -> ActionType.ForgetState
            Situation.TypeMismatch -> ActionType.Conflict
            Situation.NewSource, Situation.ModifiedSource -> toDst
            Situation.NewDestination -> when (rule) {
                Rule.Mirror -> ActionType.DeleteOnDestination
                Rule.TwoWay -> toSrc
                else -> null
            }
            Situation.ModifiedDestination -> when (rule) {
                Rule.Mirror -> toDst
                Rule.TwoWay -> toSrc
                else -> null
            }
            Situation.DeletedSource -> when (rule) {
                Rule.Mirror, Rule.TwoWay -> ActionType.DeleteOnDestination
                else -> ActionType.ForgetState
            }
            Situation.DeletedDestination -> when (rule) {
                Rule.TwoWay -> ActionType.DeleteOnSource
                else -> toDst
            }
            Situation.ModifiedBoth -> when (rule) {
                Rule.Mirror -> toDst
                else -> resolve(situation, rule, policy, choice, newer, isDirectory)
            }
            Situation.DeletedSourceModifiedDestination -> when (rule) {
                Rule.Mirror -> ActionType.DeleteOnDestination
                Rule.TwoWay -> resolve(situation, rule, policy, choice, newer, isDirectory)
                else -> ActionType.ForgetState
            }
            Situation.DeletedDestinationModifiedSource -> when (rule) {
                Rule.TwoWay -> resolve(situation, rule, policy, choice, newer, isDirectory)
                else -> toDst
            }
        }
        // Copie seule : aucune suppression, jamais (assertion de la spec).
        if (rule == Rule.CopyOnly && (result == ActionType.DeleteOnDestination || result == ActionType.DeleteOnSource)) {
            return null
        }
        // Miroir : seul le côté qui reçoit perd des fichiers.
        if (rule == Rule.Mirror && result == ActionType.DeleteOnSource) return null
        return result
    }

    /**
     * « … puis supprimer » : l'état de la dernière synchro n'entre pas en compte (le moteur classe ces jobs sans base,
     * et l'oublie après chaque déplacement). Un fichier présent des deux côtés et identique a déjà été copié : il ne
     * reste qu'à le supprimer du côté qui envoie (après vérification) ; s'il diffère, c'est un conflit.
     */
    private fun decideMove(
        situation: Situation,
        isDirectory: Boolean,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
    ): ActionType? = when (situation) {
        Situation.Identical -> if (isDirectory) null else ActionType.MoveToDestination
        Situation.NewSource, Situation.ModifiedSource, Situation.DeletedDestination,
        Situation.DeletedDestinationModifiedSource ->
            if (isDirectory) ActionType.MkdirOnDestination else ActionType.MoveToDestination
        Situation.Gone, Situation.DeletedSource, Situation.DeletedSourceModifiedDestination -> ActionType.ForgetState
        Situation.NewDestination -> null
        Situation.TypeMismatch -> ActionType.Conflict
        // Le côté qui reçoit a une autre version que celle envoyée : conflit, rien n'est supprimé sans arbitrage.
        Situation.ModifiedDestination, Situation.ModifiedBoth ->
            if (isDirectory) null else resolve(Situation.ModifiedBoth, Rule.Move, policy, choice, newer, false)
    }

    private fun resolve(
        situation: Situation,
        rule: Rule,
        policy: ConflictPolicy,
        choice: ConflictChoice?,
        newer: Newer,
        isDirectory: Boolean,
    ): ActionType? {
        val explicit = choice != null
        val effective = when (choice) {
            ConflictChoice.Local -> ConflictPolicy.LocalWins
            ConflictChoice.Remote -> ConflictPolicy.RemoteWins
            ConflictChoice.Both -> ConflictPolicy.KeepBoth
            null -> policy
        }
        val toDst = when {
            isDirectory -> ActionType.MkdirOnDestination
            rule == Rule.Move -> ActionType.MoveToDestination
            else -> ActionType.CopyToDestination
        }
        val toSrc = if (isDirectory) ActionType.MkdirOnSource else ActionType.CopyToSource
        return when (effective) {
            ConflictPolicy.Ask -> ActionType.Conflict
            ConflictPolicy.NewestWins -> when {
                situation != Situation.ModifiedBoth -> ActionType.Conflict // une suppression n'est jamais « plus récente »
                newer == Newer.Source -> resolve(situation, rule, ConflictPolicy.LocalWins, null, newer, isDirectory)
                newer == Newer.Destination -> resolve(situation, rule, ConflictPolicy.RemoteWins, null, newer, isDirectory)
                else -> ActionType.Conflict
            }
            // Dans le sens de l'envoi, « LocalWins » = le côté qui envoie gagne (le miroir des réceptions s'en charge).
            ConflictPolicy.LocalWins -> when (situation) {
                Situation.DeletedSourceModifiedDestination -> ActionType.DeleteOnDestination
                else -> toDst
            }
            ConflictPolicy.RemoteWins -> when (situation) {
                Situation.ModifiedBoth ->
                    if (rule == Rule.TwoWay || explicit) toSrc else null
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

    // ---- Miroir (méthodes de réception) ----

    fun mirror(s: Situation): Situation = when (s) {
        Situation.NewSource -> Situation.NewDestination
        Situation.NewDestination -> Situation.NewSource
        Situation.ModifiedSource -> Situation.ModifiedDestination
        Situation.ModifiedDestination -> Situation.ModifiedSource
        Situation.DeletedSource -> Situation.DeletedDestination
        Situation.DeletedDestination -> Situation.DeletedSource
        Situation.DeletedSourceModifiedDestination -> Situation.DeletedDestinationModifiedSource
        Situation.DeletedDestinationModifiedSource -> Situation.DeletedSourceModifiedDestination
        else -> s
    }

    fun mirror(a: ActionType): ActionType = when (a) {
        ActionType.CopyToDestination -> ActionType.CopyToSource
        ActionType.CopyToSource -> ActionType.CopyToDestination
        ActionType.MkdirOnDestination -> ActionType.MkdirOnSource
        ActionType.MkdirOnSource -> ActionType.MkdirOnDestination
        ActionType.DeleteOnDestination -> ActionType.DeleteOnSource
        ActionType.DeleteOnSource -> ActionType.DeleteOnDestination
        ActionType.MoveToDestination -> ActionType.MoveToSource
        ActionType.MoveToSource -> ActionType.MoveToDestination
        else -> a
    }

    private fun mirror(p: ConflictPolicy): ConflictPolicy = when (p) {
        ConflictPolicy.LocalWins -> ConflictPolicy.RemoteWins
        ConflictPolicy.RemoteWins -> ConflictPolicy.LocalWins
        else -> p
    }

    private fun mirror(c: ConflictChoice): ConflictChoice = when (c) {
        ConflictChoice.Local -> ConflictChoice.Remote
        ConflictChoice.Remote -> ConflictChoice.Local
        ConflictChoice.Both -> ConflictChoice.Both
    }

    private fun mirror(n: Newer): Newer = when (n) {
        Newer.Source -> Newer.Destination
        Newer.Destination -> Newer.Source
        Newer.Unknown -> Newer.Unknown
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
    private const val FOLDER_DELETION = 6

    private fun depth(path: String) = path.count { it == '/' }

    private fun rank(a: PlannedAction): Int = when (a.type) {
        ActionType.MkdirOnDestination, ActionType.MkdirOnSource -> 0
        ActionType.RenameOnDestination, ActionType.RenameOnSource -> 1
        ActionType.KeepBoth -> 2
        ActionType.CopyToDestination, ActionType.CopyToSource, ActionType.MoveToDestination, ActionType.MoveToSource -> 3
        ActionType.Conflict -> 4
        ActionType.DeleteOnDestination, ActionType.DeleteOnSource -> if (a.isDirectory) FOLDER_DELETION else 5
        ActionType.RecordState, ActionType.ForgetState -> 7
    }

    val comparator: kotlin.Comparator<PlannedAction> = kotlin.Comparator { x, y ->
        val r = rank(x).compareTo(rank(y))
        if (r != 0) return@Comparator r
        when (rank(x)) {
            0 -> depth(x.path).compareTo(depth(y.path)).takeIf { it != 0 } ?: x.path.compareTo(y.path)
            FOLDER_DELETION -> depth(y.path).compareTo(depth(x.path)).takeIf { it != 0 } ?: x.path.compareTo(y.path)
            else -> x.path.compareTo(y.path)
        }
    }
}
