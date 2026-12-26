package com.allsync.ui.screens.sync

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import com.allsync.sync.RunState
import com.allsync.sync.SyncPhase
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.ActivityDirection
import com.allsync.data.model.ActivityItem
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncRun
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.EndpointInfo
import com.allsync.ui.components.EndpointPair
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.IconActionButton
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.PairLayout
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.SyncProgressCard
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.components.pairDirection
import com.allsync.ui.components.rise
import com.allsync.ui.components.storageRef
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import com.allsync.util.rememberOnline
import kotlinx.coroutines.delay
import java.time.Duration

/**
 * Synchro en cours du job [jobId] (maquette `EnCours.dc.html`) : source ⇄ destination, carte d'avancement dont le
 * pourcentage roule, activité fichier par fichier (les nouvelles lignes montent), `home` → Accueil, Mettre en pause /
 * Reprendre, `schedule` → Historique, ⋮ → Arrêter la synchro (après confirmation, retour à la page d'avant ;
 * arrêtée d'ailleurs ou interrompue par Android, pareil, avec un message court). À la fin,
 * la navigation remplace cet écran par Synchro terminée (MainViewModel).
 */
@Composable
fun EnCoursScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val runs by repo.runs.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val job = rememberLast(jobs.firstOrNull { it.id == jobId }) ?: return
    val local = storageList.firstOrNull { it.id == job.local.storageId } ?: return
    val remote = storageList.firstOrNull { it.id == job.remote.storageId } ?: return
    val live = runs[jobId]
    // Synchro finie ou arrêtée pendant la sortie de l'écran : on garde le dernier état affiché.
    val run = rememberLast(live)
    // Montrée ici, même avant une rotation : elle ne démarre plus, elle est finie.
    val shown = vm.shownRuns[jobId]
    if (live != null) SideEffect { vm.showRun(jobId, live.runId) } else if (shown != null) GoneRun(jobId, shown, vm, nav)
    val haptics = AllSyncTheme.haptics
    var menu by remember { mutableStateOf(false) }
    var confirmStop by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        PageColumn(bottomSpace = BarPageBottom) {
            PageHeader.Detail(job.name, onBack = { nav.back() }) {
                // En cours, ou demandée et pas encore commencée (file, attente du réseau) : on peut l'arrêter.
                if (stoppable(live != null, run != null || shown != null)) {
                    Box {
                        IconActionButton(Sym.MoreVert, onClick = { menu = true })
                        OverflowMenu(
                            menu, { menu = false },
                            listOf(MenuEntry(Sym.Stop, stringResource(R.string.sync_stop)) { confirmStop = true }),
                        )
                    }
                }
            }

            // « Source » du moteur = dossier local (téléphone), « destination » = dossier distant.
            EndpointPair(
                remote = EndpointInfo(remote.type, remote.name, job.remote.path, run?.let { remoteDetail(remote, it) }),
                local = EndpointInfo(local.type, local.name, job.local.path, run?.let { localDetail(it) }),
                direction = job.method.pairDirection(),
                layout = PairLayout.Horizontal,
                modifier = Modifier.padding(top = 16.dp),
            )

            if (run == null) {
                if (shown == null) StartingRow(
                    otherRunning = runs.values.any { !it.atRest },
                    onCancel = {
                        repo.stopSync(jobId)
                        nav.back()
                    },
                )
            } else {
                SyncProgressCard(
                    run, Modifier.padding(top = 12.dp), remaining = remember(run) { estimateRemaining(run) }, method = job.method,
                )
                if (run.activity.isNotEmpty()) {
                    SectionTitle(stringResource(R.string.sync_activity), Modifier.padding(top = 20.dp))
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        run.activity.forEachIndexed { i, item ->
                            key(item.id) { ActivityRow(item, remote, Modifier.rise(i)) }
                        }
                    }
                }
            }
        }

        FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
            IconActionButton(Sym.Home, onClick = { haptics.tick(); nav.home() })
            val paused = run?.paused == true
            // Arrêtée par Android pendant la pause, elle est relancée à la main : même question qu'un lancement.
            val resume = rememberManualStart(if (live?.pausedAtRest == true) listOf(job) else emptyList()) {
                haptics.confirm()
                repo.resumeSync(jobId)
            }
            BarButton(
                stringResource(if (paused) R.string.sync_resume else R.string.sync_pause),
                icon = if (paused) Sym.PlayArrow else Sym.Pause,
                large = true,
                enabled = live != null,
                modifier = Modifier.weight(1f),
                onClick = {
                    if (paused) {
                        resume()
                    } else {
                        haptics.confirm()
                        repo.pauseSync(jobId)
                    }
                },
            )
            IconActionButton(
                Sym.Schedule, onClick = { haptics.tick(); nav.open(Screen.Historique) },
                label = stringResource(R.string.screen_historique),
            )
        }
    }

    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.sync_stop_title),
            text = stringResource(R.string.sync_stop_text),
            confirm = stringResource(R.string.sync_stop_confirm),
            dismiss = stringResource(R.string.sync_stop_keep),
            onConfirm = {
                repo.stopSync(jobId)
                nav.back()
            },
            onDismiss = { confirmStop = false },
        )
    }
}

/**
 * La synchro vient d'être demandée : elle attend son exécutant (ou la fin d'une autre synchro). Android ne la commence
 * pas sans réseau : au bout de quelques secondes, on le dit et on propose d'annuler ; le message suit le réseau.
 */
@Composable
private fun StartingRow(otherRunning: Boolean, onCancel: () -> Unit) {
    val online by rememberOnline()
    var late by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        delay(NO_NETWORK_DELAY_MS)
        late = true
    }
    val waiting = late && !online && !otherRunning
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(Modifier.size(20.dp), color = cs.primary, strokeWidth = 2.dp)
        Text(
            stringResource(if (waiting) R.string.sync_waiting_network else R.string.sync_starting),
            Modifier.weight(1f), style = rf(14, 20), color = cs.onSurfaceVariant,
        )
        if (waiting) TextPillButton(stringResource(R.string.action_cancel), onClick = onCancel)
    }
}

/** Le temps de commencer normalement avant de parler du réseau. */
private const val NO_NETWORK_DELAY_MS = 5_000L

/**
 * La synchro montrée n'existe plus. Finie, Synchro terminée remplace la page aussitôt ; arrêtée depuis la notification
 * ou interrompue par Android, elle n'a pas de résultat : après un court délai, la page se ferme et le dit. Sans effet si
 * on l'a déjà quittée (« Arrêter la synchro » de la page).
 */
@Composable
private fun GoneRun(jobId: Long, runId: Long, vm: MainViewModel, nav: Navigator) {
    val toaster = LocalToaster.current
    val stopped = stringResource(R.string.sync_stopped)
    val interrupted = stringResource(R.string.sync_interrupted)
    LaunchedEffect(runId) {
        delay(GONE_DELAY_MS)
        val state = vm.repository.runState(runId)
        when {
            nav.current != Screen.EnCours(jobId) -> Unit
            state?.finished == true -> nav.onSyncFinished(jobId, runId)
            else -> {
                nav.back()
                toaster.show(if (state == RunState.Cancelled) stopped else interrupted)
            }
        }
    }
}

/** Le temps, pour une synchro finie, de laisser la place à Synchro terminée. */
private const val GONE_DELAY_MS = 1_500L

/** « 1 248 fichiers · 3,4 Go » (le dossier local). */
@Composable
private fun localDetail(run: SyncRun): String =
    pluralStringResource(R.plurals.sync_files_size, run.sourceFiles, formatCount(run.sourceFiles), formatBytes(run.sourceBytes))

/** « WebDAV · 3,3 Go » (le dossier distant). */
@Composable
private fun remoteDetail(remote: Storage, run: SyncRun): String {
    val size = formatBytes(run.destinationBytes)
    return protocolName(remote)?.let { stringResource(R.string.sync_two_parts, it, size) } ?: size
}

/**
 * Temps restant : au débit actuel quand il est connu (volume restant), sinon au rythme moyen des fichiers depuis le
 * début ; inconnu avant le premier fichier.
 */
private fun estimateRemaining(run: SyncRun): Duration? {
    if (run.paused || run.phase != SyncPhase.Transferring) return null
    if (run.totalBytes > 0 && run.bytesPerSecond > 0) {
        return Duration.ofSeconds(((run.totalBytes - run.doneBytes).coerceAtLeast(0)) / run.bytesPerSecond)
    }
    if (run.doneFiles <= 0) return null
    val elapsed = Duration.between(run.startedAt, AppClock.now()).seconds.coerceAtLeast(1)
    return Duration.ofSeconds(elapsed * (run.totalFiles - run.doneFiles) / run.doneFiles)
}

/**
 * Une ligne d'activité : 60 dp, rayon 16, `surfaceContainerLow` ; vignette 40 r12 (`primaryContainer`, coche verte
 * pour un fichier identique) ; « Envoi vers Nextcloud · 248 Ko » ; flèche `primary` (envoi), flèche couleur du stockage
 * (réception) ou « OK » vert.
 */
@Composable
private fun ActivityRow(item: ActivityItem, remote: Storage, modifier: Modifier) {
    val good = AllSyncTheme.storage.smb
    val remoteRoles = AllSyncTheme.storage[remote.type]
    val unchanged = item.direction == ActivityDirection.Unchanged
    val conflict = item.direction == ActivityDirection.Conflict
    val (thumbBg, thumbFg) = when {
        unchanged -> good.container to good.onContainer
        conflict -> cs.errorContainer to cs.onErrorContainer
        else -> cs.primaryContainer to cs.onPrimaryContainer
    }
    val subtitle = when (item.direction) {
        ActivityDirection.Sent -> stringResource(R.string.sync_activity_sent, storageRef(remote.name), formatBytes(item.sizeBytes))
        ActivityDirection.Received -> stringResource(R.string.sync_activity_received, storageRef(remote.name), formatBytes(item.sizeBytes))
        ActivityDirection.Unchanged -> stringResource(R.string.sync_activity_unchanged)
        ActivityDirection.Conflict -> stringResource(R.string.sync_activity_conflict)
    }
    ListRowFrame(
        icon = if (unchanged) Sym.Check else fileIcon(item.kind),
        thumbBg = thumbBg, thumbFg = thumbFg,
        title = item.fileName, subtitle = subtitle, modifier = modifier,
    ) {
        when (item.direction) {
            ActivityDirection.Sent -> Symbol(Sym.ArrowForward, tint = cs.primary, description = null)
            ActivityDirection.Received -> Symbol(Sym.ArrowBack, tint = remoteRoles.accent, description = null)
            ActivityDirection.Unchanged -> Text(stringResource(R.string.sync_activity_ok), style = rf(12, 16, 600), color = good.accent)
            ActivityDirection.Conflict -> Symbol(Sym.Warning, tint = cs.error, description = null)
        }
    }
}

/** « Arrêter » est proposé pendant la synchro et tant qu'elle attend de commencer, pas une fois finie. */
internal fun stoppable(live: Boolean, shownBefore: Boolean): Boolean = live || !shownBefore
