package com.allsync.alerts

import com.allsync.data.model.Alert
import com.allsync.data.model.AlertSeverity
import com.allsync.data.model.AppPermission
import com.allsync.data.model.DashboardState
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.PermissionState
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.SyncInterval
import java.time.Duration
import java.time.LocalDateTime

/**
 * Les règles validées du tableau de bord (docs/spec/etape2.md §7) : ce qui est « à vérifier ». Fonction pure,
 * recalculée à chaque changement de données ; une alerte disparaît d'elle-même quand sa cause disparaît.
 */
object AlertRules {
    /** Stockage injoignable : alerte au-delà de ce délai, même si aucun job n'en a eu besoin. */
    val OFFLINE_ALERT_AFTER: Duration = Duration.ofHours(24)

    /** Espace libre sous ce seuil (part du total) : alerte. */
    const val LOW_SPACE_FRACTION = 0.05

    /** Synchros planifiées manquées avant alerte, et retard minimal : une journée loin du Wi-Fi ou du chargeur est normale. */
    const val MISSED_RUNS_ALERT = 2
    val MISSED_ALERT_AFTER: Duration = Duration.ofHours(24)

    /** Marge laissée à WorkManager (fenêtre de flexibilité, Doze) avant de compter une synchro comme manquée. */
    val SCHEDULE_GRACE: Duration = Duration.ofMinutes(30)

    /**
     * @param lastRuns dernière exécution terminée de chaque job (par id de job).
     * @param running ids des jobs en cours : leurs alertes d'échec et de planification attendent la fin.
     */
    fun compute(
        now: LocalDateTime,
        jobs: List<Job>,
        storages: List<Storage>,
        lastRuns: Map<Long, HistoryEntry>,
        permissions: PermissionState,
        running: Set<Long> = emptySet(),
    ): List<Alert> {
        val alerts = mutableListOf<Alert>()
        val byId = storages.associateBy { it.id }
        val activeJobs = jobs.filter { it.enabled }

        fun usedBy(storageId: Long) = jobs.filter { it.uses(storageId) }

        // Autorisations retirées alors que des jobs en ont besoin.
        val phoneJobs = activeJobs.filter { j -> listOf(j.local, j.remote).any { byId[it.storageId]?.isPhone == true } }
        if (!permissions.allFilesAccess && phoneJobs.isNotEmpty()) {
            alerts += Alert.PermissionRevoked(AppPermission.AllFilesAccess, phoneJobs.map { it.id })
        }
        val lanJobs = activeJobs.filter { j -> listOf(j.local, j.remote).any { byId[it.storageId]?.type?.isRemote == true } }
        if (!permissions.localNetwork && lanJobs.isNotEmpty()) {
            alerts += Alert.PermissionRevoked(AppPermission.LocalNetwork, lanJobs.map { it.id })
        }

        // Les alertes des stockages d'abord : un échec n'est caché que si l'une d'elles le dit déjà.
        for (s in storages) {
            val users = usedBy(s.id)
            when (s.status) {
                StorageStatus.Offline -> {
                    val since = s.offlineSince
                    val longOffline = since != null && Duration.between(since, now) >= OFFLINE_ALERT_AFTER
                    // « Un job en a besoin » : un job actif l'utilise et sa dernière synchro a échoué à cause de lui.
                    val needed = users.filter { j ->
                        j.enabled && (lastRuns[j.id]?.failure as? RunFailure.StorageUnreachable)?.storageId == s.id
                    }
                    if ((longOffline && users.isNotEmpty() || needed.isNotEmpty()) && s.alertIgnoredAt == null) {
                        alerts += Alert.StorageUnreachable(s.id, s.lastSeenAt, users.map { it.id })
                    }
                }
                StorageStatus.AuthError -> if (users.isNotEmpty()) alerts += Alert.StorageAuth(s.id)
                else -> Unit
            }
            val free = s.freeBytes
            val total = s.totalBytes
            if (free != null && total != null && total > 0 && users.isNotEmpty() &&
                free.toDouble() / total < LOW_SPACE_FRACTION
            ) {
                alerts += Alert.LowSpace(s.id, free, total)
            }
        }
        for (job in jobs) {
            // Un job à recréer ne tourne plus : c'est la seule chose à en dire.
            val invalid = job.invalidReason
            if (invalid != null) {
                alerts += Alert.JobInvalid(job.id, invalid)
                continue
            }
            if (job.pendingConflicts > 0) alerts += Alert.Conflicts(job.id, job.pendingConflicts)
            if (job.id in running) continue
            // Tranchés mais pas appliqués : les deux versions sont toujours en place, rien n'est « à jour ».
            if (job.pendingConflicts == 0 && job.choicesToApply > 0) alerts += Alert.ChoicesToApply(job.id, job.choicesToApply)
            val last = lastRuns[job.id]
            if (last != null && last.runId == job.lastRunId) {
                when {
                    last.outcome == RunOutcome.Failed && !coveredByStorageAlert(last.failure, alerts, storages) ->
                        alerts += Alert.RunFailed(job.id, last.runId, last.failure, last.at)
                    last.outcome != RunOutcome.Failed && last.errors > 0 ->
                        alerts += Alert.FilesNotCopied(job.id, last.runId, last.errors, last.mainErrorKind)
                }
            }
            missedRuns(now, job)?.let { alerts += it }
        }

        return alerts.sortedWith(compareBy<Alert> { it.priority }.thenBy { it.key })
    }

    /**
     * Un échec dû à un stockage injoignable ou refusant l'identification est déjà dit par l'alerte du stockage, si
     * elle est bien affichée (ses conditions remplies). Ignorée, elle l'est avec les échecs qu'elle cachait, sinon
     * « Ignorer » ne ferait que changer le texte de l'alerte ; elle revient quand le stockage a répondu puis disparu.
     */
    private fun coveredByStorageAlert(failure: RunFailure?, alerts: List<Alert>, storages: List<Storage>): Boolean = when (failure) {
        is RunFailure.StorageUnreachable ->
            alerts.any { it is Alert.StorageUnreachable && it.storageId == failure.storageId } ||
                storages.any { it.id == failure.storageId && it.status == StorageStatus.Offline && it.alertIgnoredAt != null }
        is RunFailure.AuthRejected -> alerts.any { it is Alert.StorageAuth && it.storageId == failure.storageId }
        else -> false
    }

    /**
     * Synchros planifiées manquées : à partir de l'heure prévue, chaque intervalle écoulé (plus la marge) sans exécution
     * en compte une. L'heure prévue est [Job.nextRunAt], repoussée à un intervalle après la dernière exécution, même
     * lancée à la main. Rien avant [MISSED_ALERT_AFTER] : un job « Wi-Fi uniquement » ou « en charge » attend ses
     * conditions, ce n'est pas une panne.
     */
    fun missedRuns(now: LocalDateTime, job: Job): Alert.MissedSchedule? {
        if (!job.enabled || !job.triggers.scheduled) return null
        val planned = job.nextRunAt ?: return null
        val interval = if (job.triggers.dailyAt != null) SyncInterval.Daily.minutes else job.triggers.interval.minutes
        val expected = job.lastRunAt?.plusMinutes(interval)?.takeIf { it.isAfter(planned) } ?: planned
        val late = Duration.between(expected, now)
        if (late < MISSED_ALERT_AFTER) return null
        val missed = 1 + ((late - SCHEDULE_GRACE).toMinutes() / interval).toInt()
        return if (missed >= MISSED_RUNS_ALERT) Alert.MissedSchedule(job.id, missed, expected) else null
    }

    /**
     * La gravité d'une alerte. Problème (rouge) : une synchro en échec, un stockage injoignable (règle des 24 h ou
     * dont un job a besoin) ou qui refuse l'identification, l'accès à tous les fichiers retiré, un stockage à moins de
     * 5 % d'espace libre. Tout le reste est un léger souci (orange) : conflits à trancher ou tranchés mais pas encore
     * appliqués, fichiers non copiés alors que la synchro a réussi, synchros planifiées manquées, job à recréer, autres
     * autorisations retirées.
     */
    fun severity(alert: Alert): AlertSeverity = when (alert) {
        is Alert.RunFailed, is Alert.StorageUnreachable, is Alert.StorageAuth, is Alert.LowSpace -> AlertSeverity.Problem
        is Alert.PermissionRevoked ->
            if (alert.permission == AppPermission.AllFilesAccess) AlertSeverity.Problem else AlertSeverity.Warning
        is Alert.Conflicts, is Alert.ChoicesToApply, is Alert.FilesNotCopied, is Alert.MissedSchedule,
        is Alert.JobInvalid,
        -> AlertSeverity.Warning
    }

    /** Rouge s'il y a au moins un problème, orange s'il y a au moins une alerte, vert sinon. */
    fun state(alerts: List<Alert>): DashboardState = when {
        alerts.any { severity(it) == AlertSeverity.Problem } -> DashboardState.Problem
        alerts.isNotEmpty() -> DashboardState.Warning
        else -> DashboardState.Ok
    }

    /** Les alertes de la feuille « À vérifier » : les problèmes d'abord, puis par [Alert.priority]. */
    fun bySeverity(alerts: List<Alert>): List<Alert> =
        alerts.sortedWith(compareByDescending<Alert> { severity(it) }.thenBy { it.priority }.thenBy { it.key })

    /**
     * Le tableau de bord complet.
     *
     * @param lastRunByJob dernière exécution de chaque job ; par défaut, lue dans [history] (qui peut être plafonné).
     */
    fun summary(
        now: LocalDateTime,
        jobs: List<Job>,
        storages: List<Storage>,
        history: List<HistoryEntry>,
        permissions: PermissionState,
        running: Set<Long> = emptySet(),
        lastRunByJob: Map<Long, HistoryEntry>? = null,
    ): DashboardSummary {
        val lastRuns = lastRunByJob ?: HashMap<Long, HistoryEntry>().also { m -> for (e in history) m.putIfAbsent(e.jobId, e) }
        val alerts = compute(now, jobs, storages, lastRuns, permissions, running)
        return DashboardSummary(
            jobsTotal = jobs.size,
            alerts = alerts,
            state = state(alerts),
            lastSyncAt = history.firstOrNull { it.outcome != RunOutcome.Failed }?.at,
        )
    }
}
