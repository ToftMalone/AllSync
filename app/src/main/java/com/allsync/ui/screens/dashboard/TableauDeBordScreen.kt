package com.allsync.ui.screens.dashboard

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Alert
import com.allsync.data.model.AppPermission
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.PermissionState
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncRun
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.sync.SyncPhase
import com.allsync.ui.components.IconCircleButton
import com.allsync.ui.components.IconShape
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.RollingText
import com.allsync.ui.components.ShapedIcon
import com.allsync.ui.components.StorageShapedIcon
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.rise
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.components.toShape
import com.allsync.ui.navOrigin
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.screens.config.relativeAgo
import com.allsync.ui.screens.sync.DayFormat
import com.allsync.ui.screens.sync.TimeFormat
import com.allsync.ui.screens.sync.failureText
import com.allsync.ui.screens.sync.transferredText
import com.allsync.ui.screens.sync.intervalText
import com.allsync.ui.screens.sync.notCopiedText
import com.allsync.ui.screens.sync.rememberNow
import com.allsync.ui.theme.AccentRoles
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.Duration
import java.time.LocalDateTime
import kotlinx.coroutines.launch

/** Clés d'origine (transformation de conteneur) des cartes et lignes du tableau de bord. */
private fun runOrigin(jobId: Long) = "dash-run-$jobId"
private fun alertOrigin(key: String) = "dash-alert-$key"
private fun recentOrigin(runId: Long) = "dash-recent-$runId"

/** Au-delà de ce nombre de synchros en cours, une seule carte les regroupe (« 3 synchros en cours »). */
private const val MAX_RUN_CARDS = 2

/**
 * L'onglet Accueil, le tableau de bord (maquettes A2 `TableauDeBord-attention` / `-ok`) : il dit d'un coup d'œil si tout
 * va bien ou ce qu'il faut vérifier.
 *
 * - En-tête « AllSync » / « Bonsoir ! 3 jobs sur 4 à jour », `tune` → Réglages.
 * - Le hero : « Tout est à jour » (vert, étoile cochée) ou « N choses à vérifier » (rouge, étoile chiffrée) ; touché,
 *   il fait défiler jusqu'à « À vérifier ».
 * - Les synchros en cours, une carte chacune jusqu'à deux, regroupées au-delà (→ Synchro en cours, ou l'onglet Jobs).
 * - « À vérifier » : les alertes (`AlertRules`), chacune avec son action (docs/spec/etape2.md §7).
 * - « Stockages » : défilement horizontal avec l'espace libre, ou En ligne / Hors ligne ; « Tout voir » → Stockages.
 * - « Activité récente » : les 3 dernières synchros (même règle de toucher que l'Historique) ; « Historique ».
 * - « Prochaine synchro » : sous le hero quand tout va bien, en bas sinon (comme les maquettes).
 *
 * À l'ouverture, la joignabilité des stockages et l'espace du téléphone sont relus (au plus une fois par minute).
 */
@Composable
fun TableauDeBordScreen(vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val summary by repo.dashboard.collectAsStateWithLifecycle()
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val runs by repo.runs.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val permissions by repo.permissions.collectAsStateWithLifecycle()
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    val jobsById = remember(jobs) { jobs.associateBy { it.id } }
    val now = rememberNow()
    val scope = rememberCoroutineScope()
    val alertsAnchor = remember { BringIntoViewRequester() }
    var offline by remember { mutableStateOf<Alert.StorageUnreachable?>(null) }

    LaunchedEffect(Unit) { vm.refreshStorages() }

    // Les synchros en cours, dans l'ordre des jobs.
    val running = jobs.mapNotNull { job -> runs[job.id]?.let { job to it } }
    val allGood = summary.allGood

    PageColumn {
        PageHeader.Tab(
            title = stringResource(R.string.brand_name),
            subtitle = greeting(summary, now),
            actions = { IconCircleButton(Sym.Tune, onClick = { nav.open(Screen.Reglages) }) },
        )

        StatusHero(
            summary = summary,
            now = now,
            modifier = Modifier.padding(top = 20.dp).rise(0),
            onClick = if (allGood) null else ({ scope.launch { alertsAnchor.bringIntoView() } }),
        )

        if (running.size > MAX_RUN_CARDS) {
            RunningGroupCard(
                running.map { it.second },
                Modifier.padding(top = 12.dp).rise(1),
                onClick = { nav.selectTab(Tab.Jobs) },
            )
        } else {
            running.forEachIndexed { i, (job, run) ->
                key(job.id) {
                    RunningCard(
                        job, run, storages,
                        Modifier.padding(top = 12.dp).rise(1 + i),
                        onClick = { nav.open(Screen.EnCours(job.id), origin = runOrigin(job.id)) },
                    )
                }
            }
        }

        val next = summary.nextRun?.let { n -> jobsById[n.jobId]?.let { it to n.at } }
        if (allGood && next != null) {
            NextRunCard(next.first, next.second, now, Modifier.padding(top = 12.dp).rise(2)) {
                nav.open(Screen.Job(next.first.id))
            }
        }

        if (!allGood) {
            Row(
                Modifier.fillMaxWidth().padding(top = 24.dp).height(24.dp).bringIntoViewRequester(alertsAnchor),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                DashSectionTitle(stringResource(R.string.dash_to_check))
                CountBadge(summary.alerts.size)
            }
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                summary.alerts.forEachIndexed { i, alert ->
                    key(alert.key) {
                        AlertRow(
                            alert = alert,
                            index = i,
                            count = summary.alerts.size,
                            jobs = jobsById,
                            storages = storages,
                            permissions = permissions,
                            now = now,
                            nav = nav,
                            onOffline = { offline = it },
                            onRecreate = { vm.recreateJob(it) },
                            modifier = Modifier.rise(3 + i),
                        )
                    }
                }
            }
        }

        SectionHeader(stringResource(R.string.screen_stockages), stringResource(R.string.dash_see_all)) {
            nav.selectTab(Tab.Storages)
        }
        StorageStrip(storageList, Modifier.padding(top = 12.dp)) { s ->
            if (s.isPhone) nav.selectTab(Tab.Storages) else nav.open(Screen.AjoutStockage(editStorageId = s.id))
        }

        SectionHeader(stringResource(R.string.dash_recent), stringResource(R.string.screen_historique)) {
            nav.selectTab(Tab.History)
        }
        if (summary.recent.isEmpty()) {
            Text(
                stringResource(R.string.dash_recent_empty), Modifier.padding(top = 12.dp),
                style = rf(14, 20), color = cs.onSurfaceVariant,
            )
        } else {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                summary.recent.forEachIndexed { i, entry ->
                    key(entry.runId) {
                        RecentRow(entry, i, summary.recent.size, jobsById[entry.jobId], storages, now) { target ->
                            nav.open(target, origin = recentOrigin(entry.runId))
                        }
                    }
                }
            }
        }

        if (!allGood && next != null) {
            NextRunCard(next.first, next.second, now, Modifier.padding(top = 12.dp)) {
                nav.open(Screen.Job(next.first.id))
            }
        }
    }

    offline?.let { alert ->
        val storage = storages[alert.storageId]
        if (storage == null) {
            offline = null
        } else {
            OfflineDialog(
                alert = alert,
                storage = storage,
                jobs = jobsById,
                now = now,
                onRetry = { vm.refreshStorages(force = true) },
                onEdit = { nav.open(Screen.AjoutStockage(editStorageId = storage.id)) },
                onIgnore = { repo.ignoreAlert(alert) },
                onDismiss = { offline = null },
            )
        }
    }
}

// ———————————————————————————————————————— En-tête et hero ————————————————————————————————————————

/** « Bonsoir ! 3 jobs sur 4 à jour » (« Bonsoir ! » seul sans job). */
@Composable
private fun greeting(summary: DashboardSummary, now: LocalDateTime): String {
    val hello = stringResource(if (now.hour in 5..17) R.string.sync_greeting_morning else R.string.sync_greeting_evening)
    if (summary.jobsTotal == 0) return hello
    val upToDate = pluralStringResource(
        R.plurals.dash_jobs_up_to_date, summary.jobsUpToDate, formatCount(summary.jobsUpToDate), formatCount(summary.jobsTotal),
    )
    return stringResource(R.string.sync_home_subtitle, hello, upToDate)
}

/**
 * Le hero (A2) : rayon 28, padding 20, écart 16 ; étoile de 72 dp qui tourne lentement (rouge avec le nombre de
 * choses à vérifier en `gs(30,36,600)`, ou verte avec une coche 34) ; titre `gs(22,28,500)`, deux lignes 13/18.
 */
@Composable
private fun StatusHero(summary: DashboardSummary, now: LocalDateTime, modifier: Modifier, onClick: (() -> Unit)?) {
    val good = AllSyncTheme.storage.smb
    val ok = summary.allGood
    val bg = if (ok) good.container else cs.errorContainer
    val fg = if (ok) good.onContainer else cs.onErrorContainer
    val shapeColor = if (ok) good.accent else cs.error
    val n = summary.alerts.size
    val last = summary.lastSyncAt?.let { stringResource(R.string.dash_last_sync, relativeAgo(it, now)) }
        ?: stringResource(R.string.dash_no_sync_yet)
    val first = when {
        summary.jobsTotal == 0 -> stringResource(R.string.dash_hero_no_job)
        ok -> stringResource(R.string.dash_hero_ok_sub)
        else -> stringResource(R.string.dash_hero_rest_ok)
    }
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(bg)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
            ShapedIcon(
                icon = Sym.Check,
                shape = IconShape.Burst.toShape(72.dp),
                size = 72.dp,
                color = shapeColor,
                iconColor = if (ok) good.onAccent else Color.Transparent,
                iconSize = 34.dp,
                spinMs = 30_000,
            )
            if (!ok) {
                RollingText(
                    formatCount(n), style = gs(30, 36, 600, tnum = true), color = cs.onError,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                if (ok) stringResource(R.string.dash_hero_ok) else pluralStringResource(R.plurals.dash_hero_attention, n, formatCount(n)),
                Modifier.semantics { heading() },
                style = gs(22, 28, 500), color = fg,
            )
            Text(
                "$first\n$last", Modifier.padding(top = 4.dp),
                style = rf(13, 18), color = fg,
            )
        }
    }
}

// ———————————————————————————————————————— Synchros en cours ————————————————————————————————————————

/**
 * Une synchro en cours (A2) : couleurs du stockage distant du job, rayon 24, padding 14 16 16 ; pastille 40 `sync` ;
 * « Documents se synchronise » / « Téléphone ⇄ Nextcloud · 12,4 Mo/s » ; pourcentage `gs(22,28,500)` qui roule ;
 * barre de 6 dp.
 */
@Composable
private fun RunningCard(job: Job, run: SyncRun, storages: Map<Long, Storage>, modifier: Modifier, onClick: () -> Unit) {
    val type = storages[job.accentEndpoint(storages).storageId]?.type ?: StorageType.PHONE
    val roles = AllSyncTheme.storage[type]
    val source = storages[job.sender.storageId]?.name.orEmpty()
    val dest = storages[job.receiver.storageId]?.name.orEmpty()
    val arrow = stringResource(if (job.method.direction == SyncDirection.TwoWay) R.string.sync_arrow_two_way else R.string.sync_arrow_one_way)
    val route = stringResource(R.string.sync_card_line, source, arrow, dest)
    val state = runStateText(run)
    RunCardFrame(
        roles = roles,
        title = stringResource(R.string.sync_hero_title, job.name),
        subtitle = if (state != null) stringResource(R.string.dash_two_parts, route, state) else route,
        fraction = run.fraction,
        percent = if (run.phase == SyncPhase.Transferring) run.percent else null,
        modifier = modifier.navOrigin(runOrigin(job.id), roles.container, radius = 24.dp),
        onClick = onClick,
    )
}

/** Plus de deux synchros en cours : une carte « 3 synchros en cours » (→ onglet Jobs), avancement d'ensemble. */
@Composable
private fun RunningGroupCard(runs: List<SyncRun>, modifier: Modifier, onClick: () -> Unit) {
    val total = runs.sumOf { it.totalFiles }.coerceAtLeast(1)
    val done = runs.sumOf { it.doneFiles }
    val fraction = done.toFloat() / total
    val speed = runs.filter { !it.paused }.sumOf { it.bytesPerSecond }
    val roles = AccentRoles(cs.primary, cs.onPrimary, cs.primaryContainer, cs.onPrimaryContainer)
    RunCardFrame(
        roles = roles,
        title = pluralStringResource(R.plurals.dash_runs_title, runs.size, runs.size),
        subtitle = if (speed > 0) stringResource(R.string.contenu_progress_rate, formatBytes(speed, oneDecimalBelow = 100.0))
        else stringResource(R.string.dash_runs_sub),
        fraction = fraction,
        percent = (fraction * 100).toInt().coerceIn(0, 100),
        modifier = modifier,
        onClick = onClick,
    )
}

@Composable
private fun RunCardFrame(
    roles: AccentRoles,
    title: String,
    subtitle: String,
    fraction: Float,
    percent: Int?,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(roles.container)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Avatar(Sym.Sync, roles.accent, roles.onAccent)
            Column(Modifier.weight(1f)) {
                Text(title, style = rf(14, 20, 600), color = roles.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(subtitle, style = rf(12, 16), color = roles.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (percent != null) {
                RollingText(
                    stringResource(R.string.contenu_percent, percent),
                    style = gs(22, 28, 500, tnum = true), color = roles.onContainer,
                )
            }
        }
        val f by androidx.compose.animation.core.animateFloatAsState(
            fraction.coerceIn(0f, 1f), Motion.standard(), label = "dashRun",
        )
        Box(
            Modifier.padding(top = 12.dp).fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(roles.track),
        ) {
            Box(Modifier.fillMaxWidth(f).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(roles.accent))
        }
    }
}

/** « 12,4 Mo/s », « en pause », « connexion… », « comparaison… » (après le trajet du job). */
@Composable
private fun runStateText(run: SyncRun): String? = when {
    run.paused -> stringResource(R.string.dash_run_paused)
    run.phase == SyncPhase.Connecting -> stringResource(R.string.dash_phase_connecting)
    run.phase == SyncPhase.Scanning -> stringResource(R.string.dash_phase_scanning)
    run.phase == SyncPhase.Comparing -> stringResource(R.string.dash_phase_comparing)
    run.phase == SyncPhase.Finalizing -> stringResource(R.string.dash_phase_finalizing)
    run.bytesPerSecond > 0 -> stringResource(R.string.contenu_progress_rate, formatBytes(run.bytesPerSecond, oneDecimalBelow = 100.0))
    else -> null
}

// ———————————————————————————————————————— À vérifier ————————————————————————————————————————

/** Pastille du nombre d'alertes : 24 dp (un cercle pour un chiffre), rayon 12, `error`, 12/600. */
@Composable
private fun CountBadge(n: Int) {
    Box(
        Modifier.height(24.dp).widthIn(min = 24.dp).clip(RoundedCornerShape(12.dp)).background(cs.error)
            .padding(horizontal = 6.dp),
        contentAlignment = Alignment.Center,
    ) { Text(formatCount(n), style = rf(12, 16, 600), color = cs.onError, maxLines = 1) }
}

/**
 * Une alerte : ligne de groupe (64 dp, coins 20/6, `surfaceContainerLow`), pastille 40, titre et détail, puis une
 * pastille d'action (« Trancher », « Autoriser ») ou un chevron. Actions validées (docs/spec/etape2.md §7).
 */
@Composable
private fun AlertRow(
    alert: Alert,
    index: Int,
    count: Int,
    jobs: Map<Long, Job>,
    storages: Map<Long, Storage>,
    permissions: PermissionState,
    now: LocalDateTime,
    nav: Navigator,
    onOffline: (Alert.StorageUnreachable) -> Unit,
    onRecreate: (Long) -> Unit,
    modifier: Modifier,
) {
    val context = LocalContext.current
    val colors = AllSyncTheme.storage
    val neutral = AccentRoles(cs.onSurfaceVariant, cs.surface, cs.surfaceContainerHigh, cs.onSurfaceVariant)
    fun jobRoles(id: Long): Pair<AccentRoles, String> {
        val job = jobs[id]
        val type = job?.let { storages[it.accentEndpoint(storages).storageId]?.type } ?: StorageType.PHONE
        return colors[type] to type.shapeSpec().icon
    }
    val origin = alertOrigin(alert.key)
    val open: (Screen) -> Unit = { nav.open(it, origin = origin) }
    val jobName = { id: Long -> jobs[id]?.name ?: "" }
    val storageName = { id: Long -> storages[id]?.name ?: "" }
    when (alert) {
        is Alert.Conflicts -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                pluralStringResource(R.plurals.dash_alert_conflicts, alert.count, formatCount(alert.count)),
                modifier, origin,
                trailing = { ActionPill(stringResource(R.string.dash_decide)) },
            ) { open(Screen.Analyse(alert.jobId)) }
        }
        is Alert.JobInvalid -> {
            // Job v0.1 à recréer : « Recréer » ouvre l'étape 1 pré-remplie, sans le dossier du mauvais côté.
            DashRow(
                index, count, Sym.Warning, cs.errorContainer, cs.onErrorContainer, jobName(alert.jobId),
                stringResource(R.string.dash_alert_invalid), modifier, origin,
                trailing = { ActionPill(stringResource(R.string.sync_job_recreate)) },
            ) { onRecreate(alert.jobId) }
        }
        is Alert.RunFailed -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                stringResource(R.string.dash_alert_failed, failureText(alert.failure, storages)),
                modifier, origin, subtitleColor = cs.error,
            ) { open(Screen.Job(alert.jobId)) }
        }
        is Alert.FilesNotCopied -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                notCopiedText(alert.count, alert.mainKind), modifier, origin,
            ) { open(Screen.Job(alert.jobId)) }
        }
        is Alert.StorageUnreachable -> {
            val type = storages[alert.storageId]?.type ?: StorageType.SMB
            val seen = alert.lastSeenAt?.let { stringResource(R.string.dash_seen, relativeAgo(it, now)) }
                ?: stringResource(R.string.cfg_storages_never_seen)
            val waiting = alert.waitingJobIds.mapNotNull { jobs[it]?.name }
            val sub = if (waiting.isEmpty()) seen
            else stringResource(R.string.dash_two_parts, seen, pluralStringResource(R.plurals.dash_waiting, waiting.size, waiting.joinToString(", ")))
            DashRow(
                index, count, Sym.Folder, neutral.container, neutral.onContainer,
                stringResource(R.string.dash_alert_unreachable, storageName(alert.storageId)), sub, modifier, origin,
                icon2 = type.shapeSpec().icon,
            ) { onOffline(alert) }
        }
        is Alert.StorageAuth -> {
            val type = storages[alert.storageId]?.type ?: StorageType.SMB
            DashRow(
                index, count, type.shapeSpec().icon, neutral.container, neutral.onContainer,
                stringResource(R.string.dash_alert_auth, storageName(alert.storageId)),
                stringResource(R.string.dash_alert_auth_sub), modifier, origin,
            ) { open(Screen.AjoutStockage(editStorageId = alert.storageId)) }
        }
        is Alert.PermissionRevoked -> {
            val (title, icon) = when (alert.permission) {
                AppPermission.AllFilesAccess -> stringResource(R.string.dash_alert_perm_files) to Sym.Folder
                AppPermission.LocalNetwork -> stringResource(R.string.dash_alert_perm_network) to Sym.Lan
                AppPermission.Notifications -> stringResource(R.string.dash_alert_perm_notifications) to Sym.Notifications
            }
            DashRow(
                index, count, icon, cs.errorContainer, cs.onErrorContainer, title,
                pluralStringResource(R.plurals.dash_alert_perm_sub, alert.jobIds.size, formatCount(alert.jobIds.size)),
                modifier, origin,
                trailing = { ActionPill(stringResource(R.string.dash_allow)) },
            ) { openPermissionSettings(context, alert.permission) }
        }
        is Alert.LowSpace -> {
            val type = storages[alert.storageId]?.type ?: StorageType.SMB
            val roles = colors[type]
            val pct = (alert.freeBytes * 100 / alert.totalBytes.coerceAtLeast(1)).toInt()
            DashRow(
                index, count, type.shapeSpec().icon, roles.container, roles.onContainer,
                stringResource(R.string.dash_alert_low_space, storageName(alert.storageId)),
                stringResource(R.string.dash_alert_low_space_sub, pct, formatBytes(alert.freeBytes)), modifier, origin,
            ) { nav.selectTab(Tab.Storages) }
        }
        is Alert.MissedSchedule -> {
            val (roles, icon) = jobRoles(alert.jobId)
            val missed = pluralStringResource(R.plurals.dash_alert_missed, alert.missed, formatCount(alert.missed))
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                if (permissions.batteryOptimized) stringResource(R.string.dash_two_parts, missed, stringResource(R.string.dash_alert_missed_battery))
                else missed,
                modifier, origin,
            ) { open(Screen.Job(alert.jobId)) }
        }
    }
}

/** Ouvre la page système de l'autorisation retirée (repli : la fiche de l'app). */
private fun openPermissionSettings(context: Context, permission: AppPermission) {
    val pkg = Uri.fromParts("package", context.packageName, null)
    val intent = when (permission) {
        AppPermission.AllFilesAccess -> Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, pkg)
        AppPermission.Notifications ->
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        AppPermission.LocalNetwork -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        runCatching { context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkg)) }
    }
}

/**
 * « Serveur FTP injoignable » touché : ce qu'on sait, et les trois actions (Réessayer, Modifier le stockage,
 * Ignorer jusqu'à son retour).
 */
@Composable
private fun OfflineDialog(
    alert: Alert.StorageUnreachable,
    storage: Storage,
    jobs: Map<Long, Job>,
    now: LocalDateTime,
    onRetry: () -> Unit,
    onEdit: () -> Unit,
    onIgnore: () -> Unit,
    onDismiss: () -> Unit,
) {
    val seen = alert.lastSeenAt?.let { stringResource(R.string.dash_seen, relativeAgo(it, now)) }
        ?: stringResource(R.string.cfg_storages_never_seen)
    val waiting = alert.waitingJobIds.mapNotNull { jobs[it]?.name }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dash_alert_unreachable, storage.name)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(seen.replaceFirstChar { it.titlecase() } + ".", style = rf(14, 20), color = cs.onSurfaceVariant)
                if (waiting.isNotEmpty()) {
                    Text(
                        pluralStringResource(R.plurals.dash_offline_waiting, waiting.size, waiting.joinToString(", ")),
                        style = rf(14, 20), color = cs.onSurfaceVariant,
                    )
                }
                Text(stringResource(R.string.dash_offline_ignore_hint), style = rf(14, 20), color = cs.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton({ onDismiss(); onRetry() }) { Text(stringResource(R.string.dash_retry)) }
                    TextButton({ onDismiss(); onEdit() }) { Text(stringResource(R.string.dash_edit_storage)) }
                }
            }
        },
        confirmButton = { TextButton({ onDismiss(); onIgnore() }) { Text(stringResource(R.string.dash_ignore)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

// ———————————————————————————————————————— Stockages ————————————————————————————————————————

/** La bande des stockages (A2) : cartes de 164 dp, écart 8, qui défilent sous les marges de la page. */
@Composable
private fun StorageStrip(storages: List<Storage>, modifier: Modifier, onClick: (Storage) -> Unit) {
    Row(
        modifier
            // Sous les marges de 16 dp de la page, comme la maquette (« margin: 12px -16px 0 »).
            .layoutBleed(16.dp)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        storages.forEach { s -> key(s.id) { StorageChipCard(s) { onClick(s) } } }
    }
}

/**
 * Une carte de stockage (A2) : 164 dp, rayon 24, padding 12 14 14 12 ; badge 34 du type ; nom 14/600, « 41 Go
 * libres » 12/16, barre de 4 dp. Sans capacité connue : « En ligne » (point vert) ou « Non vérifié » ; hors ligne :
 * carte neutre, badge gris, anneau « Hors ligne ».
 */
@Composable
private fun StorageChipCard(storage: Storage, onClick: () -> Unit) {
    val roles = AllSyncTheme.storage[storage.type]
    val offline = storage.status == StorageStatus.Offline
    val bg = if (offline) cs.surfaceContainerHigh else roles.container
    val fg = if (offline) cs.onSurface else roles.onContainer
    Column(
        Modifier
            .width(164.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, top = 12.dp, end = 14.dp, bottom = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (offline) {
                StorageShapedIcon(
                    storage.type, 34.dp, iconSize = 18.dp, color = cs.outlineVariant, iconColor = cs.onSurfaceVariant,
                )
            } else {
                StorageShapedIcon(storage.type, 34.dp, iconSize = 18.dp)
            }
            Column(Modifier.weight(1f)) {
                Text(storage.name, style = rf(14, 20, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
                val free = storage.freeBytes
                when {
                    offline -> StateLine(stringResource(R.string.cfg_storages_offline), cs.onSurfaceVariant) {
                        Box(Modifier.size(8.dp).border(2.dp, cs.outline, CircleShape))
                    }
                    free != null -> Text(
                        stringResource(R.string.dash_free, formatBytes(free)), style = rf(12, 16), color = fg, maxLines = 1,
                    )
                    storage.status == StorageStatus.Online || storage.isPhone ->
                        StateLine(stringResource(R.string.cfg_storages_online), fg) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(AllSyncTheme.storage.good))
                        }
                    storage.status == StorageStatus.AuthError ->
                        Text(stringResource(R.string.dash_auth_error), style = rf(12, 16), color = cs.error, maxLines = 1)
                    else -> StateLine(stringResource(R.string.cfg_storages_unknown), cs.onSurfaceVariant) {
                        Box(Modifier.size(8.dp).border(2.dp, cs.outline, CircleShape))
                    }
                }
            }
        }
        val used = storage.usedFraction
        if (used != null && !offline) {
            Box(Modifier.padding(top = 10.dp).fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(roles.track)) {
                Box(Modifier.fillMaxWidth(used).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(roles.accent))
            }
        }
    }
}

/** Mesure le contenu [bleed] plus large de chaque côté que sa place (défilement sous les marges de la page). */
private fun Modifier.layoutBleed(bleed: Dp): Modifier = layout { measurable, constraints ->
    val extra = bleed.roundToPx()
    val max = if (constraints.hasBoundedWidth) constraints.maxWidth + 2 * extra else constraints.maxWidth
    val placeable = measurable.measure(constraints.copy(minWidth = max, maxWidth = max))
    val width = if (constraints.hasBoundedWidth) constraints.maxWidth else placeable.width
    layout(width, placeable.height) { placeable.place(-extra, 0) }
}

@Composable
private fun StateLine(text: String, color: Color, mark: @Composable () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        mark()
        Text(text, style = rf(12, 16), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ———————————————————————————————————————— Activité récente ————————————————————————————————————————

/**
 * Une synchro récente (A2) : ligne de groupe, pastille ronde aux couleurs du job, « Photos · 21:12 » (ou « hier,
 * 23:10 »), le détail, et l'état : coche verte, `warning` rouge (fichiers non copiés), « À trancher » ou erreur.
 * Toucher suit la règle de l'Historique : réussie → Synchro terminée, conflits → Analyse, échec → Détail du job.
 */
@Composable
private fun RecentRow(
    entry: HistoryEntry,
    index: Int,
    count: Int,
    job: Job?,
    storages: Map<Long, Storage>,
    now: LocalDateTime,
    onOpen: (Screen) -> Unit,
) {
    val type = job?.let { storages[it.accentEndpoint(storages).storageId]?.type } ?: StorageType.PHONE
    val roles = AllSyncTheme.storage[type]
    val time = entry.at.format(TimeFormat)
    val day = when (entry.at.toLocalDate()) {
        now.toLocalDate() -> time
        now.toLocalDate().minusDays(1) -> stringResource(R.string.sync_status_yesterday, time)
        else -> stringResource(R.string.sync_status_date, entry.at.format(DayFormat), time)
    }
    val name = job?.name ?: stringResource(R.string.cfg_history_deleted_job)
    val sep = stringResource(R.string.cfg_separator)
    val detail = when (entry.outcome) {
        RunOutcome.Success ->
            if (entry.errors > 0) {
                pluralStringResource(R.plurals.dash_recent_partial, entry.files, formatCount(entry.files), formatCount(entry.errors))
            } else {
                transferredText(entry) + sep + formatBytes(entry.bytes)
            }
        RunOutcome.Conflicts -> pluralStringResource(R.plurals.cfg_history_pending_conflicts, entry.conflicts, formatCount(entry.conflicts))
        RunOutcome.Failed -> failureText(entry.failure, storages, entry.retryAt)
    }
    val target: Screen? = job?.let {
        when (entry.outcome) {
            RunOutcome.Success -> Screen.Termine(entry.runId)
            RunOutcome.Conflicts -> Screen.Analyse(entry.jobId)
            RunOutcome.Failed -> Screen.Job(entry.jobId)
        }
    }
    DashRow(
        index, count, type.shapeSpec().icon, roles.container, roles.onContainer,
        stringResource(R.string.cfg_history_row_title, name, day), detail,
        Modifier.rise(index), recentOrigin(entry.runId),
        subtitleColor = if (entry.outcome == RunOutcome.Failed) cs.error else cs.onSurfaceVariant,
        chevron = false,
        trailing = {
            when {
                entry.outcome == RunOutcome.Conflicts -> ActionPill(stringResource(R.string.cfg_history_to_decide))
                entry.outcome == RunOutcome.Failed -> Symbol(
                    Sym.Error, size = 24.dp, filled = true, tint = cs.error, description = stringResource(R.string.cfg_history_failed),
                )
                entry.errors > 0 -> Symbol(
                    Sym.Warning, size = 24.dp, tint = cs.error, description = stringResource(R.string.dash_partial),
                )
                else -> Symbol(
                    Sym.Check, size = 24.dp, tint = AllSyncTheme.storage.good, description = stringResource(R.string.cfg_history_success),
                )
            }
        },
        onClick = target?.let { t -> { onOpen(t) } },
    )
}

// ———————————————————————————————————————— Prochaine synchro ————————————————————————————————————————

/**
 * « Prochaine synchro : Photos à 22:12 » / « Toutes les heures, si le Wi-Fi est connecté » (A2) : rayon 24,
 * `surfaceContainerLow`, padding 16, écart 14, pastille 40 `primaryContainer` avec `schedule`. → Détail du job.
 */
@Composable
private fun NextRunCard(job: Job, at: LocalDateTime, now: LocalDateTime, modifier: Modifier, onClick: () -> Unit) {
    val time = at.format(TimeFormat)
    val title = when (at.toLocalDate()) {
        now.toLocalDate() -> stringResource(R.string.dash_next_today, job.name, time)
        now.toLocalDate().plusDays(1) -> stringResource(R.string.dash_next_tomorrow, job.name, time)
        else -> stringResource(R.string.dash_next_date, job.name, at.format(DayFormat), time)
    }
    val conditions = buildList {
        if (job.triggers.wifiOnly) add(stringResource(R.string.sync_next_wifi))
        if (job.triggers.chargingOnly) add(stringResource(R.string.sync_next_charging))
    }
    val interval = intervalText(job.triggers.interval)
    val subtitle = if (conditions.isEmpty()) interval
    else stringResource(R.string.sync_next_conditions, interval, conditions.joinToString(stringResource(R.string.sync_and)))
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerLow)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Avatar(Sym.Schedule, cs.primaryContainer, cs.onPrimaryContainer)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ———————————————————————————————————————— Briques ————————————————————————————————————————

/** Titre de section 16/24/600. */
@Composable
private fun DashSectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = rf(16, 24, 600), color = cs.onSurface)
}

/** Rangée de section (A2) : 24 dp de haut à 24 dp du bloc précédent, titre, puis un bouton texte 14/600 `primary`. */
@Composable
private fun SectionHeader(title: String, action: String, onAction: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 24.dp).height(24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DashSectionTitle(title, Modifier.weight(1f))
        Box(
            Modifier
                .requiredHeight(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(role = Role.Button, onClick = onAction)
                .padding(horizontal = 8.dp),
            contentAlignment = Alignment.Center,
        ) { Text(action, style = rf(14, 20, 600), color = cs.primary, maxLines = 1) }
    }
}

/** Pastille ronde de 40 dp avec une icône 20. */
@Composable
private fun Avatar(icon: String, bg: Color, fg: Color) {
    Box(Modifier.size(40.dp).clip(CircleShape).background(bg), contentAlignment = Alignment.Center) {
        Symbol(icon, size = 20.dp, filled = true, tint = fg, description = null)
    }
}

/** Pastille d'action d'une ligne (« Trancher », « À trancher », « Autoriser ») : 28 dp, `errorContainer`, 12/600. */
@Composable
private fun ActionPill(text: String) {
    Box(
        Modifier.height(28.dp).clip(RoundedCornerShape(14.dp)).background(cs.errorContainer).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = rf(12, 16, 600), color = cs.onErrorContainer, maxLines = 1) }
}

/**
 * Une ligne de groupe du tableau de bord (A2) : 64 dp au moins, padding 10 / 12, écart 12, `surfaceContainerLow`, coins
 * 20/6 ; pastille ronde 40, titre 14/20/600, détail 12/16 ; en fin [trailing] ou un chevron. [icon2], s'il est donné,
 * remplace [icon] (badge d'un stockage).
 */
@Composable
private fun DashRow(
    index: Int,
    count: Int,
    icon: String,
    avatarBg: Color,
    avatarFg: Color,
    title: String,
    subtitle: String,
    modifier: Modifier,
    originKey: String,
    subtitleColor: Color = cs.onSurfaceVariant,
    icon2: String? = null,
    chevron: Boolean = true,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)?,
) {
    val bg = cs.surfaceContainerLow
    Row(
        modifier
            .navOrigin(originKey, bg, radius = 20.dp)
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(groupShape(index, count, outer = 20.dp, inner = 6.dp))
            .background(bg)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Avatar(icon2 ?: icon, avatarBg, avatarFg)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = rf(12, 16), color = subtitleColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        when {
            trailing != null -> trailing()
            chevron && onClick != null -> Symbol(Sym.ChevronRight, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
    }
}
