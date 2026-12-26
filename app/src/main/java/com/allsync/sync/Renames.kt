package com.allsync.sync

import com.allsync.data.db.FileStateEntity
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.sync.FileComparator.SideKind
import kotlin.math.abs

/**
 * Un fichier renommé ou déplacé d'un côté : [new] y remplace [old], que l'autre côté a encore. Avec [done], l'autre côté a
 * déjà le nouveau nom lui aussi (renommage fait mais pas noté : coupure, réponse perdue).
 */
internal class RenamePair(val old: Classified, val new: Classified, val done: Boolean)

/**
 * Reconnaît les renommages (docs/spec/etape2.md §5.2), pour les seules méthodes qui supprimeraient l'ancien nom en face.
 * Un fichier supprimé d'un côté et un nouveau du même côté sont le même s'ils ont la même taille et la même date (et la
 * même empreinte avec l'option). Au moindre doute, pas de paire : le nouveau est copié et l'ancien supprimé.
 */
internal class Renames(
    private val method: SyncMethod,
    private val base: Map<String, FileStateEntity>,
    private val classified: Map<String, Classified>,
    private val cmp: FileComparator,
    private val tolerance: (SideKind) -> Long,
    /** Ni filtré, ni un nom que le parcours a vu en double. */
    private val eligible: (Classified) -> Boolean,
) {
    suspend fun find(): List<RenamePair> {
        if (method != SyncMethod.TwoWay && !method.isMirror) return emptyList()
        return (if (method.direction != SyncDirection.Receive) on(SideKind.Source) else emptyList()) +
            (if (method.direction != SyncDirection.Send) on(SideKind.Destination) else emptyList())
    }

    /** Les fichiers renommés sur [side]. */
    private suspend fun on(side: SideKind): List<RenamePair> {
        val tol = tolerance(side)
        if (tol >= FileComparator.COARSE_TOLERANCE_MS) return emptyList()
        val other = if (side == SideKind.Source) SideKind.Destination else SideKind.Source
        val news = classified.values.filter { c ->
            val e = c.on(side)?.entry
            e != null && !e.isDirectory && e.size > 0 && e.modifiedAt != null && c.key !in base
        }
        if (news.isEmpty()) return emptyList()
        // Toute la dernière synchro, pas seulement ce qui a disparu : un nouveau fichier peut être la copie d'un autre.
        val olds = Group(base.values.filter { !it.isDirectory && it.size(side) > 0 }, tol, { it.size(side) }, { it.modified(side) }, { it.key })
        val group = Group(news, tol, { it.on(side)!!.entry.size }, { it.on(side)!!.entry.modifiedAt }, { it.key })

        val pairs = ArrayList<RenamePair>()
        for (new in news) {
            val e = new.on(side)!!.entry
            val row = olds.only(e.size, e.modifiedAt!!, new.key) ?: continue
            if (group.only(row.size(side), row.modified(side)!!, row.key) !== new) continue
            val old = classified[row.key] ?: continue
            if (old.base == null || !eligible(old) || !eligible(new)) continue
            val done = when {
                new.on(other) == null && old.situation == deletedOn(side) && old.on(other)?.isDirectory == false -> false
                // L'empreinte, avec l'option, a déjà dit si les deux côtés sont identiques.
                new.situation == Situation.ModifiedBoth && old.situation == Situation.Gone && !cmp.compareByHash &&
                    new.on(other)!!.entry.modifiedAt != null && !cmp.changed(other, new.on(other)!!, row) -> true
                else -> continue
            }
            if (cmp.compareByHash) {
                val hash = (if (side == SideKind.Source) row.srcHash else row.dstHash) ?: continue
                if (cmp.hashOf(side, new.on(side)!!) != hash) continue
            }
            pairs += RenamePair(old, new, done)
        }
        return pairs
    }

    private fun deletedOn(side: SideKind) = if (side == SideKind.Source) Situation.DeletedSource else Situation.DeletedDestination
    private fun Classified.on(side: SideKind) = if (side == SideKind.Source) source else destination
    private fun FileStateEntity.size(side: SideKind) = if (side == SideKind.Source) srcSize else dstSize
    private fun FileStateEntity.modified(side: SideKind) = if (side == SideKind.Source) srcModified else dstModified

    /** Des fichiers retrouvés par taille et date, à [tolerance] près. */
    private class Group<T : Any>(
        items: List<T>,
        private val tolerance: Long,
        size: (T) -> Long,
        private val date: (T) -> Long?,
        private val key: (T) -> String,
    ) {
        private val width = tolerance + 1
        private val buckets = items.filter { date(it) != null }.groupBy { size(it) to Math.floorDiv(date(it)!!, width) }

        /**
         * Le seul fichier de cette taille et de cette date, ou, s'il y en a plusieurs, le seul qui porte le même nom que
         * [other] (dossier renommé) ; null sinon.
         */
        fun only(size: Long, modified: Long, other: String): T? {
            val slot = Math.floorDiv(modified, width)
            val near = (slot - 1..slot + 1).mapNotNull { buckets[size to it] }
            if (near.sumOf { it.size } > MAX_SAME) return null
            val found = near.flatten().filter { abs(date(it)!! - modified) <= tolerance }
            return found.singleOrNull() ?: found.singleOrNull { name(key(it)) == name(other) }
        }

        private fun name(key: String) = key.substringAfterLast('/')
    }

    private companion object {
        /** Au-delà, tant de fichiers pareils ne se départagent pas (et coûteraient trop cher à comparer). */
        const val MAX_SAME = 2_000
    }
}
