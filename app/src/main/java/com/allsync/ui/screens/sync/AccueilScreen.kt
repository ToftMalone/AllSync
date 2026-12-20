package com.allsync.ui.screens.sync

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Job
import com.allsync.data.model.JobStatus
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMode
import com.allsync.data.model.SyncRun
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.IconCircleButton
import com.allsync.ui.components.JobCard
import com.allsync.ui.components.JobCardStatus
import com.allsync.ui.components.JobGrid
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.RollingText
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.SyncProgress
import com.allsync.ui.components.rise
import com.allsync.ui.navOrigin
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import java.time.Duration
import java.time.LocalDateTime

/** Clé d'origine (transformation de conteneur) de la carte « job en cours ». */
private const val HERO_ORIGIN = "accueil-hero"

private fun jobOrigin(id: Long) = "accueil-job-$id"

/**
 * Accueil, onglet Jobs (maquette `Accueil.dc.html`) : `tune` → Réglages ; carte de la synchro en cours (masquée s'il
 * n'y en a pas, « et N autres » s'il y en a plusieurs) → Synchro en cours ; carte de job → Synchro en cours (en cours),
 * Analyse (conflits) ou Détail du job (sinon) ; « Tout lancer » lance tous les jobs et ouvre la synchro du premier.
 * Le FAB et le dock sont dessinés par MainShell.
 */
@Composable
fun AccueilScreen(vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val runs by repo.runs.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    val haptics = AllSyncTheme.haptics
    val now = rememberNow()

    // Les synchros en cours, dans l'ordre des cartes.
    val running = jobs.mapNotNull { job -> runs[job.id]?.let { job to it } }

    PageColumn {
        PageHeader.Tab(
            title = stringResource(R.string.brand_name),
            subtitle = homeSubtitle(jobs, now),
            actions = { IconCircleButton(Sym.Tune, onClick = { nav.open(Screen.Reglages) }) },
        )

        val heroData = rememberLast(running.firstOrNull())
        AnimatedVisibility(
            visible = running.isNotEmpty(),
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) {
            heroData?.let { (job, run) ->
                RunningHero(
                    job = job,
                    run = runs[job.id] ?: run,
                    others = (running.size - 1).coerceAtLeast(0),
                    next = nextScheduled(jobs, runs.keys, now),
                    now = now,
                    modifier = Modifier.padding(top = 20.dp),
                    onClick = { nav.open(Screen.EnCours(job.id), origin = HERO_ORIGIN) },
                )
            }
        }

        Row(
            Modifier.fillMaxWidth().padding(top = 24.dp).height(24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SectionTitle(stringResource(R.string.sync_my_jobs), Modifier.weight(1f))
            val startable = jobs.filter { it.id !in runs }
            if (jobs.isNotEmpty()) {
                SmallTextButton(stringResource(R.string.sync_start_all), enabled = startable.isNotEmpty()) {
                    val first = startable.first()
                    haptics.confirm()
                    repo.startAll()
                    nav.open(Screen.EnCours(first.id))
                }
            }
        }

        if (jobs.isEmpty()) {
            Text(
                stringResource(R.string.sync_no_jobs), Modifier.padding(top = 12.dp),
                style = rf(14, 20), color = cs.onSurfaceVariant,
            )
        }

        JobGrid(jobs, Modifier.padding(top = 12.dp)) { job, index, cellModifier ->
            val type = storages[job.accentEndpoint(storages).storageId]?.type ?: return@JobGrid
            val roles = AllSyncTheme.storage[type]
            JobCard(
                name = job.name,
                description = cardDescription(job, storages),
                type = type,
                status = cardStatus(job, runs[job.id], now),
                onClick = {
                    nav.open(
                        when {
                            job.id in runs || job.status == JobStatus.Running -> Screen.EnCours(job.id)
                            job.status == JobStatus.Conflicts -> Screen.Analyse(job.id)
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

/** « Bonsoir ! 3 jobs à jour, 1 en cours ». */
@Composable
private fun homeSubtitle(jobs: List<Job>, now: LocalDateTime): String {
    val greeting = stringResource(if (now.hour in 5..17) R.string.sync_greeting_morning else R.string.sync_greeting_evening)
    // « À jour » comme dans la maquette : tout job déjà synchronisé qui ne tourne pas et n'a pas échoué.
    val upToDate = jobs.count { it.status == JobStatus.Ok || it.status == JobStatus.Conflicts }
    val runningCount = jobs.count { it.status == JobStatus.Running }
    val parts = buildList {
        if (upToDate > 0) add(pluralStringResource(R.plurals.sync_home_up_to_date, upToDate, upToDate))
        if (runningCount > 0) add(stringResource(R.string.sync_home_running, runningCount))
    }
    return if (parts.isEmpty()) greeting
    else stringResource(R.string.sync_home_subtitle, greeting, parts.joinToString(stringResource(R.string.sync_list_sep)))
}

/** « DCIM → NAS · SMB » devient « Téléphone → NAS », puis « Sauvegarde · SMB » (mode et protocole du stockage distant). */
@Composable
private fun cardDescription(job: Job, storages: Map<Long, Storage>): String {
    val source = storages[job.source.storageId]
    val dest = storages[job.destination.storageId]
    val arrow = stringResource(if (job.mode == SyncMode.Bidirectionnel) R.string.sync_arrow_two_way else R.string.sync_arrow_one_way)
    val line1 = stringResource(R.string.sync_card_line, source?.name.orEmpty(), arrow, dest?.name.orEmpty())
    val remote = storages[job.accentEndpoint(storages).storageId]
    val proto = remote?.let { protocolName(it) }
    val mode = modeName(job.mode)
    val line2 = if (proto != null) stringResource(R.string.sync_two_parts, mode, proto) else mode
    return "$line1\n$line2"
}

@Composable
private fun cardStatus(job: Job, run: SyncRun?, now: LocalDateTime): JobCardStatus = when {
    run != null -> JobCardStatus.Running(run.percent)
    job.status == JobStatus.Conflicts -> JobCardStatus.Conflicts(job.pendingConflicts)
    job.status == JobStatus.Failed -> JobCardStatus.Failed(stringResource(R.string.sync_status_failed))
    job.lastRunAt != null -> JobCardStatus.Done(relativeTime(job.lastRunAt, now))
    else -> JobCardStatus.Idle(stringResource(R.string.sync_status_idle))
}

/** « à l’instant », « il y a 8 min », « aujourd’hui, 18:40 », « hier, 23:10 », « 18 déc., 14:02 ». */
@Composable
private fun relativeTime(at: LocalDateTime, now: LocalDateTime): String {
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

/** Le prochain job planifié qui ne tourne pas, et quand. */
private fun nextScheduled(jobs: List<Job>, running: Set<Long>, now: LocalDateTime): Pair<Job, LocalDateTime>? =
    jobs.filter { it.id !in running && it.nextRunAt?.isAfter(now) == true }
        .minByOrNull { it.nextRunAt!! }
        ?.let { it to it.nextRunAt!! }

/**
 * La carte « job en cours » : `primaryContainer`, rayon 28, padding 20 ; pastille 56 `primary` avec `sync` ; titre
 * `gs(22,28,500)` ; « 62 % · ensuite : Photos dans 12 min » 13/18 ; barre Compact à 10 dp.
 */
@Composable
private fun RunningHero(
    job: Job,
    run: SyncRun,
    others: Int,
    next: Pair<Job, LocalDateTime>?,
    now: LocalDateTime,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val fg = cs.onPrimaryContainer
    Row(
        modifier
            .fillMaxWidth()
            .navOrigin(HERO_ORIGIN, cs.primaryContainer)
            .clip(RoundedCornerShape(28.dp))
            .background(cs.primaryContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(cs.primary), contentAlignment = Alignment.Center) {
            Symbol(Sym.Sync, filled = true, tint = cs.onPrimary, description = null)
        }
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.sync_hero_title, job.name), style = gs(22, 28, 500), color = fg,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(Modifier.padding(top = 4.dp)) {
                RollingText(stringResource(R.string.contenu_percent, run.percent), style = rf(13, 18, tnum = true), color = fg)
                val tail = when {
                    others > 0 -> pluralStringResource(R.plurals.sync_hero_others, others, others)
                    next != null -> {
                        val (nextJob, at) = next
                        val minutes = Duration.between(now, at).toMinutes()
                        val whenText = if (minutes < 60) stringResource(R.string.sync_in_minutes, minutes.coerceAtLeast(1).toInt())
                        else stringResource(R.string.sync_at_time, at.format(TimeFormat))
                        stringResource(R.string.sync_hero_next, nextJob.name, whenText)
                    }
                    else -> ""
                }
                Text(tail, style = rf(13, 18), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            SyncProgress(run.fraction, Modifier.padding(top = 10.dp))
        }
    }
}

/** Bouton texte de l'en-tête de section : 40 dp (débordant de la rangée de 24), padding 8, 14/600 `primary`. */
@Composable
private fun SmallTextButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .requiredHeight(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text, style = rf(14, 20, 600),
            color = if (enabled) cs.primary else cs.onSurface.copy(alpha = 0.38f), maxLines = 1,
        )
    }
}
