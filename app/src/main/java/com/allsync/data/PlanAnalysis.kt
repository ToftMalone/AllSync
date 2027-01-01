package com.allsync.data

import com.allsync.data.db.toLocalDateTime
import com.allsync.data.model.Analysis
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.RenamedFile
import com.allsync.data.model.SyncEffectsBuilder
import com.allsync.data.model.SyncMethod
import com.allsync.sync.ActionType
import com.allsync.sync.PlannedAction
import com.allsync.sync.SyncPlan
import com.allsync.storage.StoragePaths
import java.time.Duration

/** Ce que l'écran Analyse montre du plan : chaque fichier, avec ce que la synchro en fera. */
internal fun SyncPlan.toAnalysis(method: SyncMethod, localRoot: String, remoteRoot: String): Analysis {
    // Les conflits, même déjà tranchés, sont montrés à part : leur choix peut encore changer.
    val files = actions.filter { !it.isDirectory && it.key !in conflictKeys }
    val effects = SyncEffectsBuilder(method)
    val planned = files.count { a ->
        effects.add(a.type, a.path, a.source != null, a.source?.size, a.destination != null, a.destination?.size, a.alreadyCopied)
    }
    fun renamed(type: ActionType, root: String) = files.filter { it.type == type }.map { it.renamed(root) }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.newPath })
    val againstFolder = actions.filter { a ->
        a.type == ActionType.Conflict && a.source != null && a.destination != null && a.source.isDirectory != a.destination.isDirectory
    }.map { it.path }.toSet()
    return Analysis(
        jobId = jobId,
        method = method,
        comparedFiles = compared,
        duration = Duration.ofMillis(durationMs),
        conflicts = if (againstFolder.isEmpty()) conflicts else conflicts.map { it.copy(fileAgainstFolder = it.fileName in againstFolder) },
        identical = identical,
        planned = effects.build(),
        plannedFiles = planned,
        renamedOnRemote = renamed(ActionType.RenameOnDestination, remoteRoot),
        renamedOnLocal = renamed(ActionType.RenameOnSource, localRoot),
        ignored = ignoredFiles.sortedWith(compareBy<IgnoredFile, String>(String.CASE_INSENSITIVE_ORDER) { it.path }),
        createdAt = createdAt.toLocalDateTime(),
        emptiedSides = emptiedSides,
    )
}

/** L'ancien fichier, là où il sera renommé : son chemin dans le dossier [root] du job. */
private fun PlannedAction.renamed(root: String): RenamedFile {
    val entry = checkNotNull(old).entry
    return RenamedFile(StoragePaths.relativize(root, entry.path) ?: entry.path.trimStart('/'), path)
}
