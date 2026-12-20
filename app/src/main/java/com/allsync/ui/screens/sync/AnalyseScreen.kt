package com.allsync.ui.screens.sync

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
import com.allsync.util.formatCount

/** Les puces de filtre de l'Analyse. */
private enum class AnalysisFilter(val label: Int) {
    All(R.string.sync_filter_all),
    ToCopy(R.string.sync_filter_to_copy),
    Conflicts(R.string.sync_filter_conflicts),
    Ignored(R.string.sync_filter_ignored),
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
    val source = storageList.firstOrNull { it.id == job.source.storageId } ?: return
    val dest = storageList.firstOrNull { it.id == job.destination.storageId } ?: return
    val current = analyses[jobId]
    val analysis = rememberLast(current)
    val haptics = AllSyncTheme.haptics

    // Pas encore d'analyse (ouverte depuis l'Accueil ou l'Historique) : on la lance.
    LaunchedEffect(jobId) { if (repo.analyses.value[jobId] == null) repo.analyze(jobId) }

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
                subtitle = analysis?.let {
                    pluralStringResource(
                        R.plurals.sync_analysis_compared, it.comparedFiles, formatCount(it.comparedFiles), durationText(it.duration),
                    )
                } ?: stringResource(R.string.sync_analysis_loading),
            )

            if (analysis == null) {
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
                        formatCount(analysis.toCopy), stringResource(R.string.sync_tile_to_copy, storageRef(dest.name)),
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
                    AllSyncFilterChip(stringResource(f.label), filter == f, onClick = { filter = f })
                }
            }

            AnimatedContent(filter, Modifier.padding(top = 12.dp), transitionSpec = { fadeThrough() }, label = "analysisFilter") { f ->
                AnalysisList(
                    f, analysis,
                    sourceSide = ConflictSide(source.name, AllSyncTheme.storage[source.type].accent),
                    destSide = ConflictSide(dest.name, AllSyncTheme.storage[dest.type].accent),
                    destName = dest.name,
                    expanded = expanded,
                    onToggle = { id -> expanded = if (expanded == id) null else id },
                    onChoose = { id, choice -> repo.resolveConflict(jobId, id, choice) },
                )
            }
        }

        FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
            // Règle commune non définie (SPEC 10.B Q28) : bouton visible mais inactif.
            IconActionButton(Sym.Tune, onClick = {}, enabled = false, label = stringResource(R.string.sync_rule_all_conflicts))
            val count = analysis?.filesToSync ?: 0
            BarButton(
                pluralStringResource(R.plurals.sync_sync_files, count, formatCount(count)),
                icon = Sym.PlayArrow, large = true, enabled = analysis != null && count > 0,
                modifier = Modifier.weight(1f),
                onClick = {
                    haptics.confirm()
                    repo.startSync(jobId)
                    nav.replaceTop(Screen.EnCours(jobId))
                },
            )
        }
    }
}

@Composable
private fun AnalysisList(
    filter: AnalysisFilter,
    analysis: Analysis,
    sourceSide: ConflictSide,
    destSide: ConflictSide,
    destName: String,
    expanded: Long?,
    onToggle: (Long) -> Unit,
    onChoose: (Long, com.allsync.data.model.ConflictChoice) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        var index = 0
        if (filter == AnalysisFilter.All || filter == AnalysisFilter.ToCopy) {
            val n = analysis.toCopy
            ListRowFrame(
                Sym.ArrowForward, AllSyncTheme.storage.phone.container, AllSyncTheme.storage.phone.onContainer,
                pluralStringResource(R.plurals.sync_row_to_copy, n, formatCount(n)),
                stringResource(R.string.sync_row_to_copy_sub, destName),
                Modifier.rise(index++), height = 64, radius = 20,
            )
        }
        if (filter == AnalysisFilter.All || filter == AnalysisFilter.Conflicts) {
            if (analysis.conflicts.isEmpty() && filter == AnalysisFilter.Conflicts) {
                Text(stringResource(R.string.sync_no_conflict), style = rf(14, 20), color = cs.onSurfaceVariant)
            }
            analysis.conflicts.forEach { c ->
                ConflictCard(
                    conflict = c, source = sourceSide, destination = destSide,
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
