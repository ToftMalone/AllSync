package com.allsync.ui.screens.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DeletionCause
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.TransferKind
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.screens.config.ChoiceDialog
import com.allsync.ui.screens.create.ChoiceSheet
import com.allsync.util.NameForm
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.AllSyncRepository
import com.allsync.data.model.Analysis
import com.allsync.data.model.Side
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.ConflictCard
import com.allsync.ui.components.ConflictSide
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.IconActionButton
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

/** Les listes de fichiers que l'Analyse peut ouvrir, avec le côté où l'action a lieu. */
private enum class AnalysisList(val side: Side? = null) {
    Send(Side.Remote),
    Receive(Side.Local),
    DeleteOnRemote(Side.Remote),
    DeleteOnLocal(Side.Local),
    RenameOnRemote(Side.Remote),
    RenameOnLocal(Side.Local),
    Ignored,
}

/**
 * Analyse du job [jobId] (maquette `Analyse.dc.html`, tuiles revues avec Thomas le 01/01/2027) : une tuile par action (à
 * envoyer, à recevoir, à supprimer de chaque côté) qui ouvre la liste de ses fichiers, puis les conflits, renommages,
 * ignorés et identiques en lignes, puis chaque conflit, dont un seul est déplié à la fois (le retour le replie d'abord).
 * Tout est montré sans filtre : lancer d'ici vaut confirmation des suppressions. « Synchroniser N fichiers » → Synchro en cours à la place de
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

    var expanded by rememberSaveable { mutableStateOf(analysis?.conflicts?.firstOrNull()?.id) }
    // Analyse arrivée après l'ouverture : même état de départ que la maquette (le premier conflit déplié).
    var defaulted by rememberSaveable { mutableStateOf(analysis != null) }
    LaunchedEffect(analysis != null) {
        if (!defaulted && analysis != null) {
            expanded = analysis.conflicts.firstOrNull()?.id
            defaulted = true
        }
    }
    ToolBack(expanded != null) { expanded = null }
    // Liste de fichiers ouverte, et l'analyse qu'elle montre (refaite, la liste se ferme).
    var listed by rememberSaveable { mutableStateOf<AnalysisList?>(null) }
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
    val entrance = rememberListEntrance(fresh)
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

            fun open(list: AnalysisList) {
                haptics.tick()
                listedAt = analysis.createdAt
                listed = list
            }
            item(key = "stats") { ActionTiles(analysis, remote.name, Modifier.padding(top = 16.dp), ::open) }
            item(key = "rows") { SummaryRows(analysis, remote.name, Modifier.padding(top = 16.dp), ::open) }
            itemsIndexed(analysis.conflicts, key = { _, c -> c.id }, contentType = { _, _ -> "conflict" }) { i, c ->
                ConflictCard(
                    conflict = c, source = localSide, destination = remoteSide,
                    expanded = expanded == c.id,
                    onToggle = { expanded = if (expanded == c.id) null else c.id },
                    onChoose = { repo.resolveConflict(jobId, c.id, it) },
                    modifier = Modifier.padding(top = if (i == 0) 16.dp else 8.dp).riseWith(entrance, i),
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
                if (count > 0) pluralStringResource(R.plurals.sync_sync_files, count, formatCount(count)) else stringResource(R.string.sync_sync),
                icon = Sym.PlayArrow, large = true, enabled = fresh && (count > 0 || analysis?.emptiedSides?.isNotEmpty() == true),
                modifier = Modifier.weight(1f),
                // Trop vieille : elle est refaite d'abord, il n'y a rien à demander.
                onClick = { if (analysis?.expired() == true) sync() else askedSync() },
            )
        }
    }

    listed?.let { list ->
        if (analysis != null && fresh && analysis.createdAt == listedAt) {
            AnalysisListSheet(list, analysis, remote.name, onDismiss = { listed = null })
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

/**
 * Ce que la synchro fera, une tuile par action, toujours les quatre : « 0 à supprimer du téléphone » rassure autant qu'un
 * nombre renseigne. Les conflits tranchés y sont comptés, et une tuile à 0 est neutre et n'ouvre rien.
 */
@Composable
private fun ActionTiles(analysis: Analysis, remoteName: String, modifier: Modifier, onOpen: (AnalysisList) -> Unit) {
    val storage = AllSyncTheme.storage
    val showList = stringResource(R.string.a11y_show_list)
    val afterCopy = stringResource(R.string.sync_tile_after_copy)

    @Composable
    fun tile(list: AnalysisList, count: Int, label: String, icon: String, detail: String?, container: Color, content: Color) =
        if (count == 0) {
            StatTileData(formatCount(0), label, cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant, icon)
        } else {
            StatTileData(formatCount(count), label, container, content, content, icon, detail, { onOpen(list) }, showList)
        }

    @Composable
    fun deletions(list: AnalysisList, side: Side, from: String) = tile(
        list, analysis.deletionCount(side), stringResource(R.string.sync_tile_to_delete, from), Sym.Delete,
        detail = afterCopy.takeIf { analysis.method.deletesAfterTransfer }, cs.errorContainer, cs.onErrorContainer,
    )
    StatGrid(
        listOf(
            tile(
                AnalysisList.Send, analysis.transferCount(Side.Remote), stringResource(R.string.sync_tile_to_send, storageRef(remoteName)),
                Sym.ArrowUpward, formatBytes(remember(analysis) { analysis.transferBytes(Side.Remote) }),
                storage.phone.container, storage.phone.onContainer,
            ),
            tile(
                AnalysisList.Receive, analysis.transferCount(Side.Local), stringResource(R.string.sync_tile_to_receive),
                Sym.ArrowDownward, formatBytes(remember(analysis) { analysis.transferBytes(Side.Local) }),
                storage.webdav.container, storage.webdav.onContainer,
            ),
            deletions(AnalysisList.DeleteOnRemote, Side.Remote, storageRef(remoteName, NameForm.De)),
            deletions(AnalysisList.DeleteOnLocal, Side.Local, stringResource(R.string.sync_phone_de)),
        ),
        modifier,
    )
}

/** Le reste, en lignes : conflits (chacun est plus bas), renommages de chaque côté, ignorés et identiques. */
@Composable
private fun SummaryRows(analysis: Analysis, remoteName: String, modifier: Modifier, onOpen: (AnalysisList) -> Unit) {
    val showList = stringResource(R.string.a11y_show_list)
    val neutral = cs.surfaceContainerHigh to cs.onSurfaceVariant

    @Composable
    fun row(icon: String, colors: Pair<Color, Color>, title: String, subtitle: String?, list: AnalysisList? = null) = ListRowFrame(
        icon, colors.first, colors.second, title, subtitle, height = 64, radius = 20,
        onClick = list?.let { { onOpen(it) } }, onClickLabel = showList,
    )
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        val conflicts = analysis.conflicts.size
        val pending = analysis.pendingConflicts
        row(
            Sym.Warning, if (pending > 0) cs.errorContainer to cs.onErrorContainer else neutral,
            if (conflicts == 0) stringResource(R.string.sync_no_conflict)
            else pluralStringResource(R.plurals.sync_row_conflicts, conflicts, formatCount(conflicts)),
            when {
                pending > 0 -> pluralStringResource(R.plurals.sync_row_conflicts_pending, pending, formatCount(pending))
                conflicts > 0 -> stringResource(R.string.sync_row_conflicts_settled)
                else -> null
            },
        )
        // Renommés ou déplacés d'un côté : renommés de l'autre, sans recopie.
        val phone = AllSyncTheme.storage.phone
        for (list in listOf(AnalysisList.RenameOnRemote, AnalysisList.RenameOnLocal)) {
            val side = checkNotNull(list.side)
            val n = analysis.renamed(side).size
            if (n == 0) continue
            row(
                Sym.Edit, phone.container to phone.onContainer,
                pluralStringResource(R.plurals.sync_row_to_rename, n, formatCount(n)), sideText(side, remoteName), list,
            )
        }
        row(
            Sym.FilterAlt, neutral, ignoredTitle(analysis.ignored),
            stringResource(
                if (remember(analysis.ignored) { analysis.ignored.any { it.unreadable } }) R.string.sync_row_ignored_unreadable_sub
                else R.string.sync_row_ignored_sub,
            ),
            AnalysisList.Ignored.takeIf { analysis.ignored.isNotEmpty() },
        )
        row(
            Sym.Check, neutral,
            pluralStringResource(R.plurals.sync_row_identical, analysis.identical, formatCount(analysis.identical)),
            stringResource(R.string.sync_row_identical_sub),
        )
    }
}

/** « 3 fichiers ignorés », ou « 3 éléments ignorés » quand il y a des dossiers entiers. */
@Composable
private fun ignoredTitle(ignored: List<IgnoredFile>): String {
    val folders = remember(ignored) { ignored.any { it.isDirectory } }
    val title = if (folders) R.plurals.sync_row_ignored_items else R.plurals.sync_row_ignored
    return pluralStringResource(title, ignored.size, formatCount(ignored.size))
}

/** « Sur le NAS », « Sur le téléphone ». */
@Composable
private fun sideText(side: Side, remoteName: String): String =
    if (side == Side.Remote) stringResource(R.string.sync_row_to_delete_sub, storageRef(remoteName))
    else stringResource(R.string.sync_row_to_delete_phone_sub)

/** Les fichiers de l'action [list], un par un, groupés par ce qui leur arrive. */
@Composable
private fun AnalysisListSheet(list: AnalysisList, analysis: Analysis, remoteName: String, onDismiss: () -> Unit) {
    when (list) {
        AnalysisList.Send, AnalysisList.Receive -> {
            val to = checkNotNull(list.side)
            val files = remember(analysis, list) { analysis.transfers(to) }
            val sending = to == Side.Remote
            val version = if (sending) storageRef(remoteName, NameForm.De) else stringResource(R.string.sync_phone_de)
            val groups = remember(files) { files.groupBy { it.kind } }
            FileSheet(
                title = pluralStringResource(if (sending) R.plurals.sync_row_to_send else R.plurals.sync_row_to_receive, files.size, formatCount(files.size)),
                where = stringResource(
                    R.string.sync_two_parts,
                    stringResource(if (sending) R.string.sync_row_to_send_sub else R.string.sync_row_to_receive_sub, storageRef(remoteName)),
                    formatBytes(remember(analysis, list) { analysis.transferBytes(to) }),
                ),
                // Ce qui écrase une version existante d'abord : c'est ce qu'il faut vérifier.
                groups = listOf(TransferKind.Replaces, TransferKind.KeepsBoth, TransferKind.New).mapNotNull { kind ->
                    val group = groups[kind] ?: return@mapNotNull null
                    val n = formatCount(group.size)
                    FileGroup(
                        when (kind) {
                            TransferKind.Replaces -> pluralStringResource(R.plurals.sync_group_replaces, group.size, version, n)
                            TransferKind.KeepsBoth -> pluralStringResource(R.plurals.sync_group_keeps_both, group.size, n)
                            TransferKind.New -> pluralStringResource(R.plurals.sync_group_new, group.size, n)
                        },
                        group,
                    )
                },
                onDismiss,
            ) { i, count, file -> FileRow(i, count, file.path, file.sizeBytes?.let { formatBytes(it) }) }
        }

        AnalysisList.DeleteOnRemote, AnalysisList.DeleteOnLocal -> {
            val side = checkNotNull(list.side)
            val files = remember(analysis, list) { analysis.deletions(side) }
            val groups = remember(files) { files.groupBy { it.cause } }
            FileSheet(
                title = pluralStringResource(R.plurals.sync_row_to_delete, files.size, formatCount(files.size)),
                where = sideText(side, remoteName),
                groups = DeletionCause.entries.mapNotNull { cause ->
                    val group = groups[cause] ?: return@mapNotNull null
                    val n = formatCount(group.size)
                    FileGroup(
                        when (cause) {
                            DeletionCause.Gone -> null
                            DeletionCause.AfterCopy -> pluralStringResource(R.plurals.sync_group_after_copy, group.size, n)
                            DeletionCause.AlreadyCopied -> pluralStringResource(R.plurals.sync_group_already_copied, group.size, n)
                        },
                        group,
                    )
                },
                onDismiss,
            ) { i, count, file -> FileRow(i, count, file.path, file.sizeBytes?.let { formatBytes(it) }) }
        }

        AnalysisList.RenameOnRemote, AnalysisList.RenameOnLocal -> {
            val side = checkNotNull(list.side)
            val files = analysis.renamed(side)
            FileSheet(
                title = pluralStringResource(R.plurals.sync_row_to_rename, files.size, formatCount(files.size)),
                where = sideText(side, remoteName), groups = listOf(FileGroup(null, files)), onDismiss,
            ) { i, count, file ->
                // Dans le même dossier, l'ancien nom suffit ; déplacé, c'est l'ancien chemin qui compte.
                val sameFolder = file.oldPath.substringBeforeLast('/', "") == file.newPath.substringBeforeLast('/', "")
                val old = if (sameFolder) file.oldPath.substringAfterLast('/') else "/${file.oldPath}"
                FileRow(i, count, file.newPath, stringResource(R.string.sync_renamed_from, old))
            }
        }

        AnalysisList.Ignored -> {
            val (unreadable, filtered) = remember(analysis) { analysis.ignored.partition { it.unreadable } }
            FileSheet(
                title = ignoredTitle(analysis.ignored),
                where = null,
                groups = listOfNotNull(
                    filtered.takeIf { it.isNotEmpty() }?.let {
                        FileGroup(pluralStringResource(R.plurals.sync_group_filtered, it.size, formatCount(it.size)), it)
                    },
                    unreadable.takeIf { it.isNotEmpty() }?.let {
                        FileGroup(pluralStringResource(R.plurals.sync_group_unreadable, it.size, formatCount(it.size)), it)
                    },
                ),
                onDismiss,
            ) { i, count, file ->
                FileRow(
                    i, count, file.path,
                    if (file.isDirectory) stringResource(R.string.sync_whole_folder) else file.sizeBytes?.let { formatBytes(it) },
                    if (file.isDirectory) Sym.Folder else Sym.Draft,
                )
            }
        }
    }
}

/** Des fichiers qui vont ensemble dans une [FileSheet], sous leur [title]. */
private class FileGroup<T>(val title: String?, val files: List<T>)

/** Une liste de fichiers dans la feuille des choix. Seules les lignes à l'écran sont composées, il peut y en avoir des milliers. */
@Composable
private fun <T> FileSheet(
    title: String,
    where: String?,
    groups: List<FileGroup<T>>,
    onDismiss: () -> Unit,
    row: @Composable (index: Int, count: Int, file: T) -> Unit,
) {
    ChoiceSheet(title, onDismiss) {
        if (where != null) Text(where, Modifier.padding(start = 4.dp, bottom = 12.dp), style = rf(14, 20), color = cs.onSurfaceVariant)
        LazyColumn(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainer).padding(4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            groups.forEach { group ->
                if (group.title != null) item(contentType = "title") {
                    Text(
                        group.title, Modifier.padding(start = 16.dp, end = 12.dp, top = 12.dp, bottom = 8.dp).semantics { heading() },
                        style = rf(13, 18, 600), color = cs.onSurfaceVariant,
                    )
                }
                itemsIndexed(group.files, contentType = { _, _ -> "file" }) { i, file -> row(i, group.files.size, file) }
            }
        }
    }
}

/** Un fichier de [FileSheet] : son nom, puis [detail] (sa taille, le plus souvent) et son dossier. */
@Composable
private fun FileRow(index: Int, count: Int, path: String, detail: String?, icon: String = Sym.Draft) {
    val folder = path.substringBeforeLast('/', "").ifEmpty { "/" }
    GroupedRow(
        index, count, path.substringAfterLast('/'),
        subtitle = detail?.let { stringResource(R.string.sync_two_parts, it, folder) } ?: folder,
        height = 56.dp,
        leading = { GroupedRowIcon(icon) },
    )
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
