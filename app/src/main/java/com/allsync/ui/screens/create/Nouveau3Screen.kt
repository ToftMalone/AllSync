package com.allsync.ui.screens.create

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.Filters
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncMethod
import com.allsync.ui.components.storageRef
import com.allsync.util.NameForm
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.Storage
import com.allsync.nav.Navigator
import com.allsync.ui.components.AddChip
import com.allsync.ui.components.AllSyncInputChip
import com.allsync.ui.components.ChipBox
import com.allsync.ui.components.GroupedList
import com.allsync.ui.components.GroupedRadioRow
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.components.GroupedSwitchRow
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.RowChevron
import com.allsync.ui.components.rise
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import kotlinx.coroutines.android.awaitFrame
import kotlin.math.roundToInt

/** Les choix ouverts depuis une ligne d'options. */
private enum class OptionSheet { Conflicts, Versions, Encrypt, Notify }

/** Nombre maximal d'anciennes versions gardées (SPEC 10.B Q32). */
private const val MAX_VERSIONS = 10

/**
 * Nouveau job, étape 3 (maquette `Nouveau3.dc.html`) : filtres et options. « Ajouter » ouvre un petit champ en ligne
 * dans la boîte de motifs ; « En cas de conflit », « Garder les anciennes versions » et « Notifier à la fin » ouvrent
 * leur feuille de choix. Retour → étape 2 ; « Créer le job » → Détail du nouveau job (l'assistant quitte la pile).
 * [editJobId] non nul : modification (Annuler / Enregistrer).
 */
@Composable
fun Nouveau3Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val editing = editJobId != null
    // Motifs en cours de saisie (null : champ fermé). Un bouton touché ne retire pas le focus du champ : le motif tapé
    // compte donc déjà ici, et chaque sortie de l'écran l'ajoute d'abord au brouillon.
    var includeText by rememberSaveable { mutableStateOf<String?>(null) }
    var excludeText by rememberSaveable { mutableStateOf<String?>(null) }
    fun addInclude() {
        val text = includeText ?: return
        includeText = null
        vm.updateDraft { it.copy(filters = it.filters.plusTyped(include = text)) }
    }
    fun addExclude() {
        val text = excludeText ?: return
        excludeText = null
        vm.updateDraft { it.copy(filters = it.filters.plusTyped(exclude = text)) }
    }
    val typed = draft.copy(filters = draft.filters.plusTyped(includeText, excludeText))
    val close = rememberWizardClose(vm, nav, typed, editing, backLeaves = editing)
    val leave = {
        addInclude()
        addExclude()
        nav.back()
        Unit
    }
    ToolBack(enabled = !editing && typed != draft, leave)
    val save = {
        addInclude()
        addExclude()
        vm.saveDraft()
    }
    val haptics = AllSyncTheme.haptics
    var sheet by rememberSaveable { mutableStateOf<OptionSheet?>(null) }
    val options = draft.options
    val context = LocalContext.current
    val notifyPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    // Choisir d'être notifié demande l'autorisation des notifications (Android 13+) si elle manque.
    fun askNotify(notify: NotifyWhen) {
        if (notify != NotifyWhen.Never && Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    // « Téléphone gagne » / « NAS gagne » : le stockage du dossier local et celui du dossier distant.
    val local = storages.firstOrNull { it.id == draft.local?.storageId }
    val remote = storages.firstOrNull { it.id == draft.remote?.storageId }

    // Le job enregistré, s'il était déjà chiffré : son mot de passe est dans le coffre, sauf s'il est à saisir.
    val saved = editJobId?.let(vm.repository::job)?.takeIf { it.options.encrypt }
    val passwordKept = saved != null && !saved.encryptionPasswordMissing
    val passwordKnown = draft.encryptionPassword != null || passwordKept

    WizardPage(
        step = 3,
        editing = editing,
        onClose = close,
        actions = {
            if (editing) {
                PillButton(stringResource(R.string.action_cancel), close, Modifier.weight(1f), style = PillStyle.Outlined)
                WizardSaveButton(vm, stringResource(R.string.action_save), enabled = draft.isComplete, onClick = save)
            } else {
                PillButton(stringResource(R.string.action_back), leave, Modifier.weight(1f), style = PillStyle.Outlined)
                WizardSaveButton(vm, stringResource(R.string.action_create_job), enabled = draft.isComplete) {
                    haptics.confirm()
                    save()
                }
            }
        },
    ) {
        WizardSection(stringResource(R.string.create_include), Modifier.padding(top = 20.dp).rise(0))
        PatternBox(
            patterns = draft.filters.include,
            onRemove = { p -> vm.updateDraft { it.copy(filters = it.filters.copy(include = it.filters.include - p)) } },
            text = includeText,
            onText = { includeText = it },
            onAdd = ::addInclude,
            modifier = Modifier.padding(top = 8.dp).rise(1),
        )
        WizardSection(stringResource(R.string.create_exclude), Modifier.padding(top = 16.dp).rise(2))
        PatternBox(
            patterns = draft.filters.exclude,
            onRemove = { p -> vm.updateDraft { it.copy(filters = it.filters.copy(exclude = it.filters.exclude - p)) } },
            text = excludeText,
            onText = { excludeText = it },
            onAdd = ::addExclude,
            modifier = Modifier.padding(top = 8.dp).rise(3),
        )

        WizardSection(stringResource(R.string.create_options), Modifier.padding(top = 20.dp).rise(4))
        GroupedList(Modifier.padding(top = 8.dp).rise(5)) {
            GroupedRow(
                index = 0, count = 5, height = 60.dp,
                title = stringResource(R.string.create_conflicts),
                subtitle = conflictLabel(options.conflictPolicy, local, remote),
                leading = { GroupedRowIcon(Sym.Warning) },
                trailing = { RowChevron() },
                onClick = { sheet = OptionSheet.Conflicts },
            )
            GroupedRow(
                index = 1, count = 5, height = 60.dp,
                title = stringResource(R.string.create_versions),
                subtitle = versionsLabel(options.keepVersions),
                leading = { GroupedRowIcon(Sym.Notes) },
                trailing = { RowChevron() },
                onClick = { sheet = OptionSheet.Versions },
            )
            GroupedSwitchRow(
                index = 2, count = 5, icon = Sym.VerifiedUser, height = 60.dp,
                title = stringResource(R.string.create_hash), subtitle = stringResource(R.string.create_hash_detail),
                checked = options.compareByHash,
                onCheckedChange = { on -> vm.updateDraft { it.copy(options = it.options.copy(compareByHash = on)) } },
            )
            // L'activer demande le mot de passe d'abord : l'option ne s'allume qu'avec lui. La ligne permet d'en changer.
            GroupedRow(
                index = 3, count = 5, height = 60.dp,
                title = stringResource(R.string.create_encrypt),
                subtitle = stringResource(
                    when {
                        !options.encrypt -> R.string.create_encrypt_off
                        passwordKnown -> R.string.create_encrypt_on
                        else -> R.string.create_encrypt_missing
                    },
                ),
                subtitleColor = if (options.encrypt && !passwordKnown) cs.error else cs.onSurfaceVariant,
                leading = { GroupedRowIcon(Sym.Lock) },
                trailing = {
                    Switch(options.encrypt, onCheckedChange = { on ->
                        haptics.segment()
                        if (on && !passwordKnown) sheet = OptionSheet.Encrypt
                        else vm.updateDraft { it.copy(options = it.options.copy(encrypt = on)) }
                    })
                },
                onClick = { sheet = OptionSheet.Encrypt },
            )
            // Trois choix (SPEC 10.B Q33) : la ligne ouvre la feuille, l'interrupteur passe de « Jamais » au choix par défaut.
            GroupedRow(
                index = 4, count = 5, height = 60.dp,
                title = stringResource(R.string.create_notify),
                subtitle = stringResource(options.notify.label()),
                leading = { GroupedRowIcon(Sym.Notifications) },
                trailing = {
                    Switch(options.notify != NotifyWhen.Never, onCheckedChange = { on ->
                        haptics.segment()
                        val notify = if (on) NotifyWhen.OnError else NotifyWhen.Never
                        vm.updateDraft { it.copy(options = it.options.copy(notify = notify)) }
                        askNotify(notify)
                    })
                },
                onClick = { sheet = OptionSheet.Notify },
            )
        }
    }

    when (sheet) {
        OptionSheet.Conflicts -> ChoiceSheet(stringResource(R.string.create_conflicts), onDismiss = { sheet = null }) { dismiss ->
            val all = ConflictPolicy.entries
            GroupedList(Modifier.selectableGroup()) {
                all.forEachIndexed { i, policy ->
                    GroupedRadioRow(
                        index = i, count = all.size, icon = policy.icon(local, remote),
                        title = conflictLabel(policy, local, remote),
                        selected = options.conflictPolicy == policy,
                        onSelect = {
                            vm.updateDraft { it.copy(options = it.options.copy(conflictPolicy = policy)) }
                            dismiss()
                        },
                    )
                }
            }
        }
        OptionSheet.Versions -> ChoiceSheet(stringResource(R.string.create_versions), onDismiss = { sheet = null }) { dismiss ->
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerLowest)
                    .padding(horizontal = 20.dp, vertical = 16.dp),
            ) {
                Text(versionsLabel(options.keepVersions), style = gs(22, 28, 500, tnum = true), color = cs.onSurface)
                Text(
                    when {
                        options.keepVersions > 0 -> stringResource(R.string.create_versions_expire, versionsWhere(draft.method, remote))
                        draft.method.canDelete && !draft.method.deletesAfterTransfer -> stringResource(R.string.create_versions_none_deleted)
                        else -> stringResource(R.string.create_versions_none_replaced)
                    },
                    Modifier.padding(top = 2.dp),
                    style = rf(13, 18), color = cs.onSurfaceVariant,
                )
                val slider = remember { SliderState(options.keepVersions.toFloat(), MAX_VERSIONS - 1, 0f..MAX_VERSIONS.toFloat()) }
                Slider(
                    slider,
                    onValueChange = { v ->
                        slider.value = v
                        val n = v.roundToInt().coerceIn(0, MAX_VERSIONS)
                        if (n != draftVersions(vm)) {
                            haptics.segment()
                            vm.updateDraft { it.copy(options = it.options.copy(keepVersions = n)) }
                        }
                    },
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            PillButton(
                stringResource(R.string.action_done), dismiss, Modifier.fillMaxWidth().padding(top = 16.dp),
                height = 48.dp,
            )
        }
        OptionSheet.Encrypt -> EncryptionSheet(
            text = when {
                saved == null -> stringResource(
                    R.string.create_encrypt_text,
                    remote?.let { storageRef(it.name, NameForm.De) } ?: stringResource(R.string.create_remote_de),
                )
                passwordKept -> stringResource(R.string.create_encrypt_text_change)
                else -> stringResource(R.string.create_encrypt_text_missing)
            },
            // Retapé, il a pu être choisi ailleurs (rclone, une autre version) : sa longueur n'est plus à discuter.
            minLength = if (saved != null && !passwordKept) 1 else MIN_ENCRYPTION_PASSWORD,
            onDismiss = { sheet = null },
            onPassword = { password ->
                vm.updateDraft { it.copy(options = it.options.copy(encrypt = true), encryptionPassword = password) }
            },
        )
        OptionSheet.Notify -> ChoiceSheet(stringResource(R.string.create_notify), onDismiss = { sheet = null }) { dismiss ->
            val all = listOf(NotifyWhen.Never, NotifyWhen.OnError, NotifyWhen.Always)
            GroupedList(Modifier.selectableGroup()) {
                all.forEachIndexed { i, notify ->
                    GroupedRadioRow(
                        index = i, count = all.size, icon = notify.icon(),
                        title = stringResource(notify.label()),
                        selected = options.notify == notify,
                        onSelect = {
                            vm.updateDraft { it.copy(options = it.options.copy(notify = notify)) }
                            askNotify(notify)
                            dismiss()
                        },
                    )
                }
            }
        }
        null -> Unit
    }
}

private fun draftVersions(vm: MainViewModel): Int = vm.draft.value.options.keepVersions

@Composable
private fun conflictLabel(policy: ConflictPolicy, local: Storage?, remote: Storage?): String = when (policy) {
    ConflictPolicy.Ask -> stringResource(R.string.create_conflict_ask)
    ConflictPolicy.NewestWins -> stringResource(R.string.create_conflict_newest)
    ConflictPolicy.LocalWins -> local?.let { stringResource(R.string.create_conflict_side_wins, it.name) }
        ?: stringResource(R.string.create_conflict_local_wins)
    ConflictPolicy.RemoteWins -> remote?.let { stringResource(R.string.create_conflict_side_wins, it.name) }
        ?: stringResource(R.string.create_conflict_remote_wins)
    ConflictPolicy.KeepBoth -> stringResource(R.string.create_conflict_keep_both)
}

private fun ConflictPolicy.icon(local: Storage?, remote: Storage?): String = when (this) {
    ConflictPolicy.Ask -> Sym.Warning
    ConflictPolicy.NewestWins -> Sym.Schedule
    ConflictPolicy.LocalWins -> local?.type?.shapeSpec()?.icon ?: Sym.Smartphone
    ConflictPolicy.RemoteWins -> remote?.type?.shapeSpec()?.icon ?: Sym.Dns
    ConflictPolicy.KeepBoth -> Sym.ContentCopy
}

/**
 * Où vont les anciennes versions : dans `.allsync/` du côté écrit, donc du distant pour un envoi, du téléphone pour une
 * réception, des deux à double sens.
 */
@Composable
private fun versionsWhere(method: SyncMethod, remote: Storage?): String {
    val de = remote?.let { storageRef(it.name, NameForm.De) } ?: stringResource(R.string.create_remote_de)
    return when (method.direction) {
        SyncDirection.Send -> stringResource(R.string.create_versions_where_remote, de)
        SyncDirection.Receive -> stringResource(R.string.create_versions_where_phone)
        SyncDirection.TwoWay -> stringResource(R.string.create_versions_where_both)
    }
}

@Composable
private fun versionsLabel(count: Int): String =
    if (count <= 0) stringResource(R.string.create_versions_none)
    else pluralStringResource(R.plurals.create_versions_count, count, count)

private fun NotifyWhen.label(): Int = when (this) {
    NotifyWhen.Never -> R.string.create_notify_never
    NotifyWhen.OnError -> R.string.create_notify_error
    NotifyWhen.Always -> R.string.create_notify_always
}

private fun NotifyWhen.icon(): String = when (this) {
    NotifyWhen.Never -> Sym.Block
    NotifyWhen.OnError -> Sym.Error
    NotifyWhen.Always -> Sym.Notifications
}

/**
 * Une boîte de motifs glob (maquette : rayon 20, `surfaceContainer`, padding 10, écart 6) : une puce par motif avec
 * son bouton Retirer, puis « Ajouter », qui se change en petit champ (36 dp, rayon 10, blanc, bord 2 dp `primary`).
 * [text] est le motif en cours de saisie, null quand le champ est fermé. Entrée ou perte du focus l'ajoute ([onAdd]).
 */
@Composable
private fun PatternBox(
    patterns: List<String>,
    onRemove: (String) -> Unit,
    text: String?,
    onText: (String) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    ChipBox(modifier) {
        patterns.forEach { p -> AllSyncInputChip(p, onRemove = { onRemove(p) }) }
        if (text != null) PatternField(text, onText, onAdd) else AddChip(onClick = { onText("") })
    }
}

/** Les filtres avec les motifs tapés [include] et [exclude], sauf vides ou déjà là. */
internal fun Filters.plusTyped(include: String? = null, exclude: String? = null): Filters {
    fun List<String>.plusTyped(text: String?): List<String> {
        val p = text?.trim().orEmpty()
        return if (p.isEmpty() || p in this) this else this + p
    }
    return copy(include = this.include.plusTyped(include), exclude = this.exclude.plusTyped(exclude))
}

@Composable
private fun PatternField(text: String, onText: (String) -> Unit, onDone: () -> Unit) {
    val focus = remember { FocusRequester() }
    var hadFocus by remember { mutableStateOf(false) }
    val label = stringResource(R.string.create_pattern_field)
    val shape = RoundedCornerShape(10.dp)
    val style = rf(13, 18, 600).copy(color = cs.onSurface)
    LaunchedEffect(Unit) {
        awaitFrame()
        runCatching { focus.requestFocus() }
    }
    BasicTextField(
        value = text,
        onValueChange = { onText(it.replace("\n", "")) },
        modifier = Modifier
            .height(36.dp)
            .widthIn(min = 96.dp)
            .focusRequester(focus)
            .onFocusChanged { state ->
                if (state.isFocused) hadFocus = true
                else if (hadFocus) onDone()
            }
            .semantics { contentDescription = label },
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(cs.primary),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { onDone() }),
        decorationBox = { inner ->
            Row(
                Modifier
                    .height(36.dp)
                    .clip(shape)
                    .background(cs.surfaceContainerLowest)
                    .border(2.dp, cs.primary, shape)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Start,
            ) {
                Box(Modifier.widthIn(min = PatternMinWidth), contentAlignment = Alignment.CenterStart) {
                    if (text.isEmpty()) Text(stringResource(R.string.create_pattern_hint), style = style, color = cs.onSurfaceVariant)
                    inner()
                }
            }
        },
    )
}

/** Largeur minimale du texte du champ de motif (le champ grandit avec ce qu'on tape). */
private val PatternMinWidth = 72.dp
