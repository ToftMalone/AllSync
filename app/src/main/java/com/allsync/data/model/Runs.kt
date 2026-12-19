package com.allsync.data.model

import java.time.Duration
import java.time.LocalDateTime

/** Ce qui est arrivé à un fichier pendant une synchro (liste « Activité »). */
enum class ActivityDirection { Sent, Received, Unchanged, Conflict }

data class ActivityItem(
    val id: Long,
    val fileName: String,
    val direction: ActivityDirection,
    val sizeBytes: Long,
) {
    val kind: FileKind get() = FileKind.of(fileName)
}

/**
 * Une synchro en cours (Synchro en cours, hero de l'Accueil).
 *
 * @property sourceFiles nombre de fichiers de la source (« 1 248 fichiers ») et [sourceBytes] leur taille ;
 *   [destinationBytes] taille côté destination.
 * @property activity derniers fichiers traités, le plus récent en premier.
 */
data class SyncRun(
    val runId: Long,
    val jobId: Long,
    val startedAt: LocalDateTime,
    val totalFiles: Int,
    val doneFiles: Int,
    val sentFiles: Int,
    val receivedFiles: Int,
    val conflicts: Int,
    val bytesPerSecond: Long,
    val sourceFiles: Int,
    val sourceBytes: Long,
    val destinationBytes: Long,
    val paused: Boolean = false,
    val activity: List<ActivityItem> = emptyList(),
) {
    /** Avancement 0..1. */
    val fraction: Float get() = if (totalFiles == 0) 1f else doneFiles.toFloat() / totalFiles

    /** Avancement en pour cent, arrondi vers le bas (« 62 % »). */
    val percent: Int get() = (fraction * 100).toInt().coerceIn(0, 100)
}

/** Issue d'une synchro passée. */
enum class RunOutcome { Success, Conflicts, Failed }

/** Pourquoi une synchro a échoué (le texte vient des ressources, pas des données). */
sealed interface RunFailure {
    /** Stockage injoignable (« NAS injoignable, nouvel essai à 09:12 »). */
    data class StorageUnreachable(val storageId: Long) : RunFailure

    /** Identifiants refusés. */
    data class AuthRejected(val storageId: Long) : RunFailure
}

/**
 * Une ligne d'historique, et le résultat d'une synchro (Synchro terminée).
 *
 * @property at fin de la synchro.
 * @property automatic lancée par une planification ou un déclencheur, pas à la main.
 * @property retryAt nouvel essai prévu après un échec.
 */
data class HistoryEntry(
    val runId: Long,
    val jobId: Long,
    val at: LocalDateTime,
    val duration: Duration,
    val outcome: RunOutcome,
    val automatic: Boolean = false,
    val sent: Int = 0,
    val sentBytes: Long = 0,
    val received: Int = 0,
    val receivedBytes: Long = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val unchanged: Int = 0,
    val failure: RunFailure? = null,
    val retryAt: LocalDateTime? = null,
    val nextRunAt: LocalDateTime? = null,
) {
    /** Fichiers transférés (« 296 fichiers »). */
    val files: Int get() = sent + received

    /** Volume transféré (« 408 Mo »). */
    val bytes: Long get() = sentBytes + receivedBytes
}

/** Une synchro vient de se terminer ([runId] = sa ligne d'historique). */
data class FinishedRun(val jobId: Long, val runId: Long)
