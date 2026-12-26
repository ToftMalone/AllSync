package com.allsync.sync

import com.allsync.storage.StoragePaths
import java.util.concurrent.atomic.AtomicLong

/**
 * Ce qui peut se faire en même temps dans un plan (docs/spec/etape2.md §5.1) : les copies de fichiers et « … puis
 * supprimer » qui se suivent. Toute autre action (dossier, renommage, « Les deux », suppression) est seule dans son groupe :
 * elle attend que tout ce qui la précède soit fini, et ce qui la suit l'attend.
 */
internal object TransferGroups {
    fun <T> of(items: List<T>, action: (T) -> PlannedAction): List<List<T>> {
        val groups = ArrayList<List<T>>()
        var open = ArrayList<T>()
        var paths = Paths()
        fun close() {
            if (open.isNotEmpty()) groups += open
            open = ArrayList()
            paths = Paths()
        }
        for (item in items) {
            val a = action(item)
            if (!transfers(a)) {
                close()
                groups += listOf(item)
                continue
            }
            if (!paths.add(a.path)) {
                close()
                paths.add(a.path)
            }
            open += item
        }
        close()
        return groups
    }

    private fun transfers(a: PlannedAction): Boolean = !a.isDirectory && when (a.type) {
        ActionType.CopyToDestination, ActionType.CopyToSource, ActionType.MoveToDestination, ActionType.MoveToSource -> true
        else -> false
    }

    /**
     * Les fichiers d'un groupe. Un plan n'a qu'une action par fichier ; par prudence, deux noms que l'un des stockages
     * pourrait prendre pour le même (casse, forme Unicode), un fichier et son contenu supposé, ou un même dossier écrit de
     * deux façons (il serait créé deux fois) ne vont jamais ensemble.
     */
    private class Paths {
        private val files = HashSet<String>()
        private val folders = HashMap<String, String>()

        fun add(path: String): Boolean {
            val key = StoragePaths.matchKey(path, true)
            val parents = path.indices.filter { path[it] == '/' && it > 0 }.map { path.substring(0, it) }
                .associateBy { StoragePaths.matchKey(it, true) }
            if (key in files || key in folders) return false
            if (parents.any { (k, spelled) -> k in files || folders[k].let { it != null && it != spelled } }) return false
            files += key
            folders += parents
            return true
        }
    }
}

/** Place qu'une copie en cours va encore prendre sur le téléphone. */
internal class RoomTaken(private val need: Long) {
    private val written = AtomicLong()

    /** Octets écrits par l'envoi en cours (appelé depuis le fil du transfert). */
    fun wrote(bytes: Long) = written.set(bytes)

    val left: Long get() = (need - written.get()).coerceAtLeast(0)
}
