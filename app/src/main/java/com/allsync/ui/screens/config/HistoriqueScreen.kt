package com.allsync.ui.screens.config

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.ui.screens.sync.failureText
import com.allsync.ui.screens.sync.transferredText
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.AllSyncInputChip
import com.allsync.ui.components.IconCircleButton
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StatusBadge
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.LaunchedEffect
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.rememberListEntrance
import com.allsync.ui.components.riseWith
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.navOrigin
import com.allsync.ui.pages.PageLazyColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Les filtres à choix unique de l'historique (SPEC §10 Q37). */
private enum class HistoryFilter(val label: Int) {
    All(R.string.cfg_history_filter_all),
    Success(R.string.cfg_history_filter_success),
    Conflicts(R.string.cfg_history_filter_conflicts),
    Errors(R.string.cfg_history_filter_errors),
    ;

    fun accepts(e: HistoryEntry) = when (this) {
        All -> true
        Success -> e.outcome == RunOutcome.Success && !e.incomplete
        Conflicts -> e.outcome == RunOutcome.Conflicts
        Errors -> e.outcome == RunOutcome.Failed || e.incomplete
    }
}

private val Fr = Locale.FRANCE
private val TimeFmt = DateTimeFormatter.ofPattern("HH:mm", Fr)
private val DayFmt = DateTimeFormatter.ofPattern("EEEE d MMMM", Fr)
private val DayYearFmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Fr)

/**
 * Historique, onglet (maquette `Historique.dc.html`) : en-tête avec le nombre de synchros du mois et l'export CSV,
 * filtres à choix unique (précédés de « Job : X », à retirer, après « Voir le journal »), puis les synchros regroupées par jour (Aujourd’hui, Hier, puis la date). Règle de toucher
 * (SPEC 10.A Q17) : réussie → Synchro terminée ; la dernière synchro d'un job, avec conflits à trancher → Analyse, en
 * échec → Détail du job ; les plus anciennes → Synchro terminée, qui dit leur résultat en entier. Toutes les lignes sont
 * cliquables et la page grandit depuis la ligne touchée.
 */
@Composable
fun HistoriqueScreen(vm: MainViewModel, nav: Navigator) {
    val history by vm.repository.history.collectAsStateWithLifecycle()
    val jobs by vm.repository.jobs.collectAsStateWithLifecycle()
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val runsThisMonth by vm.repository.runsThisMonth.collectAsStateWithLifecycle()
    var filter by rememberSaveable { mutableStateOf(HistoryFilter.All) }

    val jobsById = remember(jobs) { jobs.associateBy { it.id } }
    val storagesById = remember(storages) { storages.associateBy { it.id } }
    // Supprimé entre-temps, le job ne filtre plus rien.
    val journalId by vm.historyJob.collectAsStateWithLifecycle()
    val journal = journalId?.let { jobsById[it] }
    val visible = remember(history, filter, journal?.id) {
        history.filter { filter.accepts(it) && (journal == null || it.jobId == journal.id) }
    }
    val today = AppClock.now().toLocalDate()
    val groups = remember(visible, today) { visible.groupBy { it.at.toLocalDate() }.toList() }

    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val exported = stringResource(R.string.cfg_history_exported)
    val exportFailed = stringResource(R.string.cfg_history_export_failed)
    // Export des lignes du filtre courant via « Enregistrer sous » du système (SPEC §10 Q37), au format du dépôt
    // (data/HistoryCsv.kt, BOM compris).
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val csv = vm.repository.historyCsv(visible)
        scope.launch {
            val ok = writeCsv(context, uri, csv)
            toaster.show(if (ok) exported else exportFailed)
        }
    }
    val fileName = stringResource(R.string.cfg_history_export_file, today.toString())

    val entrance = rememberListEntrance(filter to journal?.id)
    val list = rememberLazyListState()
    // L'onglet garde son filtre et son défilement : « Voir le journal » ne doit pas y cacher la synchro demandée.
    val journalOpened by vm.journalOpened.collectAsStateWithLifecycle()
    LaunchedEffect(journalOpened) {
        if (!journalOpened) return@LaunchedEffect
        filter = HistoryFilter.All
        list.scrollToItem(0)
        vm.journalShown()
    }
    PageLazyColumn(state = list) {
        item(key = "header") {
            PageHeader.Tab(
                title = stringResource(R.string.screen_historique),
                subtitle = pluralStringResource(
                    R.plurals.cfg_history_month, runsThisMonth, formatCount(runsThisMonth),
                    today.month.getDisplayName(TextStyle.FULL, Fr),
                ),
            ) {
                IconCircleButton(
                    Sym.Download,
                    onClick = { exporter.launch(fileName) },
                    enabled = history.isNotEmpty(),
                    label = stringResource(R.string.cfg_history_export),
                )
            }
        }

        item(key = "filters") {
            val filtersLabel = stringResource(R.string.cfg_history_filters)
            Row(
                // Les quatre puces ne tiennent pas sur un écran étroit ou avec un grand texte : elles défilent.
                Modifier.padding(top = 16.dp).horizontalScroll(rememberScrollState()).selectableGroup().semantics { contentDescription = filtersLabel },
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (journal != null) {
                    AllSyncInputChip(stringResource(R.string.cfg_history_job, journal.name), onRemove = vm::clearHistoryJob, selected = true)
                }
                HistoryFilter.entries.forEach { f ->
                    AllSyncFilterChip(stringResource(f.label), selected = f == filter, onClick = { filter = f })
                }
            }
        }

        if (groups.isEmpty()) {
            item(key = "empty") { EmptyHistory(filtered = history.isNotEmpty()) }
        } else {
            var rowIndex = 0
            groups.forEachIndexed { g, (day, entries) ->
                val first = rowIndex
                rowIndex += entries.size
                item(key = "day-$day", contentType = "day") {
                    ConfigSectionTitle(dayTitle(day, today), cs.onSurfaceVariant, top = if (g == 0) 20.dp else 16.dp)
                }
                itemsIndexed(entries, key = { _, e -> historyOriginKey(e.runId) }, contentType = { _, _ -> "run" }) { i, entry ->
                    HistoryRow(
                        entry = entry,
                        index = i,
                        count = entries.size,
                        job = jobsById[entry.jobId],
                        storages = storagesById,
                        modifier = Modifier.padding(top = if (i == 0) 8.dp else 2.dp).riseWith(entrance, first + i),
                        onOpen = { screen -> nav.open(screen, origin = historyOriginKey(entry.runId)) },
                    )
                }
            }
        }
    }
}

private fun historyOriginKey(runId: Long) = "history-$runId"

/** « Aujourd’hui », « Hier », sinon « Mercredi 17 décembre » (avec l'année si ce n'est pas l'année en cours). */
@Composable
private fun dayTitle(day: LocalDate, today: LocalDate): String = when (day) {
    today -> stringResource(R.string.cfg_history_today)
    today.minusDays(1) -> stringResource(R.string.cfg_history_yesterday)
    else -> day.format(if (day.year == today.year) DayFmt else DayYearFmt).replaceFirstChar { it.titlecase(Fr) }
}

/**
 * Une ligne d'historique : 64 dp, padding 12, écart 12, `surfaceContainerLow`, coins 20/6 ; avatar rond de 40 aux
 * couleurs du stockage distant du job (SPEC 10.A Q4), titre « Job · HH:mm », détail, puis l'état : coche verte,
 * pastille « Incomplète » (orange), « À trancher » (« 2 conflits », neutre, une fois tranchés), ou icône d'erreur.
 */
@Composable
private fun HistoryRow(
    entry: HistoryEntry,
    index: Int,
    count: Int,
    job: Job?,
    storages: Map<Long, Storage>,
    modifier: Modifier,
    onOpen: (Screen) -> Unit,
) {
    val type = job?.let { storages[it.accentEndpoint.storageId]?.type } ?: StorageType.PHONE
    val roles = AllSyncTheme.storage[type]
    val bg = cs.surfaceContainerLow
    // Le Détail du job et l'Analyse ne parlent que de la dernière synchro : une plus ancienne a sa propre page.
    val last = job?.lastRunId == entry.runId
    val toDecide = last && entry.outcome == RunOutcome.Conflicts && job.pendingConflicts > 0
    val target: Screen? = job?.let {
        when {
            toDecide -> Screen.Analyse(entry.jobId)
            last && entry.outcome == RunOutcome.Failed -> Screen.Job(entry.jobId)
            else -> Screen.Termine(entry.runId)
        }
    }
    val failed = entry.outcome == RunOutcome.Failed
    CompositionLocalProvider(LocalContentColor provides cs.onSurface) {
        Row(
            modifier
                .navOrigin(historyOriginKey(entry.runId), bg, radius = 20.dp)
                .fillMaxWidth()
                .heightIn(min = 64.dp)
                .clip(groupShape(index, count, outer = 20.dp, inner = 6.dp))
                .background(bg)
                .then(
                    if (target != null) Modifier.clickableRow(true) { onOpen(target) } else Modifier,
                )
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(40.dp).clip(CircleShape).background(roles.container),
                contentAlignment = Alignment.Center,
            ) { Symbol(type.shapeSpec().icon, size = 20.dp, filled = true, tint = roles.onContainer, description = null) }
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(
                        R.string.cfg_history_row_title,
                        job?.name ?: stringResource(R.string.cfg_history_deleted_job),
                        entry.at.format(TimeFmt),
                    ),
                    style = rf(14, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    historyDetail(entry, storages, toDecide),
                    style = rf(12, 16),
                    color = if (failed) cs.error else cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            when (entry.outcome) {
                RunOutcome.Success -> if (entry.incomplete) StatusBadge(
                    stringResource(R.string.cfg_history_incomplete), icon = Sym.Warning,
                    bg = AllSyncTheme.storage.warning.container, fg = AllSyncTheme.storage.warning.onContainer,
                ) else Symbol(
                    Sym.Check, size = 24.dp, tint = AllSyncTheme.storage.good,
                    description = stringResource(R.string.cfg_history_success),
                )
                RunOutcome.Conflicts -> if (toDecide) StatusBadge(
                    stringResource(R.string.cfg_history_to_decide),
                    bg = cs.errorContainer, fg = cs.onErrorContainer,
                ) else StatusBadge(
                    pluralStringResource(R.plurals.contenu_conflicts, entry.conflicts, entry.conflicts),
                    bg = cs.surfaceContainerHighest, fg = cs.onSurfaceVariant,
                )
                RunOutcome.Failed -> Symbol(
                    Sym.Error, size = 24.dp, filled = true, tint = cs.error,
                    description = stringResource(R.string.cfg_history_failed),
                )
            }
        }
    }
}

/**
 * Le détail d'une ligne : « 296 fichiers · 408 Mo · 1 min 48 s » (ou « · automatique » pour une synchro planifiée),
 * les fichiers non copiés d'abord s'il y en a (« 12 non copiés · … »), « 2 conflits en attente » ([toDecide]), « NAS
 * injoignable, nouvel essai à 09:12 ».
 */
@Composable
private fun historyDetail(entry: HistoryEntry, storages: Map<Long, Storage>, toDecide: Boolean): String {
    val sep = stringResource(R.string.cfg_separator)
    return when {
        entry.outcome == RunOutcome.Failed -> failureText(entry.failure, storages, entry.retryAt)
        toDecide -> pluralStringResource(
            R.plurals.cfg_history_pending_conflicts, entry.conflicts, formatCount(entry.conflicts),
        )
        else -> listOf(
            transferredText(entry),
            formatBytes(entry.bytes),
            if (entry.automatic) stringResource(R.string.cfg_history_automatic) else formatRunDuration(entry.duration),
        ).let { if (entry.errors > 0) listOf(pluralStringResource(R.plurals.dash_not_copied_short, entry.errors, entry.errors)) + it else it }
            .joinToString(sep)
    }
}

/** Historique vide (aucune synchro) ou filtre sans résultat : texte centré, sans illustration (non dessiné). */
@Composable
private fun EmptyHistory(filtered: Boolean) {
    Column(
        Modifier.fillMaxWidth().padding(top = 48.dp, start = 24.dp, end = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            stringResource(if (filtered) R.string.cfg_history_empty_filter else R.string.cfg_history_empty),
            style = rf(16, 24, 600), color = cs.onSurface, textAlign = TextAlign.Center,
        )
        if (!filtered) {
            Text(
                stringResource(R.string.cfg_history_empty_hint),
                style = rf(14, 20), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
            )
        }
    }
}

/** Écrit le CSV tel quel en UTF-8 (il commence déjà par son BOM) ; faux en cas d'échec. */
private suspend fun writeCsv(context: Context, uri: Uri, csv: String): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out -> out.write(csv.toByteArray(Charsets.UTF_8)) }
            ?: error("flux indisponible")
    }.isSuccess
}
