package com.allsync.ui.screens.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.FileKind
import com.allsync.data.model.Filters
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.EncryptionPasswordNotSavedException
import com.allsync.data.model.needsDeletionReview
import com.allsync.data.model.needsEncryptionPassword
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.EndpointInfo
import com.allsync.ui.components.EndpointPair
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.GroupedList
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.IconActionButton
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.PairLayout
import com.allsync.ui.components.RowChevron
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.TextPillButton
import androidx.compose.foundation.layout.offset
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.pairDirection
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import java.time.LocalDateTime
import kotlinx.coroutines.launch

/** Place sous le contenu d'une page à barre flottante : 64 + 24 + marge (comme sous le dock). */
internal val BarPageBottom = 128.dp

/**
 * Détail du job [jobId] (maquette `Job.dc.html`) : crayon → Nouveau job 1 en modification ; ⋮ → Dupliquer (la copie
 * est désactivée), Désactiver, Supprimer ; lignes de réglages → Nouveau job 2 (mode, planification) ou 3 (filtres) en modification ;
 * Dernière synchro → Synchro terminée (réussie) ou Analyse (conflits) ; Analyser → Analyse ; Synchroniser → Synchro en
 * cours.
 */
@Composable
fun JobScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    val repo = vm.repository
    val scope = rememberCoroutineScope()
    val jobs by repo.jobs.collectAsStateWithLifecycle()
    val storageList by repo.storages.collectAsStateWithLifecycle()
    val history by repo.history.collectAsStateWithLifecycle()
    val job = rememberLast(jobs.firstOrNull { it.id == jobId }) ?: return
    val storages = remember(storageList) { storageList.associateBy { it.id } }
    val local = storages[job.local.storageId] ?: return
    val remote = storages[job.remote.storageId] ?: return
    // Job v0.1 à recréer : ni synchro, ni analyse, ni réactivation tant qu'il n'a pas un dossier de chaque côté.
    val valid = job.isValid
    // Un job rare peut être sorti de l'historique, plafonné : sa dernière synchro est gardée à part par le dépôt.
    val lastRun = job.lastRunId?.let { id -> history.firstOrNull { it.runId == id } ?: repo.historyEntry(id) }
    val haptics = AllSyncTheme.haptics
    val toaster = LocalToaster.current
    var menu by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val copyName = stringResource(R.string.sync_copy_name, job.name)
    val duplicatedText = stringResource(R.string.sync_duplicated, copyName)
    val notDuplicatedText = stringResource(R.string.sync_duplicate_password_refused)
    val enabledText = stringResource(R.string.sync_job_enabled_toast)
    val disabledText = stringResource(R.string.sync_job_disabled_toast)
    val runs by repo.runs.collectAsStateWithLifecycle()
    // Déjà en cours : le bouton y mène sans rien lancer, il n'y a rien à demander. En pause et arrêtée par Android, elle
    // repart : on demande.
    val live = runs[jobId]?.let { !it.pausedAtRest } == true
    val start = rememberManualStart(if (live) emptyList() else listOf(job)) {
        haptics.confirm()
        repo.startSync(jobId)
        nav.open(Screen.EnCours(jobId))
    }

    Box(Modifier.fillMaxSize()) {
        PageColumn(bottomSpace = BarPageBottom) {
            PageHeader.Detail(job.name, onBack = { nav.back() }) {
                IconActionButton(
                    Sym.Edit, onClick = { if (valid) vm.editJob(jobId, step = 1) else vm.recreateJob(jobId) },
                    label = stringResource(R.string.sync_job_edit),
                )
                Box {
                    IconActionButton(Sym.MoreVert, onClick = { menu = true })
                    OverflowMenu(
                        menu, { menu = false },
                        listOf(
                            MenuEntry(Sym.ContentCopy, stringResource(R.string.sync_menu_duplicate), enabled = valid) {
                                scope.launch {
                                    // La copie est désactivée : elle vise les mêmes dossiers.
                                    val text = try {
                                        repo.duplicateJob(jobId, copyName)
                                        duplicatedText
                                    } catch (e: EncryptionPasswordNotSavedException) {
                                        notDuplicatedText
                                    }
                                    toaster.show(text)
                                }
                            },
                            // Désactivé : plus de planification ni de déclencheur, « Synchroniser » reste possible.
                            MenuEntry(
                                if (job.enabled) Sym.Block else Sym.PlayArrow,
                                stringResource(if (job.enabled) R.string.sync_menu_disable else R.string.sync_menu_enable),
                                enabled = valid,
                            ) {
                                val enable = !job.enabled
                                scope.launch { repo.setJobEnabled(jobId, enable) }
                                toaster.show(if (enable) enabledText else disabledText)
                            },
                            MenuEntry(Sym.Delete, stringResource(R.string.sync_menu_delete)) { confirmDelete = true },
                        ),
                    )
                }
            }

            EndpointPair(
                remote = EndpointInfo(remote.type, endpointTitle(remote), job.remote.path),
                local = EndpointInfo(local.type, endpointTitle(local), job.local.path),
                direction = job.method.pairDirection(),
                layout = PairLayout.Horizontal,
                modifier = Modifier.padding(top = 16.dp),
            )

            val invalid = job.invalidReason
            if (invalid != null) {
                InvalidJobCard(invalid, onRecreate = { vm.recreateJob(jobId) }, modifier = Modifier.padding(top = 12.dp))
            } else if (!job.enabled) {
                Text(
                    stringResource(if (job.method.isMirror) R.string.sync_job_disabled_mirror_hint else R.string.sync_job_disabled_hint),
                    Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp),
                    style = rf(13, 18), color = cs.onSurfaceVariant,
                )
            }
            if (invalid == null && job.encryptionPasswordMissing) {
                JobNoticeCard(
                    stringResource(R.string.sync_job_password_title), stringResource(R.string.sync_job_password_text),
                    stringResource(R.string.sync_job_password_action), Sym.Key, onAction = { vm.editJob(jobId, step = 3) },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }

            val settingRows = if (job.options.encrypt) 4 else 3
            SectionTitle(stringResource(R.string.sync_job_settings), Modifier.padding(top = 20.dp))
            GroupedList(Modifier.padding(top = 8.dp)) {
                GroupedRow(
                    0, settingRows, methodName(job.method),
                    subtitle = methodDetail(job.method),
                    leading = { GroupedRowIcon(methodIcon(job.method)) },
                    trailing = { RowChevron() },
                    onClick = { vm.editJob(jobId, step = 2) },
                )
                val (whenTitle, whenSub) = triggerTexts(job.triggers)
                GroupedRow(
                    1, settingRows, whenTitle,
                    subtitle = whenSub,
                    leading = { GroupedRowIcon(Sym.Schedule) },
                    trailing = { RowChevron() },
                    onClick = { vm.editJob(jobId, step = 2) },
                )
                GroupedRow(
                    2, settingRows, stringResource(R.string.sync_filters),
                    subtitle = filtersSummary(job.filters),
                    leading = { GroupedRowIcon(Sym.FilterAlt) },
                    trailing = { RowChevron() },
                    onClick = { vm.editJob(jobId, step = 3) },
                )
                if (job.options.encrypt) {
                    GroupedRow(
                        3, settingRows, stringResource(R.string.sync_encrypted),
                        subtitle = stringResource(R.string.sync_encrypted_detail),
                        leading = { GroupedRowIcon(Sym.Lock) },
                        trailing = { RowChevron() },
                        onClick = { vm.editJob(jobId, step = 3) },
                    )
                }
            }

            // Jamais lancé : pas de section (état non dessiné).
            if (lastRun != null) {
                SectionTitle(stringResource(R.string.sync_last_sync), Modifier.padding(top = 20.dp))
                LastSyncCard(
                    lastRun, rememberNow(), Modifier.padding(top = 8.dp),
                    failure = if (lastRun.outcome == RunOutcome.Failed) failureText(lastRun.failure, storages, lastRun.retryAt) else null,
                    notCopied = if (lastRun.errors > 0) notCopiedText(lastRun.errors, lastRun.mainErrorKind) else null,
                    onClick = when (lastRun.outcome) {
                        RunOutcome.Success -> ({ nav.open(Screen.Termine(lastRun.runId)) })
                        RunOutcome.Conflicts -> ({ nav.open(Screen.Analyse(jobId)) })
                        RunOutcome.Failed ->
                            if (lastRun.failure.needsEncryptionPassword) ({ vm.editJob(jobId, step = 3) })
                            else failureScreen(lastRun.failure, jobId)?.let { target -> { nav.open(target) } }
                    },
                )
                if (lastRun.failure.needsDeletionReview) {
                    Text(
                        stringResource(
                            if (lastRun.failure is RunFailure.FolderEmptied) R.string.sync_emptied_hint else R.string.sync_deletions_hint,
                        ),
                        Modifier.padding(top = 8.dp, start = 4.dp, end = 4.dp),
                        style = rf(13, 18), color = cs.onSurfaceVariant,
                    )
                }
                if (lastRun.errors > 0) {
                    FileErrorSection(repo, lastRun.runId, lastRun.errors, Modifier.padding(top = 20.dp))
                }
            }
        }

        FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
            IconActionButton(Sym.Home, onClick = { haptics.tick(); nav.home() })
            BarButton(
                stringResource(R.string.sync_analyze), icon = Sym.Search, tonal = true, modifier = Modifier.weight(1f),
                enabled = valid,
                onClick = {
                    // Toujours une analyse fraîche ; sans analyse en mémoire, c'est la page qui la lance (pas deux fois).
                    if (repo.analyses.value[jobId] != null) repo.analyze(jobId)
                    nav.open(Screen.Analyse(jobId))
                },
            )
            BarButton(
                stringResource(R.string.action_sync), icon = Sym.Sync, modifier = Modifier.weight(1.3f),
                enabled = valid,
                onClick = start,
            )
        }

    }

    if (confirmDelete) {
        ConfirmDialog(
            title = stringResource(R.string.sync_delete_title, job.name),
            text = stringResource(if (job.options.encrypt) R.string.sync_delete_text_encrypted else R.string.sync_delete_text),
            confirm = stringResource(R.string.sync_menu_delete),
            onConfirm = {
                nav.back()
                scope.launch { repo.deleteJob(jobId) }
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

/**
 * Un job v0.1 à recréer : bandeau `errorContainer` (rayon 24, padding 16), titre 14/20/600, explication 13/18 et
 * « Recréer », qui ouvre l'étape 1 avec le dossier du mauvais côté retiré.
 */
@Composable
internal fun InvalidJobCard(reason: JobInvalidReason, onRecreate: () -> Unit, modifier: Modifier = Modifier) = JobNoticeCard(
    title = stringResource(R.string.sync_job_invalid_title),
    text = stringResource(
        when (reason) {
            JobInvalidReason.BothOnPhone -> R.string.sync_job_invalid_phone
            JobInvalidReason.BothRemote -> R.string.sync_job_invalid_remote
        },
    ),
    action = stringResource(R.string.sync_job_recreate), actionIcon = Sym.Edit, onAction = onRecreate, modifier = modifier,
)

/** Le bandeau d'un job qui ne peut pas tourner tant que [action] n'est pas faite. */
@Composable
private fun JobNoticeCard(
    title: String,
    text: String,
    action: String,
    actionIcon: String,
    onAction: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(cs.errorContainer)
            .padding(start = 16.dp, top = 14.dp, end = 16.dp, bottom = 8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Symbol(Sym.Warning, size = 20.dp, filled = true, tint = cs.onErrorContainer, description = null)
            Text(title, style = rf(14, 20, 600), color = cs.onErrorContainer)
        }
        Text(text, Modifier.padding(top = 6.dp), style = rf(13, 18), color = cs.onErrorContainer)
        TextPillButton(
            action, onClick = onAction, icon = actionIcon,
            color = cs.onErrorContainer, modifier = Modifier.padding(top = 4.dp).offset(x = (-12).dp),
        )
    }
}

/** « Téléphone », « NAS · SMB ». */
@Composable
private fun endpointTitle(storage: Storage): String =
    protocolName(storage)?.let { stringResource(R.string.sync_title_with_proto, storage.name, it) } ?: storage.name


/**
 * « Photos et vidéos · sans .thumbnails, .trashed-* » : les extensions incluses deviennent des genres quand elles en
 * sont toutes, sinon les motifs tels quels ; « Tous les fichiers » sans motif d'inclusion.
 */
@Composable
private fun filtersSummary(filters: Filters): String {
    val kinds = filters.include.map { p ->
        if (p.startsWith("*.") && '/' !in p) FileKind.of(p.removePrefix("*")) else null
    }
    val kindNames = mapOf(
        FileKind.Image to stringResource(R.string.sync_kind_photos),
        FileKind.Video to stringResource(R.string.sync_kind_videos),
        FileKind.Audio to stringResource(R.string.sync_kind_music),
        FileKind.Document to stringResource(R.string.sync_kind_documents),
    )
    val and = stringResource(R.string.sync_and)
    val sep = stringResource(R.string.sync_list_sep)
    val include = when {
        filters.include.isEmpty() -> stringResource(R.string.sync_filters_all)
        kinds.all { it != null && it != FileKind.Other } -> {
            val names = kinds.filterNotNull().distinct().map { kindNames.getValue(it) }
            (if (names.size == 1) names[0] else names.dropLast(1).joinToString(sep) + and + names.last()).capitalized()
        }
        else -> filters.include.joinToString(sep)
    }
    if (filters.exclude.isEmpty()) return include
    val without = stringResource(R.string.sync_filters_without, filters.exclude.joinToString(sep) { it.trimEnd('/') })
    return stringResource(R.string.sync_two_parts, include, without)
}

/**
 * La carte « Dernière synchro » : `surfaceContainerLow`, rayon 28, padding 16, écart 14 ; pastille 48 (coche verte,
 * conflits ou échec), « Aujourd’hui, 21:12 · réussie », « 38 fichiers · 214 Mo · 1 min 12 s », chevron si elle ouvre
 * une page.
 */
@Composable
private fun LastSyncCard(
    entry: HistoryEntry,
    now: LocalDateTime,
    modifier: Modifier,
    failure: String?,
    notCopied: String?,
    onClick: (() -> Unit)?,
) {
    val good = AllSyncTheme.storage.smb
    val (icon, bg, fg) = when (entry.outcome) {
        RunOutcome.Success -> if (entry.incomplete) AllSyncTheme.storage.warning.let { Triple(Sym.Warning, it.container, it.onContainer) }
        else Triple(Sym.Check, good.accent, good.onAccent)
        RunOutcome.Conflicts -> Triple(Sym.Warning, cs.errorContainer, cs.onErrorContainer)
        RunOutcome.Failed -> Triple(Sym.Error, cs.error, cs.onError)
    }
    val time = entry.at.format(TimeFormat)
    val day = when (entry.at.toLocalDate()) {
        now.toLocalDate() -> stringResource(R.string.sync_day_today, time)
        now.toLocalDate().minusDays(1) -> stringResource(R.string.sync_day_yesterday, time)
        else -> stringResource(R.string.sync_day_date, entry.at.format(DayFormat), time)
    }
    val title = stringResource(
        when (entry.outcome) {
            RunOutcome.Success -> if (entry.incomplete) R.string.sync_outcome_incomplete else R.string.sync_outcome_success
            RunOutcome.Conflicts -> R.string.sync_outcome_conflicts
            RunOutcome.Failed -> R.string.sync_outcome_failed
        },
        day,
    )
    val detail = failure ?: listOfNotNull(
        notCopied,
        // Que des renommages : « 3 fichiers renommés », pas « 0 fichier · 0 o ».
        if (entry.files > 0 || entry.renamed == 0) {
            pluralStringResource(R.plurals.sync_files_size, entry.files, formatCount(entry.files), formatBytes(entry.bytes))
        } else {
            null
        },
        if (entry.renamed > 0) {
            val text = if (entry.files > 0) R.plurals.contenu_renamed else R.plurals.exec_done_renamed
            pluralStringResource(text, entry.renamed, formatCount(entry.renamed))
        } else {
            null
        },
        if (entry.removed > 0) pluralStringResource(R.plurals.contenu_deleted, entry.removed, formatCount(entry.removed)) else null,
        durationText(entry.duration),
    ).joinToString(" · ")
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(28.dp))
            .background(cs.surfaceContainerLow)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        RoundIcon(icon, bg, fg, size = 48, iconSize = 24)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(detail, style = rf(13, 18), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (onClick != null) Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant, description = null)
    }
}

