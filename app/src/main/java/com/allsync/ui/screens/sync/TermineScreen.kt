package com.allsync.ui.screens.sync

import androidx.compose.runtime.remember
import com.allsync.ui.components.TextPillButton
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.Triggers
import com.allsync.ui.components.storageRef
import com.allsync.util.NameForm
import com.allsync.data.model.Job
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.needsEncryptionPassword
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.IconShape
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.ShapedIcon
import com.allsync.ui.components.StatGrid
import com.allsync.ui.components.StatTileData
import com.allsync.ui.components.StatTileSize
import com.allsync.ui.components.pop
import com.allsync.ui.components.toShape
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Synchro terminée, exécution [runId] (maquette `Termine.dc.html`) : étoile verte qui arrive en « pop » et tourne,
 * compteurs 2 × 2, carte « Prochaine synchro » (masquée sans planification). Fermer / Terminé referment les pages
 * (retour à l'onglet d'où elles ont été ouvertes) ; Voir le journal → Historique de ce job.
 */
@Composable
fun TermineScreen(runId: Long, vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val history by repo.history.collectAsStateWithLifecycle()
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    // Un job rare peut être sorti de l'historique, plafonné : sa dernière synchro arrive alors avec les jobs.
    val found = remember(history, jobs, runId) { history.firstOrNull { it.runId == runId } ?: repo.historyEntry(runId) }
    val entry = rememberLast(found) ?: return
    val job = rememberLast(jobs.firstOrNull { it.id == entry.jobId })
    val now = rememberNow()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    // Une synchro plus ancienne a eu ses conflits, mais ils ne sont plus à trancher ici : la dernière les a repris.
    val last = job != null && job.lastRunId == entry.runId
    val toDecide = last && entry.outcome == RunOutcome.Conflicts && job.pendingConflicts > 0
    // Fermer et Terminé ramènent à l’onglet d’origine (Historique si la synchro y a été ouverte), décision de Thomas.
    val close = { nav.closePages() }

    Box(Modifier.fillMaxSize()) {
        // Place des deux boutons du bas : 56 + 24 + 24.
        PageColumn(bottomSpace = 104.dp) {
            PageHeader.Close(job?.name.orEmpty(), onClose = close)

            Column(Modifier.fillMaxWidth().padding(top = 32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val good = AllSyncTheme.storage.smb
                val warning = AllSyncTheme.storage.warning
                // Réussie : étoile verte ; conflits : `errorContainer` ; incomplète : l'orange de l'Historique et du
                // Détail du job ; échec : `error`.
                val (icon, color, iconColor) = when {
                    entry.outcome == RunOutcome.Failed -> Triple(Sym.Error, cs.error, cs.onError)
                    entry.outcome == RunOutcome.Conflicts -> Triple(Sym.Warning, cs.errorContainer, cs.onErrorContainer)
                    entry.errors > 0 -> Triple(Sym.Warning, warning.container, warning.onContainer)
                    else -> Triple(Sym.Check, good.accent, good.onAccent)
                }
                ShapedIcon(
                    icon = icon,
                    shape = IconShape.Burst.toShape(120.dp),
                    size = 120.dp,
                    color = color,
                    iconColor = iconColor,
                    iconSize = 52.dp,
                    spinMs = 30_000,
                    modifier = Modifier.pop(),
                )
                Text(
                    stringResource(
                        when {
                            entry.outcome == RunOutcome.Failed -> R.string.sync_done_title_failed
                            toDecide -> R.string.sync_done_title_conflicts
                            entry.errors > 0 -> R.string.sync_done_title_partial
                            else -> R.string.sync_done_title
                        },
                    ),
                    Modifier.padding(top = 16.dp).semantics { heading() },
                    style = gs(28, 34, 500), color = cs.onSurface, textAlign = TextAlign.Center,
                )
                Text(
                    stringResource(R.string.sync_done_subtitle, doneDay(entry.at, now), durationText(entry.duration)),
                    Modifier.padding(top = 4.dp), style = rf(14, 20), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
                if (entry.outcome == RunOutcome.Failed) {
                    Text(
                        failureText(entry.failure, storages, entry.retryAt),
                        Modifier.padding(top = 8.dp), style = rf(14, 20, 600), color = cs.error, textAlign = TextAlign.Center,
                    )
                    if (job != null && entry.failure.needsEncryptionPassword) TextPillButton(
                        stringResource(R.string.sync_job_options), onClick = { vm.editJob(job.id, step = 3) },
                        modifier = Modifier.padding(top = 8.dp), icon = Sym.Key,
                    )
                    when (val fix = job?.let { failureScreen(entry.failure, it.id) }) {
                        is Screen.Analyse -> TextPillButton(
                            stringResource(R.string.sync_analyze), onClick = { nav.open(fix) },
                            modifier = Modifier.padding(top = 8.dp), icon = Sym.Search,
                        )
                        is Screen.AjoutStockage -> if (fix.editStorageId in storages) TextPillButton(
                            stringResource(R.string.sync_done_open_storage), onClick = { nav.open(fix) },
                            modifier = Modifier.padding(top = 8.dp), icon = Sym.Dns,
                        )
                        else -> Unit
                    }
                }
                if (toDecide) {
                    TextPillButton(
                        stringResource(R.string.sync_done_decide), onClick = { nav.open(Screen.Analyse(job.id)) },
                        modifier = Modifier.padding(top = 8.dp), icon = Sym.Tune,
                    )
                } else if (last && entry.outcome == RunOutcome.Conflicts && job.choicesToApply > 0) {
                    // Tout est tranché : « Synchroniser », dans l'Analyse, applique les choix.
                    TextPillButton(
                        stringResource(R.string.sync_analyze), onClick = { nav.open(Screen.Analyse(job.id)) },
                        modifier = Modifier.padding(top = 8.dp), icon = Sym.Search,
                    )
                }
            }

            StatGrid(
                doneTiles(entry, job?.method, job?.let { storages[it.remote.storageId] }),
                Modifier.padding(top = 24.dp), size = StatTileSize.Medium,
            )

            // La date vient du job (le planificateur la tient à jour) : seulement sous sa dernière synchro, si elle est à venir.
            val next = job?.let { nextShown(it, now) }?.takeIf {
                job.enabled && job.triggers.scheduled && job.lastRunId == entry.runId && it.isAfter(now)
            }
            if (next != null) NextSyncCard(job, next, now, Modifier.padding(top = 12.dp))

            if (entry.errors > 0) {
                FileErrorSection(repo, entry.runId, entry.errors, Modifier.padding(top = 20.dp))
            }
        }

        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            PillButton(
                stringResource(R.string.sync_see_log), onClick = { vm.openJournal(entry.jobId) },
                style = PillStyle.Tonal, modifier = Modifier.weight(1f),
            )
            PillButton(stringResource(R.string.action_done), onClick = close, modifier = Modifier.weight(1f))
        }
    }
}

/**
 * La prochaine synchro planifiée de [job]. À heure fixe, [Job.nextRunAt] garde l'heure d'un passage qui attend encore le
 * Wi-Fi ou la charge : la prochaine heure est alors calculée.
 */
internal fun nextShown(job: Job, now: LocalDateTime): LocalDateTime? {
    val at = job.triggers.dailyAt
    val next = job.nextRunAt ?: return null
    if (at == null || next.isAfter(now)) return next
    return Triggers.nextDaily(at, now.atZone(ZoneId.systemDefault())).toLocalDateTime()
}

/** « Aujourd’hui à 21:24 », « Hier à 23:10 », « Le 12 déc. à 08:12 ». */
@Composable
private fun doneDay(at: LocalDateTime, now: LocalDateTime): String {
    val time = at.format(TimeFormat)
    return when (at.toLocalDate()) {
        now.toLocalDate() -> stringResource(R.string.sync_done_today, time)
        now.toLocalDate().minusDays(1) -> stringResource(R.string.sync_done_yesterday, time)
        else -> stringResource(R.string.sync_done_date, at.format(DayFormat), time)
    }
}

/**
 * Les compteurs de la synchro, selon la méthode du job ([method] null : job supprimé, les quatre de la maquette) :
 * - à double sens : envoyés, reçus, conflits (et erreurs), inchangés, puis renommés et supprimés s'il y en a ;
 * - miroir : les fichiers transférés, les supprimés du côté qui reçoit, conflits (et erreurs), inchangés, puis renommés ;
 * - copie seule et « … puis supprimer » : les transférés (« envoyés puis supprimés » pour un déplacement : supprimés
 *   du côté qui envoie), les non copiés, conflits, inchangés.
 */
@Composable
private fun doneTiles(e: HistoryEntry, method: SyncMethod?, remote: Storage?): List<StatTileData> {
    val phone = AllSyncTheme.storage.phone
    val webdav = AllSyncTheme.storage.webdav
    val good = AllSyncTheme.storage.smb
    // Fichiers non copiés seulement (« Incomplète ») : orange ; conflits ou échec : rouge.
    val warning = AllSyncTheme.storage.warning
    val errorsText = if (e.errors == 0) stringResource(R.string.sync_done_no_error)
    else pluralStringResource(R.plurals.sync_done_errors, e.errors, e.errors)
    val de = remote?.let { storageRef(it.name, NameForm.De) } ?: stringResource(R.string.create_remote_de)
    val moves = method?.deletesAfterTransfer == true
    val sent = StatTileData(
        formatCount(if (moves) e.moved else e.sent),
        if (moves) pluralStringResource(R.plurals.sync_done_sent_moved, e.moved, e.moved, formatBytes(e.sentBytes))
        else pluralStringResource(R.plurals.sync_done_sent, e.sent, e.sent, formatBytes(e.sentBytes)),
        phone.container, phone.onContainer,
    )
    val received = StatTileData(
        formatCount(if (moves) e.moved else e.received),
        if (moves) pluralStringResource(R.plurals.sync_done_received_moved, e.moved, e.moved, formatBytes(e.receivedBytes))
        else pluralStringResource(R.plurals.sync_done_received, e.received, e.received, formatBytes(e.receivedBytes)),
        webdav.container, webdav.onContainer,
    )
    val conflictsWithErrors = StatTileData(
        formatCount(e.conflicts), pluralStringResource(R.plurals.sync_done_conflicts, e.conflicts, e.conflicts, errorsText),
        if (e.conflicts > 0 || e.outcome != RunOutcome.Success) cs.errorContainer else if (e.errors > 0) warning.container else good.container,
        if (e.conflicts > 0 || e.outcome != RunOutcome.Success) cs.onErrorContainer else if (e.errors > 0) warning.onContainer else good.onContainer,
    )
    val unchanged = StatTileData(
        formatCount(e.unchanged), pluralStringResource(R.plurals.sync_done_unchanged, e.unchanged),
        cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant,
    )
    val deleted = StatTileData(
        formatCount(e.deleted),
        when (method?.direction) {
            SyncDirection.Send -> pluralStringResource(R.plurals.sync_done_deleted_on, e.deleted, de)
            SyncDirection.Receive -> pluralStringResource(R.plurals.sync_done_deleted_on, e.deleted, stringResource(R.string.sync_phone_de))
            else -> pluralStringResource(R.plurals.sync_done_deleted, e.deleted)
        },
        if (e.deleted > 0) cs.errorContainer else cs.surfaceContainerHigh,
        if (e.deleted > 0) cs.onErrorContainer else cs.onSurface,
        if (e.deleted > 0) cs.onErrorContainer else cs.onSurfaceVariant,
    )
    // Seulement s'il y en a (la méthode du job a pu changer depuis cette synchro).
    val renamed = if (e.renamed == 0) emptyList() else listOf(
        StatTileData(
            formatCount(e.renamed), pluralStringResource(R.plurals.sync_done_renamed, e.renamed),
            cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant,
        ),
    )
    if (method == null) return listOf(sent, received, conflictsWithErrors, unchanged) + renamed
    val transfer = if (method.sendsFromPhone) sent else received
    return when {
        method.direction == SyncDirection.TwoWay ->
            listOf(sent, received, conflictsWithErrors, unchanged) + renamed + if (e.deleted > 0) listOf(deleted) else emptyList()
        method.isMirror -> listOf(transfer, deleted, conflictsWithErrors, unchanged) + renamed
        else -> listOf(
            transfer,
            StatTileData(
                formatCount(e.errors), pluralStringResource(R.plurals.sync_done_not_copied, e.errors),
                if (e.errors > 0) warning.container else good.container,
                if (e.errors > 0) warning.onContainer else good.onContainer,
            ),
            StatTileData(
                formatCount(e.conflicts), pluralStringResource(R.plurals.sync_done_conflicts_only, e.conflicts),
                if (e.conflicts > 0) cs.errorContainer else good.container,
                if (e.conflicts > 0) cs.onErrorContainer else good.onContainer,
            ),
            unchanged,
        ) + renamed
    }
}

/**
 * « Prochaine synchro vers 22:24 » / « Toutes les heures, si le Wi-Fi est connecté » : `surfaceContainerLow`, rayon
 * 24, padding 16, écart 14, pastille 40 `primaryContainer` avec `schedule` 20. Non cliquable.
 */
@Composable
private fun NextSyncCard(job: Job, at: LocalDateTime, now: LocalDateTime, modifier: Modifier) {
    val time = at.format(TimeFormat)
    val title = when (at.toLocalDate()) {
        now.toLocalDate() -> stringResource(R.string.sync_next_today, time)
        now.toLocalDate().plusDays(1) -> stringResource(R.string.sync_next_tomorrow, time)
        else -> stringResource(R.string.sync_next_date, at.format(DayFormat), time)
    }
    val conditions = buildList {
        if (job.triggers.wifiOnly || mobileDataOffInSettings(job.triggers)) add(stringResource(R.string.sync_next_wifi))
        if (job.triggers.chargingOnly) add(stringResource(R.string.sync_next_charging))
    }
    val interval = scheduleText(job.triggers)
    val subtitle = if (conditions.isEmpty()) interval
    else stringResource(R.string.sync_next_conditions, interval, conditions.joinToString(stringResource(R.string.sync_and)))
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainerLow)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RoundIcon(Sym.Schedule, cs.primaryContainer, cs.onPrimaryContainer, size = 40, iconSize = 20)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
