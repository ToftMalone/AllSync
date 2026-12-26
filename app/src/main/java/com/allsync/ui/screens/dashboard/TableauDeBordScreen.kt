package com.allsync.ui.screens.dashboard

import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.graphics.shapes.RoundedPolygon
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.alerts.AlertRules
import com.allsync.data.model.Alert
import com.allsync.data.model.AppPermission
import com.allsync.data.model.DashboardState
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.Job
import com.allsync.data.model.PermissionState
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncRun
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.sync.SyncPhase
import com.allsync.ui.components.IconCircleButton
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.SideInsets
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.pop
import com.allsync.ui.components.rememberSpin
import com.allsync.ui.components.rise
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.components.spinning
import com.allsync.ui.pages.LocalDockSpace
import com.allsync.ui.screens.config.relativeAgo
import com.allsync.ui.screens.sync.failureScreen
import com.allsync.ui.screens.sync.failureText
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
import java.time.LocalDateTime
import kotlin.random.Random
import kotlinx.coroutines.launch

/** Taille de la forme d'état au centre de l'Accueil. */
private val StateShapeSize = 184.dp
private val StateHaloSize = 232.dp

/**
 * L'onglet Accueil, le tableau de bord minimaliste (validé par Thomas le 20/12/2026) : il dit d'un coup d'œil si tout
 * va bien, et rien d'autre.
 *
 * - En-tête « AllSync » / une phrase rigolote tirée au lancement ([Greetings]), `tune` → Réglages.
 * - Au centre, une grande étoile qui tourne lentement : coche verte (tout va bien), `warning` orange (léger souci) ou
 *   `error` rouge (problème), selon la gravité des alertes (`AlertRules.state`, docs/spec/etape2.md §7) ; dessous
 *   « Tout est à jour » / « 2 points à vérifier » / « 1 problème », puis la dernière synchro.
 * - Une synchro en cours : une pastille « Documents se synchronise · 62 % » (→ Synchro en cours) ; plusieurs :
 *   « 2 synchros en cours » (→ onglet Jobs).
 * - Orange ou rouge : « Voir » ouvre la feuille « À vérifier », toutes les alertes (problèmes d'abord), chacune avec
 *   son action.
 *
 * À l'ouverture, la joignabilité des stockages et l'espace du téléphone sont relus (au plus une fois par minute).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TableauDeBordScreen(vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val summary by repo.dashboard.collectAsStateWithLifecycle()
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val runs by repo.runs.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val permissions by repo.permissions.collectAsStateWithLifecycle()
    val shownPage = nav.state.collectAsStateWithLifecycle().value.current
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    val jobsById = remember(jobs) { jobs.associateBy { it.id } }
    val now = rememberNow()
    var sheet by rememberSaveable { mutableStateOf(false) }
    var offline by remember { mutableStateOf<Alert.StorageUnreachable?>(null) }

    LaunchedEffect(Unit) { vm.refreshStorages() }

    // Les synchros en cours, dans l'ordre des jobs.
    val running = jobs.mapNotNull { job -> runs[job.id]?.let { job to it } }
    val state = summary.state
    val status = WindowInsets.statusBars.asPaddingValues()
    val navBar = WindowInsets.navigationBars.asPaddingValues()

    Column(
        Modifier.fillMaxSize().windowInsetsPadding(SideInsets).padding(start = 16.dp, end = 16.dp, top = status.calculateTopPadding()),
    ) {
        PageHeader.Tab(
            title = stringResource(R.string.brand_name),
            subtitle = Greetings.ofThisLaunch(),
            actions = { IconCircleButton(Sym.Tune, onClick = { nav.open(Screen.Reglages) }) },
        )
        // L'état, centré dans la place laissée entre l'en-tête et le dock ; défile si la police est très grande.
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val bottom = LocalDockSpace.current + navBar.calculateBottomPadding()
            val minHeight = maxHeight
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                Column(
                    Modifier.fillMaxWidth().heightIn(min = minHeight).padding(top = 16.dp, bottom = bottom),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                    StateShape(state, Modifier.rise(0))
                    Text(
                        stateTitle(summary),
                        Modifier.padding(top = 28.dp).semantics { heading() }.rise(1),
                        style = gs(28, 36, 500), color = cs.onSurface, textAlign = TextAlign.Center,
                    )
                    Text(
                        when {
                            summary.lastSyncAt != null -> stringResource(R.string.dash_last_sync, relativeAgo(summary.lastSyncAt!!, now))
                            summary.jobsTotal == 0 -> stringResource(R.string.dash_hero_no_job)
                            else -> stringResource(R.string.dash_no_sync_yet)
                        },
                        Modifier.padding(top = 6.dp).rise(2),
                        style = rf(14, 20), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                    )
                    if (running.isNotEmpty()) {
                        RunningPill(running, Modifier.padding(top = 20.dp).rise(3)) {
                            if (running.size == 1) nav.open(Screen.EnCours(running.single().first.id))
                            else nav.selectTab(Tab.Jobs)
                        }
                    }
                    if (state != DashboardState.Ok) {
                        PillButton(
                            stringResource(R.string.dash_see), onClick = { sheet = true },
                            modifier = Modifier.padding(top = if (running.isEmpty()) 28.dp else 16.dp).rise(4),
                            style = PillStyle.Tonal,
                        )
                    }
                }
            }
        }
    }

    // Plus rien à vérifier, ou une page ouverte par-dessus (notification touchée) : la feuille se referme d'elle-même,
    // et ne se rouvre pas au retour.
    if (sheet && (summary.alerts.isEmpty() || shownPage != Screen.TableauDeBord)) sheet = false
    if (sheet) {
        AlertsSheet(
            alerts = summary.alerts,
            jobs = jobsById,
            storages = storages,
            permissions = permissions,
            now = now,
            nav = nav,
            onOffline = { offline = it },
            onRecreate = { vm.recreateJob(it) },
            onDismiss = { sheet = false },
        )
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

// ———————————————————————————————————————— En-tête et état ————————————————————————————————————————

/** Un mot d'accueil ou une blague de synchro, tiré une fois par lancement de l'app, comme dans All Radio Tools. */
object Greetings {
    /** Le tirage de ce lancement ; les captures d'écran le fixent. */
    var draw: Int = Random.nextInt(Int.MAX_VALUE)

    @Composable
    fun ofThisLaunch(): String {
        val all = stringArrayResource(R.array.dash_greetings)
        return all[draw % all.size]
    }
}

/** « Tout est à jour », « 2 points à vérifier » (orange), « 1 problème » (rouge) : toutes les alertes sont comptées. */
@Composable
private fun stateTitle(summary: DashboardSummary): String {
    val n = summary.alerts.size
    return when (summary.state) {
        DashboardState.Ok -> stringResource(R.string.dash_hero_ok)
        DashboardState.Warning -> pluralStringResource(R.plurals.dash_state_warning, n, formatCount(n))
        DashboardState.Problem -> pluralStringResource(R.plurals.dash_state_problem, n, formatCount(n))
    }
}

/**
 * La forme d'état, avec les formes expressives d'All Radio Tools, une par état : cookie à 9 côtés vert (coche), trèfle
 * à 4 feuilles orange (attention), cookie à 7 côtés rouge (erreur). Deux couches comme les badges d'accueil d'ART : un
 * halo de la même forme en couleur de conteneur (232 dp) qui tourne en sens inverse, et la forme pleine (184 dp) qui
 * tourne lentement, l'icône de 80 dp restant droite. À chaque changement d'état, les deux couches et l'icône entrent en
 * « pop » décalés de 90 ms (comme la grille d'accueil d'ART) ; couleurs en fondu (200 ms emphasized).
 */
@Composable
private fun StateShape(state: DashboardState, modifier: Modifier) {
    val good = AllSyncTheme.storage.smb
    val warning = AllSyncTheme.storage.warning
    data class Look(val shape: RoundedPolygon, val accent: Color, val onAccent: Color, val halo: Color, val icon: String, val spinMs: Int)
    val look = when (state) {
        DashboardState.Ok -> Look(MaterialShapes.Cookie9Sided, good.accent, good.onAccent, good.container, Sym.Check, 30_000)
        DashboardState.Warning -> Look(MaterialShapes.Clover4Leaf, warning.accent, warning.onAccent, warning.container, Sym.Warning, 40_000)
        DashboardState.Problem -> Look(MaterialShapes.Cookie7Sided, cs.error, cs.onError, cs.errorContainer, Sym.Error, 24_000)
    }
    val spec = tween<Color>(200, easing = Motion.Emphasized)
    val shapeColor by animateColorAsState(look.accent, spec, label = "stateBg")
    val iconColor by animateColorAsState(look.onAccent, spec, label = "stateFg")
    val haloColor by animateColorAsState(look.halo, spec, label = "stateHalo")
    val shape = look.shape.toShape()
    val description = stringResource(
        when (state) {
            DashboardState.Ok -> R.string.dash_state_ok_icon
            DashboardState.Warning -> R.string.dash_state_warning_icon
            DashboardState.Problem -> R.string.dash_state_problem_icon
        },
    )
    Box(modifier.size(StateHaloSize), contentAlignment = Alignment.Center) {
        Box(
            Modifier.matchParentSize().pop(key = state).spinning(rememberSpin(look.spinMs + 10_000, reverse = true))
                .clip(shape).background(haloColor),
        )
        Box(
            Modifier.size(StateShapeSize).pop(90, key = state).spinning(rememberSpin(look.spinMs))
                .clip(shape).background(shapeColor),
        )
        Symbol(look.icon, size = 80.dp, filled = true, tint = iconColor, description = description, modifier = Modifier.pop(180, key = state))
    }
}

// ———————————————————————————————————————— Synchros en cours ————————————————————————————————————————

/**
 * Les synchros en cours, en une pastille de 40 dp (`primaryContainer`, icône `sync` 18, 14/600) : « Documents se
 * synchronise · 62 % », ou « 2 synchros en cours ». En pause : « Documents · en pause », icône `pause` ; « 1 synchro en
 * cours · 1 en pause ».
 */
@Composable
private fun RunningPill(running: List<Pair<Job, SyncRun>>, modifier: Modifier, onClick: () -> Unit) {
    val paused = running.count { (_, run) -> run.paused }
    val text = if (running.size == 1 && paused == 1) {
        stringResource(R.string.dash_two_parts, running.single().first.name, stringResource(R.string.dash_run_paused))
    } else if (running.size == 1) {
        val (job, run) = running.single()
        val title = stringResource(R.string.sync_hero_title, job.name)
        val state = if (run.phase == SyncPhase.Transferring) stringResource(R.string.contenu_percent, run.percent)
        else runStateText(run)
        if (state != null) stringResource(R.string.dash_two_parts, title, state) else title
    } else if (paused == running.size) {
        pluralStringResource(R.plurals.dash_runs_paused, paused, paused)
    } else {
        val active = running.size - paused
        val title = pluralStringResource(R.plurals.dash_runs_title, active, active)
        if (paused == 0) title else stringResource(R.string.dash_two_parts, title, stringResource(R.string.sync_home_paused, paused))
    }
    Row(
        modifier
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(cs.primaryContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
        Symbol(if (paused == running.size) Sym.Pause else Sym.Sync, size = 18.dp, filled = true, tint = cs.onPrimaryContainer, description = null)
        Text(text, style = rf(14, 20, 600), color = cs.onPrimaryContainer, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** « 12,4 Mo/s », « connexion… », « comparaison… » (après le trajet du job). */
@Composable
private fun runStateText(run: SyncRun): String? = when {
    run.phase == SyncPhase.Connecting -> stringResource(R.string.dash_phase_connecting)
    run.phase == SyncPhase.Scanning -> stringResource(R.string.dash_phase_scanning)
    run.phase == SyncPhase.Comparing -> stringResource(R.string.dash_phase_comparing)
    run.phase == SyncPhase.Finalizing -> stringResource(R.string.dash_phase_finalizing)
    run.bytesPerSecond > 0 -> stringResource(R.string.contenu_progress_rate, formatBytes(run.bytesPerSecond, oneDecimalBelow = 100.0))
    else -> null
}

// ———————————————————————————————————————— À vérifier ————————————————————————————————————————

/**
 * La feuille « À vérifier » (même facture que les feuilles de choix : `ModalBottomSheet`, titre `gs(24,30,500)`,
 * marges 16) : toutes les alertes, les problèmes d'abord. Toucher une ligne referme la feuille puis lance son action.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AlertsSheet(
    alerts: List<Alert>,
    jobs: Map<Long, Job>,
    storages: Map<Long, Storage>,
    permissions: PermissionState,
    now: LocalDateTime,
    nav: Navigator,
    onOffline: (Alert.StorageUnreachable) -> Unit,
    onRecreate: (Long) -> Unit,
    onDismiss: () -> Unit,
) {
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()
    val then: (() -> Unit) -> Unit = { action ->
        scope.launch { state.hide() }.invokeOnCompletion {
            if (!state.isVisible) onDismiss()
            action()
        }
    }
    val sorted = remember(alerts) { AlertRules.bySeverity(alerts) }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surface) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            ) {
            Text(
                stringResource(R.string.dash_to_check), Modifier.padding(start = 4.dp, bottom = 16.dp).semantics { heading() },
                style = gs(24, 30, 500), color = cs.onSurface,
            )
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                sorted.forEachIndexed { i, alert ->
                    key(alert.key) {
                        AlertRow(
                            alert = alert,
                            index = i,
                            count = sorted.size,
                            jobs = jobs,
                            storages = storages,
                            permissions = permissions,
                            now = now,
                            nav = nav,
                            onOffline = onOffline,
                            onRecreate = onRecreate,
                            then = then,
                        )
                    }
                }
            }
        }
    }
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
    then: (() -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val colors = AllSyncTheme.storage
    val neutral = AccentRoles(cs.onSurfaceVariant, cs.surface, cs.surfaceContainerHigh, cs.onSurfaceVariant)
    fun jobRoles(id: Long): Pair<AccentRoles, String> {
        val job = jobs[id]
        val type = job?.let { storages[it.accentEndpoint.storageId]?.type } ?: StorageType.PHONE
        return colors[type] to type.shapeSpec().icon
    }
    val open: (Screen) -> Unit = { screen -> then { nav.open(screen) } }
    val jobName = { id: Long -> jobs[id]?.name ?: "" }
    val storageName = { id: Long -> storages[id]?.name ?: "" }
    when (alert) {
        is Alert.Conflicts -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                pluralStringResource(R.plurals.dash_alert_conflicts, alert.count, formatCount(alert.count)),
                trailing = { ActionPill(stringResource(R.string.dash_decide)) },
            ) { open(Screen.Analyse(alert.jobId)) }
        }
        is Alert.ChoicesToApply -> {
            // Tranchés, pas encore faits : l'Analyse, où « Synchroniser » les applique.
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                pluralStringResource(R.plurals.dash_alert_choices, alert.count, formatCount(alert.count)),
            ) { open(Screen.Analyse(alert.jobId)) }
        }
        is Alert.JobInvalid -> {
            // Job v0.1 à recréer : « Recréer » ouvre l'étape 1 pré-remplie, sans le dossier du mauvais côté.
            DashRow(
                index, count, Sym.Warning, cs.errorContainer, cs.onErrorContainer, jobName(alert.jobId),
                stringResource(R.string.dash_alert_invalid),
                trailing = { ActionPill(stringResource(R.string.sync_job_recreate)) },
            ) { then { onRecreate(alert.jobId) } }
        }
        is Alert.RunFailed -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                stringResource(R.string.dash_alert_failed, failureText(alert.failure, storages)),
                subtitleColor = cs.error,
                // Suppressions à confirmer : l'Analyse ; identité à vérifier : la page du stockage.
            ) { open(failureScreen(alert.failure, alert.jobId) ?: Screen.Job(alert.jobId)) }
        }
        is Alert.FilesNotCopied -> {
            val (roles, icon) = jobRoles(alert.jobId)
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                notCopiedText(alert.count, alert.mainKind),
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
                stringResource(R.string.dash_alert_unreachable, storageName(alert.storageId)), sub,
                icon2 = type.shapeSpec().icon,
            ) { then { onOffline(alert) } }
        }
        is Alert.StorageAuth -> {
            val type = storages[alert.storageId]?.type ?: StorageType.SMB
            DashRow(
                index, count, type.shapeSpec().icon, neutral.container, neutral.onContainer,
                stringResource(R.string.dash_alert_auth, storageName(alert.storageId)),
                stringResource(R.string.dash_alert_auth_sub),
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
                trailing = { ActionPill(stringResource(R.string.dash_allow)) },
            ) { then { openPermissionSettings(context, alert.permission) } }
        }
        is Alert.LowSpace -> {
            val type = storages[alert.storageId]?.type ?: StorageType.SMB
            val roles = colors[type]
            val pct = (alert.freeBytes * 100 / alert.totalBytes.coerceAtLeast(1)).toInt()
            DashRow(
                index, count, type.shapeSpec().icon, roles.container, roles.onContainer,
                stringResource(R.string.dash_alert_low_space, storageName(alert.storageId)),
                stringResource(R.string.dash_alert_low_space_sub, pct, formatBytes(alert.freeBytes)),
            ) { then { nav.selectTab(Tab.Storages) } }
        }
        is Alert.MissedSchedule -> {
            val (roles, icon) = jobRoles(alert.jobId)
            val missed = pluralStringResource(R.plurals.dash_alert_missed, alert.missed, formatCount(alert.missed))
            DashRow(
                index, count, icon, roles.container, roles.onContainer, jobName(alert.jobId),
                if (permissions.batteryOptimized) stringResource(R.string.dash_two_parts, missed, stringResource(R.string.dash_alert_missed_battery))
                else missed,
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
 * Une ligne de groupe de la feuille « À vérifier » (A2) : 64 dp au moins, padding 10 / 12, écart 12, `surfaceContainerLow`, coins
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
    subtitleColor: Color = cs.onSurfaceVariant,
    icon2: String? = null,
                trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val bg = cs.surfaceContainerLow
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 64.dp)
            .clip(groupShape(index, count, outer = 20.dp, inner = 6.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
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
            else -> Symbol(Sym.ChevronRight, size = 24.dp, tint = cs.onSurfaceVariant, description = null)
        }
    }
}
