package com.allsync.sync

import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import java.util.concurrent.ConcurrentLinkedQueue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Parcours récursif d'un côté (docs/spec/etape2.md §5.1, étape 4). Saute les éléments internes d'AllSync et ce que les
 * filtres excluent. Une erreur de connexion (ou sur la racine) arrête tout : on ne prend **jamais** une liste
 * incomplète pour la vérité (elle ferait supprimer en face). Un sous-dossier illisible (droits) est noté dans
 * [SideScan] et tout ce qu'il contient est laissé de côté des deux côtés ; de même pour un lien non suivi ou un nom
 * illisible ([com.allsync.storage.RemoteEntry.skipped]).
 */
internal class Scanner(
    private val client: StorageClient,
    private val root: String,
    private val filter: GlobFilter,
    private val caseInsensitive: Boolean,
    parallelism: Int,
    private val onEntry: () -> Unit = {},
) {
    private val permits = Semaphore(parallelism.coerceAtLeast(1))
    private val found = ConcurrentLinkedQueue<ScanItem>()
    private val ignored = ConcurrentLinkedQueue<String>()
    private val leftovers = ConcurrentLinkedQueue<ScanItem>()
    private val unreadable = ConcurrentLinkedQueue<String>()

    private val notFollowed = ConcurrentLinkedQueue<String>()
    private val undecodable = ConcurrentLinkedQueue<String>()

    /** Les sous-dossiers qui n'ont pas pu être lus (chemins relatifs). */
    val unreadableDirs: List<String> get() = unreadable.toList()

    suspend fun scan(): SideScan {
        walk("", isRoot = true)
        val items = HashMap<String, ScanItem>()
        val duplicates = ArrayList<String>()
        found.sortedBy { it.rel }.forEach { item ->
            val key = StoragePaths.matchKey(item.rel, caseInsensitive)
            if (items.putIfAbsent(key, item) != null) duplicates += item.rel
        }
        return SideScan(
            items = items,
            ignored = ignored.map { StoragePaths.matchKey(it, caseInsensitive) }.toSet(),
            leftovers = leftovers.toList(),
            duplicates = duplicates,
            unreadable = unreadable.toList(),
            notFollowed = notFollowed.toSet(),
            undecodable = undecodable.toSet(),
        )
    }

    private suspend fun walk(rel: String, isRoot: Boolean = false) {
        val abs = StoragePaths.join(root, rel)
        val entries = try {
            permits.withPermit { client.list(abs) }
        } catch (e: StorageException) {
            if (isRoot || e.error.connectionLevel) throw e
            unreadable += rel
            return
        }
        coroutineScope {
            for (e in entries) {
                val name = e.name.ifEmpty { StoragePaths.name(e.path) }
                if (name.isEmpty() || name == "." || name == "..") continue
                val childRel = if (rel.isEmpty()) name else "$rel/$name"
                onEntry()
                // Existe, mais le client ne sait ni le suivre ni le nommer : inconnu, surtout pas « supprimé ».
                if (e.skipped != null) {
                    when {
                        filter.isExcluded(childRel, true) || GlobFilter.isAlwaysSkipped(name) -> Unit
                        e.skipped == SkippedEntry.UndecodableName &&
                            (filter.isIncluded(childRel, false) || filter.shouldDescend(childRel)) -> undecodable += childRel
                        else -> notFollowed += childRel
                    }
                    continue
                }
                if (GlobFilter.isInternal(name)) {
                    if (!e.isDirectory) leftovers += ScanItem(childRel, e)
                    continue
                }
                if (GlobFilter.isMediaStoreHidden(name)) continue
                if (e.isDirectory) {
                    if (filter.isExcluded(childRel, true)) {
                        ignored += childRel
                        continue
                    }
                    if (filter.isIncluded(childRel, true)) found += ScanItem(childRel, e)
                    if (filter.shouldDescend(childRel)) launch { walk(childRel) }
                } else {
                    if (filter.accepts(childRel, false)) found += ScanItem(childRel, e) else ignored += childRel
                }
            }
        }
    }
}
