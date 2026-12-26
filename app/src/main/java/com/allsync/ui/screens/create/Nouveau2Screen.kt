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
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.ui.components.storageRef
import com.allsync.ui.screens.sync.intervalText
import com.allsync.ui.screens.sync.rememberLast
import com.allsync.ui.screens.sync.scheduleText
import com.allsync.util.NameForm
import androidx.compose.ui.semantics.heading
import com.allsync.ui.screens.sync.methodDetail
import com.allsync.ui.screens.sync.methodIcon
import com.allsync.ui.screens.sync.methodName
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
import androidx.compose.animation.EnterExitState
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import com.allsync.ui.screens.sync.mobileDataOffInSettings
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.LocalReduceMotion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * Nouveau job, étape 2 (maquette `Nouveau2.dc.html`, modèle v2) : méthode, en trois groupes « Double sens », « Envoi »,
 * « Réception » de lignes radio, et quand synchroniser. Toucher « Planifier » ouvre le choix de l'intervalle (15 min,
 * 1 h, 6 h, 1 jour, personnalisé) ou d'une heure fixe chaque jour, son interrupteur l'active ou non ; une méthode qui supprime (miroir, « … puis supprimer ») montre
 * un avertissement sous son groupe ; « À chaque nouvelle photo » n'est proposé que si la méthode envoie depuis le
 * téléphone. Retour → étape 1 ; Suivant → étape 3. [editJobId] non nul : modification du job depuis son Détail
 * (Annuler / Enregistrer). [recreate] : « Recréer », après l'étape 1 (Retour / Enregistrer).
 */
@Composable
fun Nouveau2Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator, recreate: Boolean = false) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val editing = editJobId != null
    val close = rememberWizardClose(vm, nav, draft, editing, backLeaves = editing && !recreate)
    val haptics = AllSyncTheme.haptics
    var intervalSheet by rememberSaveable { mutableStateOf(false) }
    var customDialog by rememberSaveable { mutableStateOf(false) }
    var dailyDialog by rememberSaveable { mutableStateOf(false) }
    val triggers = draft.triggers
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    // « À chaque nouveau fichier » ne vaut que pour une méthode qui envoie depuis le téléphone (on n'observe pas un
    // serveur).
    val sourceOnPhone = draft.method.sendsFromPhone &&
        storages.firstOrNull { it.id == draft.local?.storageId }?.isPhone == true
    LaunchedEffect(storages.isNotEmpty(), sourceOnPhone, triggers.onNewFile) {
        if (storages.isNotEmpty() && !sourceOnPhone && triggers.onNewFile) vm.updateDraft { it.copy(triggers = it.triggers.copy(onNewFile = false)) }
    }
    val whenCount = if (sourceOnPhone) 4 else 3
    val scroll = rememberScrollState()
    // Une méthode vient d'être choisie au doigt : son avertissement doit se voir (pas à l'ouverture en modification).
    var picked by remember { mutableStateOf(false) }
    val reduceMotion = LocalReduceMotion.current
    val density = LocalDensity.current
    // Au-dessus du dégradé des boutons, qui pâlirait la fin du texte.
    val bottomBar = with(density) { (WizardBottomSpace + 48.dp).toPx() } + WindowInsets.navigationBars.getBottom(density)

    WizardPage(
        step = 2,
        editing = editing,
        onClose = close,
        scroll = scroll,
        actions = {
            if (editing) {
                if (recreate) {
                    PillButton(stringResource(R.string.action_back), { nav.back() }, Modifier.weight(1f), style = PillStyle.Outlined)
                } else {
                    PillButton(stringResource(R.string.action_cancel), close, Modifier.weight(1f), style = PillStyle.Outlined)
                }
                WizardSaveButton(vm, stringResource(R.string.action_save), enabled = draft.isComplete) { vm.saveDraft() }
            } else {
                PillButton(stringResource(R.string.action_back), { nav.back() }, Modifier.weight(1f), style = PillStyle.Outlined)
                PillButton(
                    stringResource(R.string.action_next), { nav.open(Screen.Nouveau3()) }, Modifier.weight(2f),
                    icon = Sym.ArrowForward, iconAfter = true,
                )
            }
        },
    ) {
        WizardSection(stringResource(R.string.create_method), Modifier.padding(top = 20.dp).rise(0))
        val methodGroup = stringResource(R.string.create_method_group)
        val remoteName = storages.firstOrNull { it.id == draft.remote?.storageId && !it.isPhone }?.name
        Column(Modifier.rise(1).semantics { contentDescription = methodGroup }.selectableGroup()) {
            SyncDirection.entries.forEach { direction ->
                val methods = SyncMethod.of(direction)
                MethodGroupLabel(stringResource(direction.groupLabel()), Modifier.padding(top = 12.dp))
                GroupedList(Modifier.padding(top = 6.dp)) {
                    methods.forEachIndexed { i, method ->
                        GroupedRadioRow(
                            index = i, count = methods.size, icon = methodIcon(method),
                            title = methodName(method), subtitle = methodDetail(method),
                            selected = draft.method == method,
                            onSelect = {
                                picked = true
                                vm.updateDraft { it.withMethod(method) }
                            },
                        )
                    }
                }
                // Avertissement sous le groupe de la méthode choisie quand elle supprime des fichiers (miroir, ou
                // « … puis supprimer ») : apparaît comme les sections d'ART (déroulé + fondu).
                val warned = draft.method.takeIf { it.direction == direction && it.direction != SyncDirection.TwoWay && it.canDelete }
                val shown = rememberLast(warned)
                AnimatedVisibility(
                    warned != null,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    if (shown != null) {
                        var hiddenBelow by remember { mutableFloatStateOf(0f) }
                        DeletionWarning(
                            deletionWarning(shown, remoteName, draft.options.keepVersions),
                            Modifier.padding(top = 8.dp).onGloballyPositioned {
                                val page = it.findRootCoordinates().size.height
                                hiddenBelow = it.positionInRoot().y + it.size.height + bottomBar - page
                            },
                        )
                        // Une fois déroulé : remonté juste au-dessus des boutons du bas s'ils le cachent.
                        val open = transition.currentState == EnterExitState.Visible && warned != null
                        LaunchedEffect(open, shown) {
                            if (!open || !picked) return@LaunchedEffect
                            repeat(2) { withFrameNanos { } } // le temps que le nouveau texte soit mesuré
                            picked = false
                            if (hiddenBelow > 0f) {
                                if (reduceMotion) scroll.scrollBy(hiddenBelow) else scroll.animateScrollBy(hiddenBelow)
                            }
                        }
                    }
                }
            }
        }

        WizardSection(stringResource(R.string.create_when), Modifier.padding(top = 24.dp).rise(2))
        GroupedList(Modifier.padding(top = 8.dp).rise(3)) {
            GroupedRow(
                index = 0, count = whenCount,
                title = stringResource(R.string.create_schedule),
                subtitle = if (triggers.scheduled) scheduleText(triggers) else stringResource(R.string.create_schedule_off),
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
                title = stringResource(R.string.create_wifi_only),
                subtitle = stringResource(
                    if (mobileDataOffInSettings(triggers)) R.string.sync_cond_mobile_off else R.string.create_wifi_only_detail,
                ),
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
            val photos = draft.local?.path?.startsWith("/DCIM", ignoreCase = true) == true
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
                val presets = SyncInterval.presets
                val count = presets.size + 2
                presets.forEachIndexed { i, interval ->
                    GroupedRadioRow(
                        index = i, count = count, icon = Sym.Schedule,
                        title = intervalText(interval),
                        selected = triggers.scheduled && triggers.dailyAt == null && triggers.interval == interval,
                        onSelect = {
                            vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = true, interval = interval, dailyAt = null)) }
                            dismiss()
                        },
                    )
                }
                // « Personnalisé… » : la valeur choisie en sous-titre quand elle n'est pas un des choix rapides.
                val custom = triggers.scheduled && triggers.dailyAt == null && !triggers.interval.isPreset
                GroupedRadioRow(
                    index = presets.size, count = count, icon = Sym.Edit,
                    title = stringResource(R.string.create_interval_custom),
                    subtitle = if (custom) intervalText(triggers.interval) else null,
                    selected = custom,
                    onSelect = {
                        dismiss()
                        customDialog = true
                    },
                )
                val daily = triggers.scheduled && triggers.dailyAt != null
                GroupedRadioRow(
                    index = presets.size + 1, count = count, icon = Sym.Schedule,
                    title = stringResource(R.string.create_daily),
                    subtitle = if (daily) scheduleText(triggers) else null,
                    selected = daily,
                    onSelect = {
                        dismiss()
                        dailyDialog = true
                    },
                )
            }
        }
    }

    if (customDialog) {
        CustomIntervalDialog(
            initial = triggers.interval,
            onConfirm = { interval ->
                customDialog = false
                vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = true, interval = interval, dailyAt = null)) }
            },
            onDismiss = { customDialog = false },
        )
    }

    if (dailyDialog) {
        DailyTimeDialog(
            initial = triggers.dailyAt ?: DefaultDailyAt,
            onConfirm = { at ->
                dailyDialog = false
                vm.updateDraft { it.copy(triggers = it.triggers.copy(scheduled = true, dailyAt = at)) }
            },
            onDismiss = { dailyDialog = false },
        )
    }
}

/** Heure proposée d'abord : 03:00, quand le téléphone est en général en charge et sur le Wi-Fi. */
private const val DefaultDailyAt = 3 * 60

/** « Double sens », « Envoi », « Réception » au-dessus de chaque groupe de méthodes. */
private fun SyncDirection.groupLabel(): Int = when (this) {
    SyncDirection.TwoWay -> R.string.sync_method_group_two_way
    SyncDirection.Send -> R.string.sync_method_group_send
    SyncDirection.Receive -> R.string.sync_method_group_receive
}

/** Titre d'un groupe de méthodes : 13/20/600 `primary`, 4 dp de marge (comme les en-têtes de section d'ART). */
@Composable
private fun MethodGroupLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(horizontal = 4.dp).semantics { heading() }, style = rf(13, 20, 600), color = cs.primary)
}

/**
 * Ce que supprime [method] : le côté qui reçoit perd ce qui n'est pas de l'autre côté (miroir), ou le côté qui envoie
 * perd chaque fichier une fois sa copie vérifiée (« … puis supprimer »). [remoteName] : nom du stockage distant choisi.
 */
@Composable
private fun deletionWarning(method: SyncMethod, remoteName: String?, keepVersions: Int): String {
    val plain = remoteName?.let { storageRef(it) } ?: stringResource(R.string.create_remote_plain)
    val de = remoteName?.let { storageRef(it, NameForm.De) } ?: stringResource(R.string.create_remote_de)
    val none = keepVersions <= 0
    return when (method) {
        SyncMethod.SendMirror ->
            stringResource(if (none) R.string.create_warning_send_mirror_none else R.string.create_warning_send_mirror, de)
        SyncMethod.ReceiveMirror ->
            stringResource(if (none) R.string.create_warning_receive_mirror_none else R.string.create_warning_receive_mirror, plain)
        SyncMethod.SendThenDelete -> stringResource(R.string.create_warning_send_then_delete, plain)
        SyncMethod.ReceiveThenDelete -> stringResource(R.string.create_warning_receive_then_delete, de)
        else -> ""
    }
}

/**
 * Bandeau sous les méthodes qui suppriment : `errorContainer`, rayon 20, `warning` 20 à 12 dp d'un texte 13/18.
 */
@Composable
private fun DeletionWarning(text: String, modifier: Modifier = Modifier) {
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
        Text(text, Modifier.weight(1f), style = rf(13, 18), color = cs.onErrorContainer)
    }
}
