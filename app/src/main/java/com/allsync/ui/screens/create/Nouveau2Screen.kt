package com.allsync.ui.screens.create

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMode
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.GroupedList
import com.allsync.ui.components.GroupedRadioRow
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.GroupedSwitchRow
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.rise
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * Nouveau job, étape 2 (maquette `Nouveau2.dc.html`) : mode et quand synchroniser. Toucher « Planifier » ouvre le
 * choix de l'intervalle (15 min, 1 h, 6 h, 1 jour), son interrupteur l'active ou non ; choisir Miroir montre un
 * avertissement. Retour → étape 1 ; Suivant → étape 3. [editJobId] non nul : modification du job depuis son Détail
 * (Annuler / Enregistrer).
 */
@Composable
fun Nouveau2Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val editing = editJobId != null
    val close = rememberWizardClose(vm, nav, draft, editing, backLeaves = editing)
    val haptics = AllSyncTheme.haptics
    var intervalSheet by rememberSaveable { mutableStateOf(false) }
    val triggers = draft.triggers
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    // « À chaque nouveau fichier » ne vaut que pour une source sur le téléphone (on n'observe pas un serveur).
    val sourceOnPhone = storages.firstOrNull { it.id == draft.source?.storageId }?.isPhone == true
    LaunchedEffect(storages.isNotEmpty(), sourceOnPhone, triggers.onNewFile) {
        if (storages.isNotEmpty() && !sourceOnPhone && triggers.onNewFile) vm.updateDraft { it.copy(triggers = it.triggers.copy(onNewFile = false)) }
    }
    val whenCount = if (sourceOnPhone) 4 else 3

    WizardPage(
        step = 2,
        editing = editing,
        onClose = close,
        actions = {
            if (editing) {
                PillButton(stringResource(R.string.action_cancel), close, Modifier.weight(1f), style = PillStyle.Outlined)
                PillButton(
                    stringResource(R.string.action_save), { vm.saveDraft() }, Modifier.weight(2f),
                    icon = Sym.Check, enabled = draft.isComplete,
                )
            } else {
                PillButton(stringResource(R.string.action_back), { nav.back() }, Modifier.weight(1f), style = PillStyle.Outlined)
                PillButton(
                    stringResource(R.string.action_next), { nav.open(Screen.Nouveau3()) }, Modifier.weight(2f),
                    icon = Sym.ArrowForward, iconAfter = true,
                )
            }
        },
    ) {
        WizardSection(stringResource(R.string.create_mode), Modifier.padding(top = 20.dp).rise(0))
        val modeGroup = stringResource(R.string.create_mode_group)
        GroupedList(Modifier.padding(top = 8.dp).rise(1).semantics { contentDescription = modeGroup }.selectableGroup()) {
            val modes = listOf(
                Triple(SyncMode.Miroir, Sym.ArrowForward, R.string.create_mode_mirror to R.string.create_mode_mirror_detail),
                Triple(SyncMode.Bidirectionnel, Sym.SyncAlt, R.string.create_mode_two_way to R.string.create_mode_two_way_detail),
                Triple(SyncMode.Sauvegarde, Sym.Download, R.string.create_mode_backup to R.string.create_mode_backup_detail),
            )
            modes.forEachIndexed { i, (mode, icon, texts) ->
                GroupedRadioRow(
                    index = i, count = modes.size, icon = icon,
                    title = stringResource(texts.first), subtitle = stringResource(texts.second),
                    selected = draft.mode == mode,
                    onSelect = { vm.updateDraft { it.copy(mode = mode) } },
                )
            }
        }
        // Avertissement Miroir (SPEC 10.B Q27) : apparaît comme les sections d'ART (déroulé + fondu).
        AnimatedVisibility(
            draft.mode == SyncMode.Miroir,
            enter = expandVertically() + fadeIn(),
            exit = shrinkVertically() + fadeOut(),
        ) { MirrorWarning(Modifier.padding(top = 8.dp)) }

        WizardSection(stringResource(R.string.create_when), Modifier.padding(top = 20.dp).rise(2))
        GroupedList(Modifier.padding(top = 8.dp).rise(3)) {
            GroupedRow(
                index = 0, count = whenCount,
                title = stringResource(R.string.create_schedule),
                subtitle = if (triggers.scheduled) stringResource(triggers.interval.label()) else stringResource(R.string.create_schedule_off),
                leading = { GroupedRowIcon(Sym.Schedule) },
                trailing = {
                    Switch(triggers.scheduled, onCheckedChange = { on ->
                        haptics.segment()
                        vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = on)) }
                    })
                },
                onClick = { intervalSheet = true },
            )
            GroupedSwitchRow(
                index = 1, count = whenCount, icon = Sym.Wifi,
                title = stringResource(R.string.create_wifi_only), subtitle = stringResource(R.string.create_wifi_only_detail),
                checked = triggers.wifiOnly,
                onCheckedChange = { on -> vm.updateDraft { it.copy(triggers = it.triggers.copy(wifiOnly = on)) } },
            )
            GroupedSwitchRow(
                index = 2, count = whenCount, icon = Sym.Bolt,
                title = stringResource(R.string.create_charging_only), subtitle = stringResource(R.string.create_charging_only_detail),
                checked = triggers.chargingOnly,
                onCheckedChange = { on -> vm.updateDraft { it.copy(triggers = it.triggers.copy(chargingOnly = on)) } },
            )
            // « À chaque nouvelle photo » quand la source est l'appareil photo (DCIM), sinon le libellé générique (Q30).
            val photos = draft.source?.path?.startsWith("/DCIM", ignoreCase = true) == true
            if (sourceOnPhone) {
                GroupedSwitchRow(
                    index = 3, count = 4, icon = Sym.PhotoCamera,
                    title = stringResource(if (photos) R.string.create_new_photo else R.string.create_new_file),
                    subtitle = stringResource(R.string.create_new_file_detail),
                    checked = triggers.onNewFile,
                    onCheckedChange = { on -> vm.updateDraft { it.copy(triggers = it.triggers.copy(onNewFile = on)) } },
                )
            }
        }
    }

    if (intervalSheet) {
        ChoiceSheet(stringResource(R.string.create_schedule), onDismiss = { intervalSheet = false }) { dismiss ->
            GroupedList(Modifier.selectableGroup()) {
                val all = SyncInterval.entries
                all.forEachIndexed { i, interval ->
                    GroupedRadioRow(
                        index = i, count = all.size, icon = Sym.Schedule,
                        title = stringResource(interval.label()),
                        selected = triggers.scheduled && triggers.interval == interval,
                        onSelect = {
                            vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = true, interval = interval)) }
                            dismiss()
                        },
                    )
                }
            }
        }
    }
}

private fun SyncInterval.label(): Int = when (this) {
    SyncInterval.Every15Minutes -> R.string.create_interval_15
    SyncInterval.Hourly -> R.string.create_interval_60
    SyncInterval.Every6Hours -> R.string.create_interval_360
    SyncInterval.Daily -> R.string.create_interval_1440
}

/** Bandeau sous les modes quand Miroir est choisi : `errorContainer`, rayon 20, `warning` 20 à 12 dp d'un texte 13/18. */
@Composable
private fun MirrorWarning(modifier: Modifier = Modifier) {
    Row(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(cs.errorContainer)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Symbol(Sym.Warning, size = 20.dp, filled = true, tint = cs.onErrorContainer, description = null)
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.create_mode_mirror_warning), style = rf(13, 18), color = cs.onErrorContainer)
        }
    }
}
