package com.allsync.sync

import com.allsync.data.model.IgnoredFile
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Parcours récursif d'un côté (docs/spec/etape2.md §5.1, étape 4). Saute les éléments internes d'AllSync et ce que les
 * filtres excluent. Une erreur de connexion (ou sur la racine) arrête tout : on ne prend **jamais** une liste
 * incomplète pour la vérité (elle ferait supprimer en face). Un sous-dossier illisible (droits, erreur qui reste après
 * les nouveaux essais de [retryDelaysMs]) est noté dans [SideScan] et tout ce qu'il contient est laissé de côté des deux
 * côtés ; de même pour un dossier supprimé pendant le parcours, un lien non suivi, un nom illisible
 * ([com.allsync.storage.RemoteEntry.skipped]) ou un dossier fermé à toutes les apps.
 */
internal class Scanner(
    private val client: StorageClient,
    private val root: String,
    private val filter: GlobFilter,
    private val caseInsensitive: Boolean,
    parallelism: Int,
    private val maxEntries: Int = MAX_ENTRIES,
    private val retryDelaysMs: List<Long> = emptyList(),
    /** Dossiers de ce stockage (chemins absolus) que personne ne peut lire : inconnus d'office, sans être signalés. */
    closed: Set<String> = emptySet(),
    private val onEntry: () -> Unit = {},
) {
    private val permits = Semaphore(parallelism.coerceAtLeast(1))
    private val found = ConcurrentLinkedQueue<ScanItem>()
    private val ignored = ConcurrentLinkedQueue<IgnoredFile>()
    private val leftovers = ConcurrentLinkedQueue<ScanItem>()
    private val unreadable = ConcurrentHashMap<String, StorageError>()
    private val notFollowed = ConcurrentLinkedQueue<String>()
    private val undecodable = ConcurrentLinkedQueue<String>()
    private val folders = ConcurrentLinkedQueue<String>()
    private val swapDirs = ConcurrentLinkedQueue<SwapDir>()
    private val aliases = ConcurrentHashMap<String, String>()
    private val seen = AtomicInteger()
    private val retries = AtomicInteger()
    private val closedRels = closed.mapNotNull { StoragePaths.relativize(root, it) }.filter { it.isNotEmpty() }

    suspend fun scan(): SideScan {
        // Même s'ils ne sont pas dans la liste : absents, ils passeraient pour supprimés.
        notFollowed += closedRels
        walk("", isRoot = true)
        val items = HashMap<String, ScanItem>()
        val twins = HashMap<String, MutableList<ScanItem>>()
        found.sortedBy { it.rel }.forEach { item ->
            val key = StoragePaths.matchKey(item.rel, caseInsensitive)
            items.putIfAbsent(key, item)?.let { first -> twins.getOrPut(key) { mutableListOf(first) } += item }
        }
        val realFolders = HashMap<String, String>()
        folders.sorted().forEach { realFolders.putIfAbsent(StoragePaths.matchKey(it, caseInsensitive), it) }
        return SideScan(
            items = items,
            ignored = ignored.associateBy { StoragePaths.matchKey(it.path, caseInsensitive) },
            leftovers = leftovers.toList(),
            twins = twins,
            unreadable = unreadable.toMap(),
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
            listing(abs)
        } catch (e: StorageException) {
            if (isRoot || e.error.connectionLevel) throw e
            // Supprimé depuis la liste de son parent : inconnu cette fois (surtout pas vide), mais ce n'est pas une erreur.
            if (e.error is StorageError.NotFound && !stillListed(rel)) notFollowed += rel else unreadable[rel] = e.error
            return
        }
        coroutineScope {
            for (e in entries) {
                val name = nameOf(e)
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
                        ignored += IgnoredFile(childRel, isDirectory = true, sizeBytes = null)
                        continue
                    }
                    if (closedRels.any { it.equals(childRel, ignoreCase = true) }) continue
                    if (filter.isIncluded(childRel, true)) found += ScanItem(childRel, e)
                    if (filter.shouldDescend(childRel)) launch { walk(childRel) }
                } else {
                    if (filter.accepts(childRel, false)) found += ScanItem(childRel, e)
                    else ignored += IgnoredFile(childRel, isDirectory = false, sizeBytes = e.size)
                }
            }
        }
    }

    private fun nameOf(e: RemoteEntry) = e.name.ifEmpty { StoragePaths.name(e.path) }

    /** La liste de [abs], redemandée après une erreur passagère ; les autres dossiers avancent pendant l'attente. */
    private suspend fun listing(abs: String): List<RemoteEntry> {
        var tries = 0
        while (true) {
            try {
                return permits.withPermit { client.list(abs) }
            } catch (e: StorageException) {
                if (e.error.connectionLevel || !e.error.transient || tries >= retryDelaysMs.size) throw e
                if (retries.incrementAndGet() > MAX_RETRIES) throw e
            }
            delay(retryDelaysMs[tries++])
        }
    }

    /**
     * Le dossier parent montre encore le dossier [rel] : il existe, c'est le serveur qui ne sait pas l'ouvrir. Parent
     * introuvable aussi : on remonte ; jusqu'à la racine du job, tout s'arrête (son disque a pu être débranché).
     */
    private suspend fun stillListed(rel: String): Boolean {
        val name = rel.substringAfterLast('/')
        val parent = rel.substringBeforeLast('/', "")
        return try {
            listing(StoragePaths.join(root, parent)).any { it.isDirectory && nameOf(it) == name }
        } catch (e: StorageException) {
            when {
                e.error.connectionLevel -> throw e
                e.error !is StorageError.NotFound -> true
                parent.isEmpty() -> throw e
                else -> stillListed(parent)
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
        listing(StoragePaths.join(root, rel))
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

        /** Nouveaux essais au plus par parcours : un serveur qui refuse tous ses dossiers ne le fait pas durer des heures. */
        const val MAX_RETRIES = 20
    }
}
