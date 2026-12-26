package com.allsync.ui.screens.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.screens.config.ChoiceDialog
import com.allsync.ui.screens.create.ChoiceSheet
import com.allsync.util.NameForm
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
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
import com.allsync.data.AllSyncRepository
import com.allsync.data.model.Analysis
import com.allsync.data.model.DeletedFile
import com.allsync.data.model.Side
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.ConflictCard
import com.allsync.ui.components.ConflictSide
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.IconActionButton
import com.allsync.ui.components.ListEntrance
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StatGrid
import com.allsync.ui.components.StatTileData
import com.allsync.ui.components.rememberListEntrance
import com.allsync.ui.components.riseWith
import com.allsync.ui.components.storageRef
import com.allsync.ui.pages.PageLazyColumn
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.sync.SyncPlan
import com.allsync.util.AppClock
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.Duration
import java.time.LocalDateTime
import com.allsync.ui.components.Symbol

/** Plus vieille que ce que le moteur accepte de rejouer : elle ne dit plus l'état des dossiers. */
private fun Analysis.expired(): Boolean =
    createdAt?.let { Duration.between(it, AppClock.now()).toMillis() >= SyncPlan.MAX_AGE_MS } ?: false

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
 * et l'écran attend ; pendant une synchro du job, il le dit et y mène (l'analyse part à la fin).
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
    // Rien ne se compare pendant une synchro du job : la page le dit et mène à la synchro, l'analyse part à sa fin.
    // En pause et arrêtée par Android, rien ne tourne : la comparaison est possible, et « Synchroniser » lève la pause.
    val run = runs[jobId]?.takeUnless { it.pausedAtRest }
    // « Synchroniser » touché : la page s'en va, elle garde son contenu et ne relance rien.
    var leaving by remember { mutableStateOf(false) }
    // Date de l'analyse trop vieille qu'on est en train de refaire : son contenu ne se montre plus.
    var renewing by remember { mutableStateOf<LocalDateTime?>(null) }
    // « Synchroniser » touché sur une analyse trop vieille : la nouvelle demande d'être relue.
    var renewed by rememberSaveable { mutableStateOf(false) }
    fun renew(old: Analysis?) {
        renewing = old?.createdAt
        repo.analyze(jobId)
    }

    // Une analyse trop vieille ne dit plus l'état des dossiers (le moteur ne la rejouerait pas) : on la refait.
    LaunchedEffect(jobId) {
        if (repo.runs.value[jobId]?.pausedAtRest == false) return@LaunchedEffect
        val ready = repo.analyses.value[jobId]
        if (ready == null || ready.expired()) renew(ready)
    }
    // Analyse périmée sous nos yeux (une synchro planifiée est passée) : on la refait une fois la synchro finie. Après un
    // échec, c'est « Réessayer » qui relance.
    val missing = current == null && failed == null && run == null && !leaving
    LaunchedEffect(jobId, missing) { if (missing) repo.analyze(jobId) }
    // analyze() efface l'échec précédent : s'il y en a un, il est plus récent que l'analyse en mémoire.
    val fresh = leaving || current != null && failed == null && (renewing == null || current.createdAt != renewing)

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
    // Liste des suppressions ouverte : son côté, et l'analyse qu'elle montre (refaite, la liste se ferme).
    var listedSide by rememberSaveable { mutableStateOf<Side?>(null) }
    var listedAt by rememberSaveable { mutableStateOf<LocalDateTime?>(null) }

    fun sync() {
        // Trop vieille : le moteur la referait sans la confirmation des suppressions. On la refait ici.
        if (analysis?.expired() == true) {
            haptics.tick()
            renewed = true
            renew(analysis)
            return
        }
        if (repo.startSync(jobId, fromAnalysis = true) == AllSyncRepository.ANALYSIS_EXPIRED) {
            haptics.tick()
            renewed = true
            renewing = analysis?.createdAt
            return
        }
        haptics.confirm()
        leaving = true
        nav.replaceTop(Screen.EnCours(jobId))
    }
    // La question vaut pour l'analyse montrée : si une autre la remplace dessous, elle se ferme et rien ne part.
    val askedSync = rememberManualStart(listOf(job), about = current?.createdAt) { sync() }

    // Seules les lignes à l'écran sont composées : une première synchro à double sens peut donner des milliers de conflits.
    val entrance = rememberListEntrance(filter to fresh)
    val phoneRoles = AllSyncTheme.storage.phone
    val goodRoles = AllSyncTheme.storage.smb
    val localSide = ConflictSide(local.name, AllSyncTheme.storage[local.type].accent)
    val remoteSide = ConflictSide(remote.name, AllSyncTheme.storage[remote.type].accent)

    Box(Modifier.fillMaxSize()) {
        PageLazyColumn(bottomSpace = BarPageBottom) {
            item(key = "header") {
                PageHeader.DetailSub(
                    title = stringResource(R.string.sync_analysis_title, job.name),
                    onBack = { nav.back() },
                    subtitle = analysis?.takeIf { fresh }?.let {
                        pluralStringResource(
                            R.plurals.sync_analysis_compared, it.comparedFiles, formatCount(it.comparedFiles), durationText(it.duration),
                        )
                    } ?: when {
                        run == null -> stringResource(R.string.sync_analysis_loading)
                        run.paused -> stringResource(R.string.contenu_progress_paused)
                        else -> stringResource(R.string.contenu_progress_running)
                    },
                )
            }

            if (!fresh && failed != null) {
                // L'analyse a échoué (stockage injoignable, mot de passe refusé…) : la raison et « Réessayer ».
                // Une erreur de connexion vient du stockage distant ; une erreur de dossier peut venir du téléphone.
                val blamed = if (failed.error.connectionLevel || !remote.isPhone) remote else local
                item(key = "failed") {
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
                            stringResource(R.string.dash_retry), onClick = { haptics.tick(); renew(current) },
                            icon = Sym.Refresh, color = cs.onErrorContainer,
                        )
                    }
                }
                return@PageLazyColumn
            }

            if ((analysis == null || !fresh) && run != null) {
                item(key = "running") {
                    Column(
                        Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(24.dp)).background(cs.surfaceContainer)
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(stringResource(R.string.sync_analysis_after_run), style = rf(14, 20), color = cs.onSurface)
                        TextPillButton(
                            stringResource(R.string.sync_analysis_see_run),
                            onClick = { haptics.tick(); nav.open(Screen.EnCours(jobId)) },
                            icon = Sym.Sync,
                        )
                    }
                }
                return@PageLazyColumn
            }

            if (analysis == null || !fresh) {
                item(key = "loading") {
                    Box(Modifier.fillMaxWidth().padding(top = 48.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(32.dp), color = cs.primary)
                    }
                }
                return@PageLazyColumn
            }

            if (renewed) item(key = "renewed") { Notice(stringResource(R.string.sync_analysis_renewed)) }
            // Un dossier vidé depuis la dernière synchro : « Synchroniser » le confirme.
            if (Side.Local in analysis.emptiedSides) item(key = "emptied-local") {
                Notice(stringResource(R.string.sync_analysis_emptied, job.local.path, storageRef(local.name)))
            }
            if (Side.Remote in analysis.emptiedSides) item(key = "emptied-remote") {
                Notice(stringResource(R.string.sync_analysis_emptied, job.remote.path, storageRef(remote.name)))
            }

            item(key = "stats") {
                StatGrid(
                    listOf(
                        StatTileData(
                            formatCount(analysis.toCopy), toCopyTile(job.method, storageRef(remote.name)),
                            phoneRoles.container, phoneRoles.onContainer,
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
                            goodRoles.container, goodRoles.onContainer,
                        ),
                    ),
                    Modifier.padding(top = 16.dp),
                )
            }

            item(key = "deletions") {
                DeletionRows(analysis, job.method, remote.name, Modifier.padding(top = 16.dp)) { side ->
                    haptics.tick()
                    listedAt = analysis.createdAt
                    listedSide = side
                }
            }

            item(key = "filters") {
                val groupLabel = stringResource(R.string.sync_filter_group)
                Row(
                    Modifier.padding(top = 16.dp, bottom = 4.dp).horizontalScroll(rememberScrollState()).selectableGroup()
                        .semantics { contentDescription = groupLabel },
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AnalysisFilter.entries.forEach { f ->
                        AllSyncFilterChip(stringResource(f.label(job.method)), filter == f, onClick = { filter = f })
                    }
                }
            }

            analysisRows(
                filter, analysis, job.method, localSide, remoteSide, entrance,
                expanded = expanded,
                onToggle = { id -> expanded = if (expanded == id) null else id },
                onChoose = { id, choice -> repo.resolveConflict(jobId, id, choice) },
            )
        }

        FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
            // Règle pour tous les conflits : une même version pour chacun (garder celle du téléphone, du distant, ou les deux).
            IconActionButton(
                Sym.Tune, onClick = { haptics.tick(); ruleDialog = true },
                enabled = fresh && (analysis?.conflicts?.size ?: 0) > 0, label = stringResource(R.string.sync_rule_all_conflicts),
            )
            val count = analysis?.filesToSync ?: 0
            BarButton(
                if (count > 0) pluralStringResource(R.plurals.sync_sync_files, count, formatCount(count)) else stringResource(R.string.sync_sync),
                icon = Sym.PlayArrow, large = true, enabled = fresh && (count > 0 || analysis?.emptiedSides?.isNotEmpty() == true),
                modifier = Modifier.weight(1f),
                // Trop vieille : elle est refaite d'abord, il n'y a rien à demander.
                onClick = { if (analysis?.expired() == true) sync() else askedSync() },
            )
        }
    }

    listedSide?.let { side ->
        if (analysis != null && fresh && analysis.createdAt == listedAt) {
            DeletedFilesSheet(
                remember(analysis, side) { analysis.allDeletedFiles(side) }, sideText(side, remote.name),
                onDismiss = { listedSide = null },
            )
        }
    }

    RuleDialogHost(
        ruleDialog,
        analysis = analysis,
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
    analysis: Analysis?,
    localName: String,
    remoteName: String,
    onChoose: (ConflictChoice) -> Unit,
    onDismiss: () -> Unit,
) {
    if (!show) return
    // Garder la version d'un côté où des fichiers ont été supprimés les supprime en face : le dire, avec leur nombre.
    @Composable
    fun keep(choice: ConflictChoice, side: String, other: String): String {
        val n = analysis?.deletionsIfAll(choice) ?: 0
        return if (n == 0) stringResource(R.string.sync_rule_keep, side)
        else pluralStringResource(R.plurals.sync_rule_keep_deletes, n, side, formatCount(n), other)
    }
    ChoiceDialog<ConflictChoice?>(
        title = stringResource(R.string.sync_rule_all_conflicts),
        options = listOf(
            ConflictChoice.Local to keep(ConflictChoice.Local, localName, remoteName),
            ConflictChoice.Remote to keep(ConflictChoice.Remote, remoteName, localName),
            ConflictChoice.Both to stringResource(R.string.sync_rule_both),
        ),
        selected = null,
        onSelect = { it?.let(onChoose) },
        onDismiss = onDismiss,
    )
}

/** Les lignes du filtre choisi, chacune à 8 dp de la précédente. */
private fun LazyListScope.analysisRows(
    filter: AnalysisFilter,
    analysis: Analysis,
    method: SyncMethod,
    localSide: ConflictSide,
    remoteSide: ConflictSide,
    entrance: ListEntrance,
    expanded: Long?,
    onToggle: (Long) -> Unit,
    onChoose: (Long, ConflictChoice) -> Unit,
) {
    var index = 0
    if (filter == AnalysisFilter.All || filter == AnalysisFilter.ToCopy) {
        // Les déplacements (« … puis supprimer ») sont comptés dans toCopy, mais montrés à part.
        val n = analysis.toCopy - analysis.toMove
        if (n > 0 || analysis.toMove == 0 && analysis.toRename == 0) {
            val i = index++
            item(key = "to-copy") {
                val phone = AllSyncTheme.storage.phone
                val remoteRef = storageRef(remoteSide.name)
                val (rowTitle, rowSub, rowIcon) = when (method.direction) {
                    SyncDirection.Send -> Triple(R.plurals.sync_row_to_send, stringResource(R.string.sync_row_to_send_sub, remoteRef), Sym.ArrowForward)
                    SyncDirection.Receive -> Triple(R.plurals.sync_row_to_receive, stringResource(R.string.sync_row_to_receive_sub, remoteRef), Sym.ArrowBack)
                    SyncDirection.TwoWay -> Triple(R.plurals.sync_row_to_copy, stringResource(R.string.sync_row_to_copy_sub, remoteRef), Sym.SwapHoriz)
                }
                ListRowFrame(
                    rowIcon, phone.container, phone.onContainer,
                    pluralStringResource(rowTitle, n, formatCount(n)), rowSub,
                    Modifier.padding(top = 8.dp).riseWith(entrance, i), height = 64, radius = 20,
                )
            }
        }
    }
    if (filter == AnalysisFilter.All || filter == AnalysisFilter.ToCopy) {
        // Renommés ou déplacés d'un côté : renommés de l'autre, sans recopie.
        for ((n, side) in listOf(analysis.toRenameOnRemote to Side.Remote, analysis.toRenameOnLocal to Side.Local)) {
            if (n == 0) continue
            val i = index++
            item(key = "to-rename-$side") {
                val phone = AllSyncTheme.storage.phone
                ListRowFrame(
                    Sym.Edit, phone.container, phone.onContainer,
                    pluralStringResource(R.plurals.sync_row_to_rename, n, formatCount(n)), sideText(side, remoteSide.name),
                    Modifier.padding(top = 8.dp).riseWith(entrance, i), height = 64, radius = 20,
                )
            }
        }
    }
    if (filter == AnalysisFilter.All || filter == AnalysisFilter.Conflicts) {
        if (analysis.conflicts.isEmpty() && filter == AnalysisFilter.Conflicts) item(key = "no-conflict") {
            Text(stringResource(R.string.sync_no_conflict), Modifier.padding(top = 8.dp), style = rf(14, 20), color = cs.onSurfaceVariant)
        }
        val first = index
        index += analysis.conflicts.size
        itemsIndexed(analysis.conflicts, key = { _, c -> c.id }, contentType = { _, _ -> "conflict" }) { i, c ->
            ConflictCard(
                conflict = c, source = localSide, destination = remoteSide,
                expanded = expanded == c.id,
                onToggle = { onToggle(c.id) },
                onChoose = { onChoose(c.id, it) },
                modifier = Modifier.padding(top = 8.dp).riseWith(entrance, first + i),
            )
        }
    }
    if (filter == AnalysisFilter.All || filter == AnalysisFilter.Ignored) item(key = "ignored") {
        val n = analysis.ignored
        ListRowFrame(
            Sym.FilterAlt, cs.surfaceContainerHigh, cs.onSurfaceVariant,
            pluralStringResource(R.plurals.sync_row_ignored, n, formatCount(n)),
            stringResource(R.string.sync_row_ignored_sub),
            Modifier.padding(top = 8.dp).riseWith(entrance, index), height = 64, radius = 20,
        )
    }
}

/**
 * Ce que la synchro supprimera, toujours montré, quel que soit le filtre : lancer depuis l'Analyse vaut confirmation et
 * lève le garde-fou. Comprend les déplacements (« … puis supprimer ») et les conflits tranchés pour une version supprimée.
 */
@Composable
private fun DeletionRows(
    analysis: Analysis,
    method: SyncMethod,
    remoteName: String,
    modifier: Modifier = Modifier,
    onList: (Side) -> Unit,
) {
    val moved = analysis.toMove
    val deletions = listOf(
        analysis.allDeletionsOnRemote to Side.Remote,
        analysis.allDeletionsOnLocal to Side.Local,
    ).filter { it.first > 0 }
    if (moved == 0 && deletions.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // « … puis supprimer » : copiés, vérifiés, puis supprimés du côté qui envoie (le garde-fou ne les bloque pas).
        if (moved > 0) {
            val sending = method.direction == SyncDirection.Send
            ListRowFrame(
                if (sending) Sym.MoveUp else Sym.MoveDown, cs.errorContainer, cs.onErrorContainer,
                pluralStringResource(if (sending) R.plurals.sync_row_to_move_send else R.plurals.sync_row_to_move_receive, moved, formatCount(moved)),
                if (sending) stringResource(R.string.sync_row_to_move_send_sub)
                else stringResource(R.string.sync_row_to_move_receive_sub, storageRef(remoteName, NameForm.De)),
                height = 64, radius = 20,
            )
        }
        deletions.forEach { (n, side) ->
            ListRowFrame(
                Sym.Delete, cs.errorContainer, cs.onErrorContainer,
                pluralStringResource(R.plurals.sync_row_to_delete, n, formatCount(n)), sideText(side, remoteName),
                height = 64, radius = 20,
                onClick = { onList(side) }, onClickLabel = stringResource(R.string.a11y_show_list),
            )
        }
    }
}

/** « Sur le NAS », « Sur le téléphone ». */
@Composable
private fun sideText(side: Side, remoteName: String): String =
    if (side == Side.Remote) stringResource(R.string.sync_row_to_delete_sub, storageRef(remoteName))
    else stringResource(R.string.sync_row_to_delete_phone_sub)

/**
 * Les fichiers que la synchro supprimera d'un côté ([where]) : nom, dossier et taille, dans la feuille des choix. Seules
 * les lignes à l'écran sont composées, il peut y en avoir des milliers.
 */
@Composable
private fun DeletedFilesSheet(files: List<DeletedFile>, where: String, onDismiss: () -> Unit) {
    ChoiceSheet(pluralStringResource(R.plurals.sync_row_to_delete, files.size, formatCount(files.size)), onDismiss) {
        Text(where, Modifier.padding(start = 4.dp, bottom = 12.dp), style = rf(14, 20), color = cs.onSurfaceVariant)
        LazyColumn(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainer).padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            itemsIndexed(files) { i, file ->
                val folder = file.path.substringBeforeLast('/', "").ifEmpty { "/" }
                GroupedRow(
                    i, files.size, file.path.substringAfterLast('/'),
                    subtitle = file.sizeBytes?.let { stringResource(R.string.sync_two_parts, formatBytes(it), folder) } ?: folder,
                    height = 56.dp,
                    leading = { GroupedRowIcon(Sym.Draft) },
                )
            }
        }
    }
}

/** Ce qu'il faut lire avant de synchroniser, dans l'orange des légers soucis. */
@Composable
private fun Notice(text: String) {
    val warning = AllSyncTheme.storage.warning
    Row(
        Modifier.fillMaxWidth().padding(top = 16.dp).clip(RoundedCornerShape(24.dp)).background(warning.container)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Symbol(Sym.Warning, size = 20.dp, filled = true, tint = warning.onContainer, description = null)
        Text(text, style = rf(14, 20), color = warning.onContainer)
    }
}
