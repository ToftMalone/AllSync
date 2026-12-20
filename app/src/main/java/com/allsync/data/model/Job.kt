package com.allsync.data.model

import java.time.LocalDateTime

/** Un bout d'un job : un dossier d'un stockage. */
data class Endpoint(val storageId: Long, val path: String)

/** Les trois modes du brief (Nouveau job, étape 2). */
enum class SyncMode {
    /** La destination devient une copie exacte de la source (suppressions comprises). */
    Miroir,

    /** Les changements vont dans les deux sens. */
    Bidirectionnel,

    /** Copie seulement, rien n'est jamais supprimé. */
    Sauvegarde,
}

/** Intervalle d'une synchro planifiée (minimum 15 min, limite de WorkManager). */
enum class SyncInterval(val minutes: Long) {
    Every15Minutes(15),
    Hourly(60),
    Every6Hours(360),
    Daily(1440),
}

/** Quand synchroniser (Nouveau job, étape 2). */
data class Triggers(
    /** Planifier, à l'intervalle [interval]. */
    val scheduled: Boolean = true,
    val interval: SyncInterval = SyncInterval.Hourly,
    /** Jamais en données mobiles. */
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    /** À chaque nouveau fichier dans la source (« À chaque nouvelle photo » pour DCIM). */
    val onNewFile: Boolean = false,
)

/** Filtres glob : `/` final = dossier ; liste d'inclusion vide = tout. */
data class Filters(
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
)

/** « En cas de conflit » (Nouveau job, étape 3). */
enum class ConflictPolicy { Ask, NewestWins, SourceWins, DestinationWins, KeepBoth }

/** « Notifier à la fin ». */
enum class NotifyWhen { Never, OnError, Always }

/** Options du job (Nouveau job, étape 3). */
data class JobOptions(
    val conflictPolicy: ConflictPolicy = ConflictPolicy.Ask,
    /** Anciennes versions gardées dans `.allsync/` côté destination (0 = aucune). */
    val keepVersions: Int = 5,
    /** Comparer par empreinte SHA-256 (plus lent mais exact). */
    val compareByHash: Boolean = false,
    val notify: NotifyWhen = NotifyWhen.OnError,
)

/** État d'un job, qui décide de sa puce sur l'Accueil et de l'écran ouvert en le touchant. */
enum class JobStatus {
    /** Jamais lancé. */
    Idle,

    /** Dernière synchro réussie. */
    Ok,

    /** Synchro en cours (voir `AllSyncRepository.runs`). */
    Running,

    /** Des conflits attendent une décision. */
    Conflicts,

    /** Dernière synchro en échec. */
    Failed,
}

/**
 * Un job de synchronisation.
 *
 * @property lastRunId exécution affichée dans « Dernière synchro » (id de la ligne d'historique).
 * @property nextRunAt prochaine synchro planifiée.
 */
data class Job(
    val id: Long,
    val name: String,
    val source: Endpoint,
    val destination: Endpoint,
    val mode: SyncMode,
    val triggers: Triggers = Triggers(),
    val filters: Filters = Filters(),
    val options: JobOptions = JobOptions(),
    val status: JobStatus = JobStatus.Idle,
    val lastRunAt: LocalDateTime? = null,
    val lastRunId: Long? = null,
    val pendingConflicts: Int = 0,
    val nextRunAt: LocalDateTime? = null,
    /** Faux après « Désactiver » (menu ⋮ du Détail) : plus de planification ni de déclencheur, le bouton reste. */
    val enabled: Boolean = true,
) {
    fun endpoint(side: Side): Endpoint = if (side == Side.Source) source else destination

    /**
     * Le côté qui donne sa couleur, sa forme et son icône au job (SPEC 10.A, Q4) : le stockage distant, c'est-à-dire
     * le côté qui n'est pas le téléphone (la destination si les deux le sont).
     */
    fun accentEndpoint(storages: Map<Long, Storage>): Endpoint =
        if (storages[source.storageId]?.isPhone == false && storages[destination.storageId]?.isPhone != false) source
        else destination
}

/**
 * Le job en cours de préparation dans l'assistant « Nouveau job » (ou en modification). Les écrans 1 à 3 et Dossier
 * le lisent et le modifient dans `MainViewModel.draft`.
 */
data class JobDraft(
    /** Job modifié, null pour un nouveau job. */
    val editJobId: Long? = null,
    val name: String = "",
    val source: Endpoint? = null,
    val destination: Endpoint? = null,
    val mode: SyncMode = SyncMode.Sauvegarde,
    val triggers: Triggers = Triggers(),
    val filters: Filters = Filters(),
    val options: JobOptions = JobOptions(),
) {
    fun endpoint(side: Side): Endpoint? = if (side == Side.Source) source else destination

    fun withEndpoint(side: Side, endpoint: Endpoint?): JobDraft =
        if (side == Side.Source) copy(source = endpoint) else copy(destination = endpoint)

    /** Inverse source et destination (bouton « Inverser »). */
    fun swapped(): JobDraft = copy(source = destination, destination = source)

    /** Assez rempli pour être enregistré : un nom, une source et une destination. */
    val isComplete: Boolean get() = name.isNotBlank() && source != null && destination != null

    companion object {
        fun from(job: Job) = JobDraft(
            editJobId = job.id, name = job.name, source = job.source, destination = job.destination,
            mode = job.mode, triggers = job.triggers, filters = job.filters, options = job.options,
        )
    }
}
