package com.allsync.ui.screens.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.screens.config.ChoiceDialog
import com.allsync.util.NameForm
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Analysis
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.ConflictCard
import com.allsync.ui.components.ConflictSide
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.IconActionButton
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StatGrid
import com.allsync.ui.components.StatTileData
import com.allsync.ui.components.rise
import com.allsync.ui.components.storageRef
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.pages.fadeThrough
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.sync.SyncPlan
import com.allsync.util.AppClock
import com.allsync.util.formatCount
import java.time.Duration

/** Les puces de filtre de l'Analyse. */
private enum class AnalysisFilter(val label: Int) {
    All(R.string.sync_filter_all),
    ToCopy(R.string.sync_filter_to_copy),
    Conflicts(R.string.sync_filter_conflicts),
    Ignored(R.string.sync_filter_ignored),
    ;

    /** « À envoyer », « À recevoir » ou « À copier » (à double sens) pour la puce des fichiers à transférer. */
    fun label(method: SyncMethod): Int = if (this != ToCopy) label else when (method.direction) {
        SyncDirection.Send -> R.string.sync_filter_to_send
        SyncDirection.Receive -> R.string.sync_filter_to_receive
        SyncDirection.TwoWay -> R.string.sync_filter_to_copy
    }
}

/** Libellé de la tuile des fichiers à transférer : « à envoyer vers le NAS », « à recevoir », « à synchroniser ». */
@Composable
private fun toCopyTile(method: SyncMethod, remoteRef: String): String = when (method.direction) {
    SyncDirection.Send -> stringResource(R.string.sync_tile_to_send, remoteRef)
    SyncDirection.Receive -> stringResource(R.string.sync_tile_to_receive)
    SyncDirection.TwoWay -> stringResource(R.string.sync_tile_to_copy, remoteRef)
}

/**
 * Analyse du job [jobId] (maquette `Analyse.dc.html`) : compteurs 2 × 2, puces de filtre, conflits dont un seul est
 * déplié à la fois (le retour le replie d'abord), « Synchroniser N fichiers » → Synchro en cours à la place de
 * l'Analyse, même s'il reste des conflits à trancher (ils sont laissés de côté). Sans analyse prête, elle est lancée
 * et l'écran attend.
 */
@Composable
fun AnalyseScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val analyses by repo.analyses.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val job = rememberLast(jobs.firstOrNull { it.id == jobId }) ?: return
    // Le téléphone (versions locales des conflits) et le stockage distant.
    val local = storageList.firstOrNull { it.id == job.local.storageId } ?: return
    val remote = storageList.firstOrNull { it.id == job.remote.storageId } ?: return
    val current = analyses[jobId]
    val errors by repo.analysisErrors.collectAsStateWithLifecycle()
    val failed = errors[jobId]
    var ruleDialog by rememberSaveable { mutableStateOf(false) }
    val analysis = rememberLast(current)
    val haptics = AllSyncTheme.haptics
    val runs by repo.runs.collectAsStateWithLifecycle()
    // « Synchroniser » touché : la page s'en va, elle garde son contenu et ne relance rien.
    var leaving by remember { mutableStateOf(false) }

    // Une analyse trop vieille ne dit plus l'état des dossiers (le moteur ne la rejouerait pas) : on la refait.
    LaunchedEffect(jobId) {
        if (jobId in repo.runs.value) return@LaunchedEffect
        val ready = repo.analyses.value[jobId]
        val old = ready?.createdAt?.let { Duration.between(it, AppClock.now()).toMillis() >= SyncPlan.MAX_AGE_MS } ?: false
        if (ready == null || old) repo.analyze(jobId)
    }
    // Analyse périmée sous nos yeux (une synchro planifiée est passée) : on la refait une fois la synchro finie. Après un
    // échec, c'est « Réessayer » qui relance.
    val missing = current == null && failed == null && jobId !in runs && !leaving
    LaunchedEffect(jobId, missing) { if (missing) repo.analyze(jobId) }
    val fresh = current != null || leaving

    var filter by rememberSaveable {
        mutableStateOf(if (analysis == null || analysis.conflicts.isNotEmpty()) AnalysisFilter.Conflicts else AnalysisFilter.All)
    }
    var expanded by rememberSaveable { mutableStateOf(analysis?.conflicts?.firstOrNull()?.id) }
    // Analyse arrivée après l'ouverture : même état de départ que la maquette (Conflits, le premier déplié).
    var defaulted by rememberSaveable { mutableStateOf(analysis != null) }
    LaunchedEffect(analysis != null) {
        if (!defaulted && analysis != null) {
            filter = if (analysis.conflicts.isNotEmpty()) AnalysisFilter.Conflicts else AnalysisFilter.All
            expanded = analysis.conflicts.firstOrNull()?.id
            defaulted = true
        }
    }
    ToolBack(expanded != null) { expanded = null }

    Box(Modifier.fillMaxSize()) {
        PageColumn(bottomSpace = BarPageBottom) {
            PageHeader.DetailSub(
                title = stringResource(R.string.sync_analysis_title, job.name),
                onBack = { nav.back() },
                subtitle = analysis?.takeIf { fresh }?.let {
                    pluralStringResource(
                        R.plurals.sync_analysis_compared, it.comparedFiles, formatCount(it.comparedFiles), durationText(it.duration),
                    )
                } ?: stringResource(R.string.sync_analysis_loading),
            )

            if (!fresh && failed != null) {
                // L'analyse a échoué (stockage injoignable, mot de passe refusé…) : la raison et « Réessayer ».
                // Une erreur de connexion vient du stockage distant ; une erreur de dossier peut venir du téléphone.
                val blamed = if (failed.error.connectionLevel || !remote.isPhone) remote else local
                Column(
                    Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(24.dp)).background(cs.errorContainer)
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        storageErrorText(failed.error, blamed.name),
                        style = rf(14, 20), color = cs.onErrorContainer,
                    )
                    TextPillButton(
                        stringResource(R.string.dash_retry), onClick = { haptics.tick(); repo.analyze(jobId) },
                        icon = Sym.Refresh, color = cs.onErrorContainer,
                    )
                }
                return@PageColumn
            }

            if (analysis == null || !fresh) {
                Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(32.dp), color = cs.primary)
                }
                return@PageColumn
            }

            val phone = AllSyncTheme.storage.phone
            val good = AllSyncTheme.storage.smb
            StatGrid(
                listOf(
                    StatTileData(
                        formatCount(analysis.toCopy), toCopyTile(job.method, storageRef(remote.name)),
                        phone.container, phone.onContainer,
                    ),
                    StatTileData(
                        formatCount(analysis.conflicts.size),
                        pluralStringResource(R.plurals.sync_tile_conflicts, analysis.conflicts.size),
                        cs.errorContainer, cs.onErrorContainer,
                    ),
                    StatTileData(
                        formatCount(analysis.ignored), pluralStringResource(R.plurals.sync_tile_ignored, analysis.ignored),
                        cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant,
                    ),
                    StatTileData(
                        formatCount(analysis.identical), pluralStringResource(R.plurals.sync_tile_identical, analysis.identical),
                        good.container, good.onContainer,
                    ),
                ),
                Modifier.padding(top = 16.dp),
            )

            val groupLabel = stringResource(R.string.sync_filter_group)
            Row(
                Modifier.padding(top = 16.dp).horizontalScroll(rememberScrollState()).selectableGroup().semantics { contentDescription = groupLabel },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AnalysisFilter.entries.forEach { f ->
                    AllSyncFilterChip(stringResource(f.label(job.method)), filter == f, onClick = { filter = f })
                }
            }

            AnimatedContent(filter, Modifier.padding(top = 12.dp), transitionSpec = { fadeThrough() }, label = "analysisFilter") { f ->
                AnalysisList(
                    f, analysis, job.method,
                    localSide = ConflictSide(local.name, AllSyncTheme.storage[local.type].accent),
                    remoteSide = ConflictSide(remote.name, AllSyncTheme.storage[remote.type].accent),
                    remoteName = remote.name,
                    expanded = expanded,
                    onToggle = { id -> expanded = if (expanded == id) null else id },
                    onChoose = { id, choice -> repo.resolveConflict(jobId, id, choice) },
                )
            }
        }

        FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
            // Règle pour tous les conflits : une même version pour chacun (garder celle du téléphone, du distant, ou les deux).
            IconActionButton(
                Sym.Tune, onClick = { haptics.tick(); ruleDialog = true },
                enabled = fresh && (analysis?.conflicts?.size ?: 0) > 0, label = stringResource(R.string.sync_rule_all_conflicts),
            )
            val count = analysis?.filesToSync ?: 0
            BarButton(
                pluralStringResource(R.plurals.sync_sync_files, count, formatCount(count)),
                icon = Sym.PlayArrow, large = true, enabled = fresh && count > 0,
                modifier = Modifier.weight(1f),
                onClick = {
                    haptics.confirm()
                    leaving = true
                    repo.startSync(jobId, fromAnalysis = true)
                    nav.replaceTop(Screen.EnCours(jobId))
                },
            )
        }
    }

    RuleDialogHost(
        ruleDialog,
        localName = storageRef(local.name, NameForm.De),
        remoteName = storageRef(remote.name, NameForm.De),
        onChoose = { choice ->
            ruleDialog = false
            haptics.confirm()
            repo.resolveAllConflicts(jobId, choice)
        },
        onDismiss = { ruleDialog = false },
    )
}

@Composable
private fun RuleDialogHost(
    show: Boolean,
    localName: String,
    remoteName: String,
    onChoose: (ConflictChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!show) return
    ChoiceDialog<ConflictChoice?>(
        title = stringResource(R.string.sync_rule_all_conflicts),
        options = listOf(
            ConflictChoice.Local to stringResource(R.string.sync_rule_keep, localName),
            ConflictChoice.Remote to stringResource(R.string.sync_rule_keep, remoteName),
            ConflictChoice.Both to stringResource(R.string.sync_rule_both),
        ),
        selected = null,
        onSelect = { it?.let(onChoose) },
        onDismiss = onDismiss,
    )
}

@Composable
private fun AnalysisList(
    filter: AnalysisFilter,
    analysis: Analysis,
    method: SyncMethod,
    localSide: ConflictSide,
    remoteSide: ConflictSide,
    remoteName: String,
    expanded: Long?,
    onToggle: (Long) -> Unit,
    onChoose: (Long, com.allsync.data.model.ConflictChoice) -> Unit,
) {
    val phone = AllSyncTheme.storage.phone
    val remoteRef = storageRef(remoteName)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var index = 0
        if (filter == AnalysisFilter.All || filter == AnalysisFilter.ToCopy) {
            // Les déplacements (« … puis supprimer ») sont comptés dans toCopy, mais montrés à part.
            val n = analysis.toCopy - analysis.toMove
            val (rowTitle, rowSub, rowIcon) = when (method.direction) {
                SyncDirection.Send -> Triple(R.plurals.sync_row_to_send, stringResource(R.string.sync_row_to_send_sub, remoteRef), Sym.ArrowForward)
                SyncDirection.Receive -> Triple(R.plurals.sync_row_to_receive, stringResource(R.string.sync_row_to_receive_sub, remoteRef), Sym.ArrowBack)
                SyncDirection.TwoWay -> Triple(R.plurals.sync_row_to_copy, stringResource(R.string.sync_row_to_copy_sub, remoteRef), Sym.SwapHoriz)
            }
            if (n > 0 || analysis.toMove == 0) {
                ListRowFrame(
                    rowIcon, phone.container, phone.onContainer,
                    pluralStringResource(rowTitle, n, formatCount(n)), rowSub,
                    Modifier.rise(index++), height = 64, radius = 20,
                )
            }
            // « … puis supprimer » : copiés, vérifiés, puis supprimés du côté qui envoie (le garde-fou ne les bloque pas).
            if (analysis.toMove > 0) {
                val m = analysis.toMove
                val sending = method.direction == SyncDirection.Send
                ListRowFrame(
                    if (sending) Sym.MoveUp else Sym.MoveDown, cs.errorContainer, cs.onErrorContainer,
                    pluralStringResource(if (sending) R.plurals.sync_row_to_move_send else R.plurals.sync_row_to_move_receive, m, formatCount(m)),
                    if (sending) stringResource(R.string.sync_row_to_move_send_sub)
                    else stringResource(R.string.sync_row_to_move_receive_sub, storageRef(remoteName, NameForm.De)),
                    Modifier.rise(index++), height = 64, radius = 20,
                )
            }
            // Les suppressions sont toujours montrées avant « Synchroniser » (c'est ce qui lève le garde-fou).
            listOf(
                analysis.toDeleteOnRemote to stringResource(R.string.sync_row_to_delete_sub, remoteRef),
                analysis.toDeleteOnLocal to stringResource(R.string.sync_row_to_delete_phone_sub),
            )
                .filter { it.first > 0 }
                .forEach { (d, where) ->
                    ListRowFrame(
                        Sym.Delete, cs.errorContainer, cs.onErrorContainer,
                        pluralStringResource(R.plurals.sync_row_to_delete, d, formatCount(d)),
                        where,
                        Modifier.rise(index++), height = 64, radius = 20,
                    )
                }
        }
        if (filter == AnalysisFilter.All || filter == AnalysisFilter.Conflicts) {
            if (analysis.conflicts.isEmpty() && filter == AnalysisFilter.Conflicts) {
                Text(stringResource(R.string.sync_no_conflict), style = rf(14, 20), color = cs.onSurfaceVariant)
            }
            analysis.conflicts.forEach { c ->
                ConflictCard(
                    conflict = c, source = localSide, destination = remoteSide,
                    expanded = expanded == c.id,
                    onToggle = { onToggle(c.id) },
                    onChoose = { onChoose(c.id, it) },
                    modifier = Modifier.rise(index++),
                )
            }
        }
        if (filter == AnalysisFilter.All || filter == AnalysisFilter.Ignored) {
            val n = analysis.ignored
            ListRowFrame(
                Sym.FilterAlt, cs.surfaceContainerHigh, cs.onSurfaceVariant,
                pluralStringResource(R.plurals.sync_row_ignored, n, formatCount(n)),
                stringResource(R.string.sync_row_ignored_sub),
                Modifier.rise(index++), height = 64, radius = 20,
            )
        }
    }
}
