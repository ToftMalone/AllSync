package com.allsync.alerts

import com.allsync.data.model.Alert
import com.allsync.data.model.AlertSeverity
import com.allsync.data.model.AppPermission
import com.allsync.data.model.DashboardState
import com.allsync.data.model.Endpoint
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.PermissionState
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.Triggers
import java.time.Duration
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertRulesTest {
    private val now = LocalDateTime.of(2026, 12, 20, 21, 30)
    private val phone = Storage(1, StorageType.PHONE, "Téléphone", status = StorageStatus.Online)
    private val nas = Storage(2, StorageType.SMB, "NAS", host = "nas", status = StorageStatus.Online)
    private val ftp = Storage(3, StorageType.FTP, "Serveur FTP", host = "ftp", status = StorageStatus.Online)

    private fun job(id: Long, dst: Storage, lastRunId: Long? = null, conflicts: Int = 0, next: LocalDateTime? = null) = Job(
        id = id, name = "J$id", remote = Endpoint(dst.id, "/"), local = Endpoint(1, "/DCIM"),
        method = SyncMethod.SendOnly, lastRunId = lastRunId, pendingConflicts = conflicts, nextRunAt = next,
        triggers = Triggers(scheduled = true, interval = SyncInterval.Hourly),
    )

    private fun run(id: Long, jobId: Long, outcome: RunOutcome, errors: Int = 0, failure: RunFailure? = null) = HistoryEntry(
        runId = id, jobId = jobId, at = now.minusMinutes(8), duration = Duration.ofSeconds(30), outcome = outcome,
        errors = errors, failure = failure, mainErrorKind = if (errors > 0) FileErrorKind.AccessDenied else null,
    )

    @Test
    fun `tout va bien`() {
        val jobs = listOf(job(1, nas, lastRunId = 10, next = now.plusMinutes(40)))
        val s = AlertRules.summary(now, jobs, listOf(phone, nas), listOf(run(10, 1, RunOutcome.Success)), PermissionState())
        assertTrue(s.alerts.isEmpty())
        assertEquals(DashboardState.Ok, s.state)
    }

    @Test
    fun `les trois alertes de la maquette`() {
        val offlineFtp = ftp.copy(status = StorageStatus.Offline, offlineSince = now.minusDays(3), lastSeenAt = now.minusDays(3))
        val jobs = listOf(
            job(1, nas, lastRunId = 10),
            job(4, offlineFtp, lastRunId = 40, conflicts = 2),
        )
        val history = listOf(run(10, 1, RunOutcome.Success, errors = 12), run(40, 4, RunOutcome.Conflicts))
        val alerts = AlertRules.compute(now, jobs, listOf(phone, nas, offlineFtp), history.associateBy { it.jobId }, PermissionState())
        assertEquals(
            listOf("conflicts:4", "not-copied:1", "storage-offline:3"),
            alerts.map { it.key },
        )
        assertEquals(12, (alerts[1] as Alert.FilesNotCopied).count)
    }

    @Test
    fun `un job v0_1 a recreer est une alerte, et seulement celle-la`() {
        val invalid = job(5, ftp, lastRunId = 50, conflicts = 3).copy(
            local = Endpoint(nas.id, "/archives"), enabled = false, invalidReason = JobInvalidReason.BothRemote,
        )
        val history = listOf(run(50, 5, RunOutcome.Failed, failure = RunFailure.StorageUnreachable(3)))
        val s = AlertRules.summary(now, listOf(invalid), listOf(phone, nas, ftp), history, PermissionState())
        assertEquals(listOf("invalid:5"), s.alerts.map { it.key })
        assertEquals(JobInvalidReason.BothRemote, (s.alerts.single() as Alert.JobInvalid).reason)
    }

    @Test
    fun `stockage hors ligne depuis peu et dont personne n'a eu besoin, ou ignore`() {
        val off = ftp.copy(status = StorageStatus.Offline, offlineSince = now.minusHours(2))
        val jobs = listOf(job(4, off))
        assertTrue(AlertRules.compute(now, jobs, listOf(phone, off), emptyMap(), PermissionState()).isEmpty())
        val needed = mapOf(4L to run(40, 4, RunOutcome.Failed, failure = RunFailure.StorageUnreachable(3)))
        assertEquals(listOf("storage-offline:3"), AlertRules.compute(now, jobs.map { it.copy(lastRunId = 40) }, listOf(phone, off), needed, PermissionState()).map { it.key })
        // Ignorée : l'échec de la synchro, dû à ce stockage, ne prend pas sa place.
        val ignored = off.copy(alertIgnoredAt = now)
        fun after(s: Storage, runs: Map<Long, HistoryEntry>) =
            AlertRules.compute(now, jobs.map { it.copy(lastRunId = 40) }, listOf(phone, s), runs, PermissionState()).map { it.key }
        assertEquals(emptyList<String>(), after(ignored, needed))
        // Un échec d'une autre cause, ou d'un autre stockage, reste dit.
        assertEquals(listOf("failed:4"), after(ignored, mapOf(4L to run(40, 4, RunOutcome.Failed, failure = RunFailure.Unexpected("x")))))
        assertEquals(listOf("failed:4"), after(ignored, mapOf(4L to run(40, 4, RunOutcome.Failed, failure = RunFailure.StorageUnreachable(9)))))
    }

    @Test
    fun `l'echec d'un job desactive n'est pas cache par une alerte de stockage absente`() {
        val off = ftp.copy(status = StorageStatus.Offline, offlineSince = now.minusHours(2))
        val disabled = job(4, off, lastRunId = 40).copy(enabled = false)
        val failed = mapOf(4L to run(40, 4, RunOutcome.Failed, failure = RunFailure.StorageUnreachable(3)))
        val alerts = AlertRules.compute(now, listOf(disabled), listOf(phone, off), failed, PermissionState())
        assertEquals(listOf("failed:4"), alerts.map { it.key })
    }

    @Test
    fun `autorisations, espace et planification manquee`() {
        val full = nas.copy(freeBytes = 4, totalBytes = 100)
        val jobs = listOf(job(1, full, next = now.minusHours(26)))
        val alerts = AlertRules.compute(now, jobs, listOf(phone, full), emptyMap(), PermissionState(allFilesAccess = false))
        assertEquals(listOf("permission:AllFilesAccess", "low-space:2", "missed:1"), alerts.map { it.key })
        assertEquals(AppPermission.AllFilesAccess, (alerts[0] as Alert.PermissionRevoked).permission)
    }

    @Test
    fun `conflits tranches mais pas appliques - toujours un souci`() {
        val decided = job(4, nas, lastRunId = 40).copy(choicesToApply = 2)
        val history = mapOf(4L to run(40, 4, RunOutcome.Conflicts))
        fun keys(j: Job, running: Set<Long> = emptySet()) =
            AlertRules.compute(now, listOf(j), listOf(phone, nas), history, PermissionState(), running).map { it.key }
        assertEquals(listOf("choices:4"), keys(decided))
        // Encore un à trancher : c'est lui qu'on dit. En cours : la synchro les applique.
        assertEquals(listOf("conflicts:4"), keys(decided.copy(pendingConflicts = 1)))
        assertEquals(emptyList<String>(), keys(decided, running = setOf(4)))
    }

    @Test
    fun `synchros manquees - deux au moins, et un jour de retard`() {
        fun missed(late: Duration, interval: SyncInterval = SyncInterval.Hourly, lastRunAt: LocalDateTime? = null, triggers: Triggers = Triggers()) =
            AlertRules.missedRuns(
                now,
                job(1, nas, next = now.minus(late)).copy(lastRunAt = lastRunAt, triggers = triggers.copy(scheduled = true, interval = interval)),
            )
        // Une journée hors du Wi-Fi ou loin du chargeur : ses synchros attendent, rien à signaler.
        assertEquals(null, missed(Duration.ofHours(2)))
        assertEquals(null, missed(Duration.ofHours(23)))
        // Au-delà, même un job « Wi-Fi uniquement » ou « en charge » est signalé.
        assertEquals(24, missed(Duration.ofHours(24))?.missed)
        assertEquals(24, missed(Duration.ofHours(24), triggers = Triggers(wifiOnly = true, chargingOnly = true))?.missed)
        // Un jour de retard ne fait qu'une synchro quotidienne manquée.
        assertEquals(null, missed(Duration.ofHours(24), SyncInterval.Daily))
        assertEquals(2, missed(Duration.ofHours(25), SyncInterval.Daily)?.missed)
        // À heure fixe : un passage par jour, quel que soit l'intervalle resté en réserve.
        assertEquals(null, missed(Duration.ofHours(24), triggers = Triggers(dailyAt = 180)))
        assertEquals(2, missed(Duration.ofHours(25), triggers = Triggers(dailyAt = 180))?.missed)
        // Une synchro finie depuis, même à la main, repousse l'heure attendue.
        assertEquals(null, missed(Duration.ofDays(3), lastRunAt = now.minusHours(5)))
        val old = missed(Duration.ofDays(3), lastRunAt = now.minusHours(31))
        assertEquals(now.minusHours(30), old?.expectedAt)
        assertEquals(30, old?.missed)
    }

    @Test
    fun `gravite de chaque alerte`() {
        val problems = listOf(
            Alert.RunFailed(1, 10, RunFailure.Unexpected("x"), now),
            Alert.StorageUnreachable(3, now.minusDays(3), listOf(4)),
            Alert.StorageAuth(3),
            Alert.PermissionRevoked(AppPermission.AllFilesAccess, listOf(1)),
            Alert.LowSpace(2, 1, 100),
        )
        val warnings = listOf(
            Alert.Conflicts(4, 2),
            Alert.ChoicesToApply(4, 2),
            Alert.FilesNotCopied(1, 10, 12, FileErrorKind.AccessDenied),
            Alert.MissedSchedule(1, 2, now.minusHours(3)),
            Alert.JobInvalid(5, JobInvalidReason.BothRemote),
            Alert.PermissionRevoked(AppPermission.LocalNetwork, listOf(1)),
            Alert.PermissionRevoked(AppPermission.Notifications, listOf(1)),
        )
        problems.forEach { assertEquals(it.key, AlertSeverity.Problem, AlertRules.severity(it)) }
        warnings.forEach { assertEquals(it.key, AlertSeverity.Warning, AlertRules.severity(it)) }
    }

    @Test
    fun `etat d'ensemble rouge des qu'un probleme, orange sinon, vert sans alerte`() {
        val conflicts = Alert.Conflicts(4, 2)
        val offline = Alert.StorageUnreachable(3, null, listOf(4))
        assertEquals(DashboardState.Ok, AlertRules.state(emptyList()))
        assertEquals(DashboardState.Warning, AlertRules.state(listOf(conflicts)))
        assertEquals(DashboardState.Problem, AlertRules.state(listOf(conflicts, offline)))
        // La feuille montre les problèmes d'abord.
        assertEquals(listOf(offline, conflicts), AlertRules.bySeverity(listOf(conflicts, offline)))
    }

    @Test
    fun `l'etat du resume suit les alertes de la maquette`() {
        val offlineFtp = ftp.copy(status = StorageStatus.Offline, offlineSince = now.minusDays(3), lastSeenAt = now.minusDays(3))
        val jobs = listOf(job(1, nas, lastRunId = 10), job(4, offlineFtp, lastRunId = 40, conflicts = 2))
        val history = listOf(run(10, 1, RunOutcome.Success, errors = 12), run(40, 4, RunOutcome.Conflicts))
        val red = AlertRules.summary(now, jobs, listOf(phone, nas, offlineFtp), history, PermissionState())
        assertEquals(DashboardState.Problem, red.state)
        val orange = AlertRules.summary(now, jobs, listOf(phone, nas, ftp), history, PermissionState())
        assertEquals(listOf("conflicts:4", "not-copied:1"), orange.alerts.map { it.key })
        assertEquals(DashboardState.Warning, orange.state)
    }
}
