package com.allsync.ui.screens.config

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.IconCircleButton
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StatusBadge
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.rise
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.navOrigin
import com.allsync.ui.pages.PageColumn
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
        Success -> e.outcome == RunOutcome.Success
        Conflicts -> e.outcome == RunOutcome.Conflicts
        Errors -> e.outcome == RunOutcome.Failed
    }
}

private val Fr = Locale.FRANCE
private val TimeFmt = DateTimeFormatter.ofPattern("HH:mm", Fr)
private val DayFmt = DateTimeFormatter.ofPattern("EEEE d MMMM", Fr)
private val DayYearFmt = DateTimeFormatter.ofPattern("EEEE d MMMM yyyy", Fr)

/**
 * Historique, onglet (maquette `Historique.dc.html`) : en-tête avec le nombre de synchros du mois et l'export CSV,
 * filtres à choix unique, puis les synchros regroupées par jour (Aujourd’hui, Hier, puis la date). Règle de toucher
 * (SPEC 10.A Q17) : réussie → Synchro terminée, avec conflits → Analyse, échec → Détail du job ; toutes les lignes sont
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
    val visible = remember(history, filter) { history.filter(filter::accepts) }
    val today = AppClock.now().toLocalDate()
    val groups = remember(visible, today) { visible.groupBy { it.at.toLocalDate() }.toList() }

    val context = LocalContext.current
    val toaster = LocalToaster.current
    val scope = rememberCoroutineScope()
    val exported = stringResource(R.string.cfg_history_exported)
    val exportFailed = stringResource(R.string.cfg_history_export_failed)
    val csvHeader = stringResource(R.string.cfg_csv_header)
    val outcomeLabels = mapOf(
        RunOutcome.Success to stringResource(R.string.cfg_history_success),
        RunOutcome.Conflicts to stringResource(R.string.cfg_history_filter_conflicts),
        RunOutcome.Failed to stringResource(R.string.cfg_history_failed),
    )
    val yes = stringResource(R.string.cfg_csv_yes)
    val no = stringResource(R.string.cfg_csv_no)
    val deletedJob = stringResource(R.string.cfg_history_deleted_job)
    // Export des lignes du filtre courant via « Enregistrer sous » du système (SPEC §10 Q37).
    val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/csv")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val rows = visible.map { e ->
            listOf(
                e.at.toLocalDate().toString(), e.at.format(TimeFmt), jobsById[e.jobId]?.name ?: deletedJob,
                outcomeLabels.getValue(e.outcome), e.sent, e.sentBytes, e.received, e.receivedBytes, e.conflicts,
                e.errors, e.unchanged, e.duration.seconds, if (e.automatic) yes else no,
            ).joinToString(";") { csvCell(it.toString()) }
        }
        scope.launch {
            val ok = writeCsv(context, uri, listOf(csvHeader) + rows)
            toaster.show(if (ok) exported else exportFailed)
        }
    }
    val fileName = stringResource(R.string.cfg_history_export_file, today.toString())

    PageColumn {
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

        val filtersLabel = stringResource(R.string.cfg_history_filters)
        Row(
            Modifier.padding(top = 16.dp).semantics { contentDescription = filtersLabel },
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            HistoryFilter.entries.forEach { f ->
                AllSyncFilterChip(stringResource(f.label), selected = f == filter, onClick = { filter = f })
            }
        }

        if (groups.isEmpty()) {
            EmptyHistory(filtered = history.isNotEmpty())
        } else {
            var rowIndex = 0
            groups.forEachIndexed { g, (day, entries) ->
                ConfigSectionTitle(dayTitle(day, today), cs.onSurfaceVariant, top = if (g == 0) 20.dp else 16.dp)
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    entries.forEachIndexed { i, entry ->
                        key(entry.runId) {
                            HistoryRow(
                                entry = entry,
                                index = i,
                                count = entries.size,
                                job = jobsById[entry.jobId],
                                storages = storagesById,
                                enterIndex = rowIndex,
                                onOpen = { screen -> nav.open(screen, origin = historyOriginKey(entry.runId)) },
                            )
                        }
                        rowIndex++
                    }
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
 * pastille « À trancher » ou icône d'erreur.
 */
@Composable
private fun HistoryRow(
    entry: HistoryEntry,
    index: Int,
    count: Int,
    job: Job?,
    storages: Map<Long, Storage>,
    enterIndex: Int,
    onOpen: (Screen) -> Unit,
) {
    val type = job?.let { storages[it.accentEndpoint(storages).storageId]?.type } ?: StorageType.PHONE
    val roles = AllSyncTheme.storage[type]
    val bg = cs.surfaceContainerLow
    val target: Screen? = job?.let {
        when (entry.outcome) {
            RunOutcome.Success -> Screen.Termine(entry.runId)
            RunOutcome.Conflicts -> Screen.Analyse(entry.jobId)
            RunOutcome.Failed -> Screen.Job(entry.jobId)
        }
    }
    val failed = entry.outcome == RunOutcome.Failed
    CompositionLocalProvider(LocalContentColor provides cs.onSurface) {
        Row(
            Modifier
                .rise(enterIndex)
                .navOrigin(historyOriginKey(entry.runId), bg, radius = 20.dp)
                .fillMaxWidth()
                .height(64.dp)
                .clip(groupShape(index, count, outer = 20.dp, inner = 6.dp))
                .background(bg)
                .then(
                    if (target != null) Modifier.clickableRow(true) { onOpen(target) } else Modifier,
                )
                .padding(horizontal = 12.dp),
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
                    historyDetail(entry, storages),
                    style = rf(12, 16),
                    color = if (failed) cs.error else cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            when (entry.outcome) {
                RunOutcome.Success -> Symbol(
                    Sym.Check, size = 24.dp, tint = AllSyncTheme.storage.good,
                    description = stringResource(R.string.cfg_history_success),
                )
                RunOutcome.Conflicts -> StatusBadge(
                    stringResource(R.string.cfg_history_to_decide),
                    bg = cs.errorContainer, fg = cs.onErrorContainer,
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
 * « 2 conflits en attente », « NAS injoignable, nouvel essai à 09:12 ».
 */
@Composable
private fun historyDetail(entry: HistoryEntry, storages: Map<Long, Storage>): String {
    val sep = stringResource(R.string.cfg_separator)
    return when (entry.outcome) {
        RunOutcome.Success -> listOf(
            pluralStringResource(R.plurals.cfg_history_files, entry.files, formatCount(entry.files)),
            formatBytes(entry.bytes),
            if (entry.automatic) stringResource(R.string.cfg_history_automatic) else formatRunDuration(entry.duration),
        ).joinToString(sep)
        RunOutcome.Conflicts -> pluralStringResource(
            R.plurals.cfg_history_pending_conflicts, entry.conflicts, formatCount(entry.conflicts),
        )
        RunOutcome.Failed -> {
            val retry = entry.retryAt?.format(TimeFmt)
            when (val f = entry.failure) {
                is RunFailure.StorageUnreachable -> {
                    val name = storages[f.storageId]?.name ?: stringResource(R.string.cfg_history_unknown_storage)
                    if (retry != null) stringResource(R.string.cfg_history_unreachable_retry, name, retry)
                    else stringResource(R.string.cfg_history_unreachable, name)
                }
                is RunFailure.AuthRejected -> {
                    val name = storages[f.storageId]?.name ?: stringResource(R.string.cfg_history_unknown_storage)
                    if (retry != null) stringResource(R.string.cfg_history_auth_retry, name, retry)
                    else stringResource(R.string.cfg_history_auth, name)
                }
                // Les autres causes (étape 2) auront leur texte avec le tableau de bord.
                else -> stringResource(R.string.cfg_history_failed)
            }
        }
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

/** Une cellule CSV : entre guillemets si elle contient le séparateur, un guillemet ou un retour à la ligne. */
private fun csvCell(v: String): String =
    if (v.any { it == ';' || it == '"' || it == '\n' || it == '\r' }) "\"" + v.replace("\"", "\"\"") + "\"" else v

/** Écrit le CSV (UTF-8 avec BOM, pour que les tableurs lisent les accents) ; faux en cas d'échec. */
private suspend fun writeCsv(context: Context, uri: Uri, lines: List<String>): Boolean = withContext(Dispatchers.IO) {
    runCatching {
        context.contentResolver.openOutputStream(uri, "wt")?.use { out ->
            out.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
            out.write(lines.joinToString("\r\n", postfix = "\r\n").toByteArray(Charsets.UTF_8))
        } ?: error("flux indisponible")
    }.isSuccess
}
