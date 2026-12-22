package com.allsync.sync

import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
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
    private val maxEntries: Int = MAX_ENTRIES,
    private val onEntry: () -> Unit = {},
) {
    private val permits = Semaphore(parallelism.coerceAtLeast(1))
    private val found = ConcurrentLinkedQueue<ScanItem>()
    private val ignored = ConcurrentLinkedQueue<String>()
    private val leftovers = ConcurrentLinkedQueue<ScanItem>()
    private val unreadable = ConcurrentLinkedQueue<String>()

    private val notFollowed = ConcurrentLinkedQueue<String>()
    private val undecodable = ConcurrentLinkedQueue<String>()
    private val folders = ConcurrentLinkedQueue<String>()
    private val swapDirs = ConcurrentLinkedQueue<SwapDir>()
    private val aliases = ConcurrentHashMap<String, String>()
    private val seen = AtomicInteger()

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
        val realFolders = HashMap<String, String>()
        folders.sorted().forEach { realFolders.putIfAbsent(StoragePaths.matchKey(it, caseInsensitive), it) }
        return SideScan(
            items = items,
            ignored = ignored.map { StoragePaths.matchKey(it, caseInsensitive) }.toSet(),
            leftovers = leftovers.toList(),
            duplicates = duplicates,
            unreadable = unreadable.toList(),
            notFollowed = notFollowed.toSet(),
            undecodable = undecodable.toSet(),
            folders = realFolders,
            swapDirs = swapDirs.toList(),
            aliases = aliases.toMap(),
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
                if (seen.incrementAndGet() > maxEntries) throw tooBig("plus de $maxEntries éléments")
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
                    else if (name.startsWith(GlobFilter.SWAP_PREFIX)) swapDirs += SwapDir(childRel, swapContent(childRel))
                    continue
                }
                if (GlobFilter.isMediaStoreHidden(name)) continue
                e.alias?.let { aliases[childRel] = StoragePaths.join(shownAs(rel), it).trimStart('/') }
                if (e.isDirectory) {
                    // Arbre qui boucle ou inventé par le serveur : tout s'arrête (surtout pas une liste incomplète).
                    if (childRel.count { it == '/' } >= MAX_DEPTH || childRel.length > MAX_PATH) throw tooBig(childRel.take(200))
                    folders += childRel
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

    /** Le chemin que le serveur montrait pour [rel], tous ses dossiers compris. */
    private fun shownAs(rel: String): String {
        var end = rel.length
        while (end > 0) {
            val dir = rel.substring(0, end)
            aliases[dir]?.let { return it + rel.substring(end) }
            end = rel.lastIndexOf('/', end - 1)
        }
        return rel
    }

    /** Ce que contient un dossier d'échange : vide s'il vient de disparaître, null s'il ne se lit pas. */
    private suspend fun swapContent(rel: String): List<RemoteEntry>? = try {
        permits.withPermit { client.list(StoragePaths.join(root, rel)) }
            .takeIf { l -> l.none { it.isDirectory || it.skipped != null } }
    } catch (e: StorageException) {
        if (e.error.connectionLevel) throw e
        if (e.error is StorageError.NotFound) emptyList() else null
    }

    private fun tooBig(what: String) = StorageException(StorageError.Unsupported("parcours abandonné, dossier trop grand ou en boucle : $what"))

    companion object {
        /** Dossiers imbriqués au plus, et longueur d'un chemin relatif : bien au-delà d'un vrai classement. */
        const val MAX_DEPTH = 100
        const val MAX_PATH = 4096

        /** Éléments par côté : au-delà, la mémoire du téléphone ne suffirait plus. */
        const val MAX_ENTRIES = 1_000_000
    }
}
