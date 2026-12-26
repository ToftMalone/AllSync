package com.allsync.ui.screens.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Alert
import com.allsync.data.model.Job
import com.allsync.data.model.JobStatus
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncRun
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.JobCard
import com.allsync.ui.components.JobCardStatus
import com.allsync.ui.components.JobGrid
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.rise
import com.allsync.ui.navOrigin
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.formatCount
import java.time.Duration
import java.time.LocalDateTime

private fun jobOrigin(id: Long) = "jobs-job-$id"

/**
 * Onglet Jobs (maquette A2 `Jobs.html`, l'ancien Accueil de la Direction A sans sa carte « en cours ») : en-tête
 * « 4 jobs · 1 en cours · 2 à vérifier » avec « Tout lancer », puis la grille des jobs. Carte de job → Synchro en
 * cours (en cours), Analyse (conflits) ou Détail du job (sinon). « Tout lancer » lance tous les jobs actifs qui ne
 * tournent pas et ouvre la synchro du premier. Le FAB « Nouveau job » et le dock sont dessinés par MainShell.
 */
@Composable
fun JobsScreen(vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val runs by repo.runs.collectAsStateWithLifecycle()
    val alerts by repo.alerts.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    val haptics = AllSyncTheme.haptics
    val now = rememberNow()
    val notCopied = remember(alerts) {
        alerts.filterIsInstance<Alert.FilesNotCopied>().associate { it.jobId to it.count }
    }
    val toCheck = remember(alerts) { alerts.mapNotNull { it.jobIdOrNull() }.toSet().size }

    val startable = jobs.filter { it.enabled && it.id !in runs }
    val startAll = rememberManualStart(startable) {
        // La question a pu rester ouverte : entre-temps, un job a pu partir tout seul.
        startable.firstOrNull()?.let { first ->
            haptics.confirm()
            repo.startAll()
            nav.open(Screen.EnCours(first.id))
        }
    }

    PageColumn {
        PageHeader.Tab(
            title = stringResource(R.string.tab_jobs),
            subtitle = jobsSubtitle(jobs.size, runs.values.count { !it.paused }, runs.values.count { it.paused }, toCheck),
            actions = {
                if (jobs.isNotEmpty()) {
                    StartAllButton(enabled = startable.isNotEmpty(), onClick = startAll)
                }
            },
        )

        if (jobs.isEmpty()) {
            Text(
                stringResource(R.string.sync_no_jobs), Modifier.padding(top = 20.dp),
                style = rf(14, 20), color = cs.onSurfaceVariant,
            )
        }

        JobGrid(jobs, Modifier.padding(top = 20.dp)) { job, index, cellModifier ->
            val type = storages[job.accentEndpoint.storageId]?.type ?: return@JobGrid
            val roles = AllSyncTheme.storage[type]
            JobCard(
                name = job.name,
                description = cardDescription(job, storages),
                type = type,
                status = cardStatus(job, runs[job.id], notCopied[job.id], now),
                onClick = {
                    nav.open(
                        when {
                            job.id in runs || job.status == JobStatus.Running -> Screen.EnCours(job.id)
                            job.status == JobStatus.Conflicts || job.hasChoicesToApply -> Screen.Analyse(job.id)
                            else -> Screen.Job(job.id)
                        },
                        origin = jobOrigin(job.id),
                    )
                },
                modifier = cellModifier.navOrigin(jobOrigin(job.id), roles.container).rise(index),
                roles = roles,
            )
        }
    }
}

/** Le job concerné par une alerte du tableau de bord (null pour une alerte de stockage ou d'autorisation). */
internal fun Alert.jobIdOrNull(): Long? = when (this) {
    is Alert.Conflicts -> jobId
    is Alert.ChoicesToApply -> jobId
    is Alert.JobInvalid -> jobId
    is Alert.RunFailed -> jobId
    is Alert.FilesNotCopied -> jobId
    is Alert.MissedSchedule -> jobId
    else -> null
}

/** « 4 jobs · 1 en cours · 1 en pause · 2 à vérifier ». */
@Composable
private fun jobsSubtitle(total: Int, running: Int, paused: Int, toCheck: Int): String {
    val parts = buildList {
        add(pluralStringResource(R.plurals.dash_jobs_count, total, formatCount(total)))
        if (running > 0) add(stringResource(R.string.sync_home_running, running))
        if (paused > 0) add(stringResource(R.string.sync_home_paused, paused))
        if (toCheck > 0) add(stringResource(R.string.dash_jobs_to_check, toCheck))
    }
    return parts.joinToString(stringResource(R.string.cfg_separator))
}

/** « Tout lancer » (A2) : 48 dp, rayon 24, `primaryContainer`, `play_arrow` 20 à 6 dp d'un texte 14/600. */
@Composable
private fun StartAllButton(enabled: Boolean, onClick: () -> Unit) {
    val fg = if (enabled) cs.onPrimaryContainer else cs.onSurface.copy(alpha = 0.38f)
    Row(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (enabled) cs.primaryContainer else cs.onSurface.copy(alpha = 0.12f))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Symbol(Sym.PlayArrow, size = 20.dp, tint = fg, description = null)
        Text(stringResource(R.string.sync_start_all), style = rf(14, 20, 600), color = fg, maxLines = 1)
    }
}

/** « Téléphone → NAS » (de celui qui envoie vers celui qui reçoit, ⇄ à double sens), puis la méthode. */
@Composable
private fun cardDescription(job: Job, storages: Map<Long, Storage>): String {
    val source = storages[job.sender.storageId]
    val dest = storages[job.receiver.storageId]
    val arrow = stringResource(if (job.method.direction == SyncDirection.TwoWay) R.string.sync_arrow_two_way else R.string.sync_arrow_one_way)
    val line1 = stringResource(R.string.sync_card_line, source?.name.orEmpty(), arrow, dest?.name.orEmpty())
    // La méthode seule : avec le protocole, « Envoyer uniquement · SMB » ne tient pas dans une demi-largeur (la
    // couleur et l'icône de la carte disent déjà le stockage distant).
    return "$line1\n${methodName(job.method)}"
}

@Composable
private fun cardStatus(job: Job, run: SyncRun?, notCopied: Int?, now: LocalDateTime): JobCardStatus = when {
    // En pause avant la fin de la comparaison : rien n'est fait, le nombre de fichiers n'est pas connu.
    run != null -> JobCardStatus.Running(if (run.paused && run.totalFiles == 0) 0 else run.percent, run.paused)
    !job.isValid -> JobCardStatus.Failed(stringResource(R.string.dash_job_to_recreate))
    job.status == JobStatus.Conflicts -> JobCardStatus.Conflicts(job.pendingConflicts)
    job.hasChoicesToApply -> JobCardStatus.ChoicesToApply(job.choicesToApply)
    notCopied != null && notCopied > 0 -> JobCardStatus.NotCopied(notCopied)
    !job.enabled -> JobCardStatus.Idle(stringResource(R.string.dash_job_disabled))
    job.status == JobStatus.Failed -> JobCardStatus.Failed(stringResource(R.string.sync_status_failed))
    job.lastRunAt != null -> JobCardStatus.Done(relativeTime(job.lastRunAt, now))
    else -> JobCardStatus.Idle(stringResource(R.string.sync_status_idle))
}

/** Tous les conflits tranchés, mais pas encore appliqués ; un échec depuis se dit d'abord. */
private val Job.hasChoicesToApply: Boolean get() = choicesToApply > 0 && pendingConflicts == 0 && status != JobStatus.Failed

/** « à l’instant », « il y a 8 min », « aujourd’hui, 18:40 », « hier, 23:10 », « 18 déc., 14:02 ». */
@Composable
internal fun relativeTime(at: LocalDateTime, now: LocalDateTime): String {
    val minutes = Duration.between(at, now).toMinutes()
    val time = at.format(TimeFormat)
    return when {
        minutes < 1 -> stringResource(R.string.sync_status_just_now)
        minutes < 60 -> stringResource(R.string.sync_status_minutes, minutes.toInt())
        at.toLocalDate() == now.toLocalDate() -> stringResource(R.string.sync_status_today, time)
        at.toLocalDate() == now.toLocalDate().minusDays(1) -> stringResource(R.string.sync_status_yesterday, time)
        else -> stringResource(R.string.sync_status_date, at.format(DayFormat), time)
    }
}
