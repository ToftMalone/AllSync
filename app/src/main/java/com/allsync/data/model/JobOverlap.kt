package com.allsync.data.model

import com.allsync.storage.StoragePaths
import com.allsync.sync.GlobFilter

/**
 * Un autre job dont le dossier est le même qu'un dossier du job enregistré, dedans, ou le contient, et où l'un des deux
 * peut supprimer des fichiers de l'autre (docs/spec/etape2.md §5.3).
 *
 * @property folder le dossier partagé (le plus profond des deux).
 * @property deletes le job enregistré peut supprimer des fichiers de [other] ; [deleted] : l'inverse.
 */
data class JobOverlap(val other: Job, val side: Side, val folder: Endpoint, val deletes: Boolean, val deleted: Boolean)

/** Les dossiers que ce job partage dangereusement avec [others]. */
fun Job.overlaps(others: List<Job>, storages: List<Storage>): List<JobOverlap> {
    val byId = storages.associateBy { it.id }
    return others.filter { it.id != id && it.isValid }.flatMap { other ->
        Side.entries.mapNotNull { side ->
            val deletes = canDeleteFilesOf(other, side)
            val deleted = other.canDeleteFilesOf(this, side)
            if (!deletes && !deleted) return@mapNotNull null
            val folder = sharedFolder(this, other, side, byId) ?: return@mapNotNull null
            JobOverlap(other, side, folder, deletes, deleted)
        }
    }
}

/**
 * Dans un dossier commun du côté [side], ce job peut supprimer des fichiers de [other]. Un miroir y supprime tout ce qu'il
 * ne connaît pas, « … puis supprimer » tout ce qu'il a copié. À double sens ne reporte que des suppressions voulues : sans
 * risque pour un job « … uniquement » qui ne fait que lire ce dossier.
 */
private fun Job.canDeleteFilesOf(other: Job, side: Side): Boolean = when {
    method.isMirror -> method.receivesOn(side)
    method.deletesAfterTransfer -> !method.receivesOn(side)
    method == SyncMethod.TwoWay -> other.method.canDelete || other.method.receivesOn(side)
    else -> false
}

private fun SyncMethod.receivesOn(side: Side): Boolean = if (side == Side.Local) receivesOnPhone else sendsFromPhone

/** Le dossier commun aux deux jobs du côté [side], null s'il n'y en a pas ou si les filtres l'écartent. */
private fun sharedFolder(a: Job, b: Job, side: Side, storages: Map<Long, Storage>): Endpoint? {
    val placeA = place(a.endpoint(side), storages) ?: return null
    val placeB = place(b.endpoint(side), storages) ?: return null
    if (placeA.server != placeB.server) return null
    val (outer, inner) = if (placeA.path.size <= placeB.path.size) a to b else b to a
    val (outerPath, innerPath) = if (outer === a) placeA.path to placeB.path else placeB.path to placeA.path
    if (innerPath.subList(0, outerPath.size) != outerPath) return null
    // Le job du dessus n'entre pas dans ce sous-dossier : exclu par ses filtres, ou dossier interne d'AllSync.
    val below = innerPath.drop(outerPath.size).joinToString("/")
    if (below.isNotEmpty()) {
        // Sans tenir compte de la casse, comme le moteur : le téléphone est toujours l'un des deux côtés.
        val filter = GlobFilter(outer.filters.include, outer.filters.exclude, caseInsensitive = true)
        if (GlobFilter.isAlwaysSkipped(below) || !filter.shouldDescend(below)) return null
    }
    return inner.endpoint(side)
}

/** Un dossier, comparable d'un stockage à l'autre : le serveur, puis chaque nom depuis la racine de ce serveur. */
private class Place(val server: List<Any?>, val path: List<String>)

private fun place(endpoint: Endpoint, storages: Map<Long, Storage>): Place? {
    val s = storages[endpoint.storageId] ?: return null
    // Partage SMB ou dossier de base : il fait partie du chemin.
    val full = s.share.orEmpty().trim().replace('\\', '/') + "/" + endpoint.path
    // Même règle que StorageCapabilities.caseInsensitive : le téléphone et SMB ne distinguent pas les majuscules.
    val caseInsensitive = s.isPhone || s.type == StorageType.SMB
    return Place(
        server = if (s.isPhone) listOf(s.type) else listOf(s.type, s.host?.trim()?.lowercase(), s.port ?: s.type.defaultPort),
        path = full.split('/').filter { it.isNotEmpty() && it != "." }
            .map { StoragePaths.matchKey(it, caseInsensitive) },
    )
}
