package com.allsync.ui.screens.create

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.JobDraft
import com.allsync.data.model.JobOverlap
import com.allsync.data.model.Side
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.nav.Navigator
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.EndpointInfo
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.StepHeader
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.screens.config.InfoDialog
import com.allsync.ui.screens.config.SAVING_LABEL_DELAY_MS
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Place sous le contenu d'une étape : les boutons du bas (56 dp), leur marge de 24 dp et 24 dp d'air. */
internal val WizardBottomSpace = 104.dp

/**
 * Gabarit d'une étape de l'assistant : en-tête à segments (« Nouveau job », « 1 / 3 »), contenu défilant (qui remonte
 * au-dessus du clavier) et boutons du bas posés sur le dégradé de [BottomActions].
 */
@Composable
internal fun WizardPage(
    step: Int,
    editing: Boolean,
    onClose: () -> Unit,
    actions: @Composable RowScope.() -> Unit,
    scroll: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Box(Modifier.fillMaxSize()) {
        PageColumn(Modifier.imePadding(), bottomSpace = WizardBottomSpace, scroll = scroll) {
            StepHeader.Wizard(
                step = step,
                onClose = onClose,
                title = stringResource(if (editing) R.string.create_edit_title else R.string.new_job),
            )
            content()
        }
        BottomActions(Modifier.align(Alignment.BottomCenter), content = actions)
    }
}

/** Titre de section des étapes 2 et 3 : 15/22/600 `onSurface`. */
@Composable
internal fun WizardSection(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = rf(15, 22, 600), color = cs.onSurface)
}

/**
 * Fermeture de l'assistant (X, « Annuler », et retour système quand il quitterait l'assistant) : si le brouillon a
 * changé depuis son ouverture, demande « Abandonner ce job ? » (ou « Abandonner les modifications ? » en
 * modification) ; sinon ferme tout de suite. Renvoie l'action de fermeture.
 *
 * @param backLeaves le retour système quitterait l'assistant (étape 1 d'un nouveau job, ou toute étape en
 *   modification) : il passe alors lui aussi par la question.
 */
@Composable
internal fun rememberWizardClose(vm: MainViewModel, nav: Navigator, draft: JobDraft, editing: Boolean, backLeaves: Boolean): () -> Unit {
    val changed = draft != vm.draftBaseline
    var asking by rememberSaveable { mutableStateOf(false) }
    ToolBack(enabled = changed && backLeaves) { asking = true }
    // Pendant l'enregistrement, rien à abandonner : il va au bout, puis l'assistant se ferme.
    val saving by vm.savingDraft.collectAsStateWithLifecycle()
    ToolBack(enabled = saving) {}
    val saveFailed by vm.draftSaveFailed.collectAsStateWithLifecycle()
    if (saveFailed) {
        InfoDialog(
            title = stringResource(R.string.cfg_add_save_failed_title),
            text = stringResource(if (editing) R.string.create_save_failed_edit_text else R.string.create_save_failed_text),
            onDismiss = vm::hideDraftSaveFailed,
        )
    }
    EncryptionDialogs(vm, nav, draft)
    val overlap by vm.draftOverlap.collectAsStateWithLifecycle()
    overlap?.takeIf { (saved, _) -> saved == draft }?.let { (_, jobs) ->
        OverlapDialog(jobs, vm, onSave = { vm.saveDraft(despiteOverlap = true) }, onDismiss = vm::hideDraftOverlap)
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(stringResource(if (editing) R.string.create_abandon_edit_title else R.string.create_abandon_title)) },
            text = {
                Text(
                    stringResource(if (editing) R.string.create_abandon_edit_text else R.string.create_abandon_text),
                    style = rf(14, 20),
                )
            },
            confirmButton = {
                TextButton({
                    asking = false
                    nav.closeWizard()
                }) { Text(stringResource(R.string.create_abandon_confirm)) }
            },
            dismissButton = { TextButton({ asking = false }) { Text(stringResource(R.string.create_abandon_dismiss)) } },
        )
    }
    return { if (!saving) { if (changed) asking = true else nav.closeWizard() } }
}

/** Avant d'enregistrer : le dossier sert aussi à d'autres jobs, et des fichiers peuvent être supprimés. Une phrase par job. */
@Composable
private fun OverlapDialog(overlaps: List<JobOverlap>, vm: MainViewModel, onSave: () -> Unit, onDismiss: () -> Unit) {
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(pluralStringResource(R.plurals.create_overlap_title, overlaps.distinctBy { it.other.id }.size)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                overlaps.forEach { o ->
                    val storage = storages.firstOrNull { it.id == o.folder.storageId }?.name.orEmpty()
                    val risk = when {
                        o.deletes && o.deleted -> R.string.create_overlap_both
                        o.deletes -> R.string.create_overlap_deletes
                        else -> R.string.create_overlap_deleted
                    }
                    Text(stringResource(risk, o.other.name, o.folder.path, storage), style = rf(14, 20))
                }
            }
        },
        confirmButton = { TextButton(onSave) { Text(stringResource(R.string.create_overlap_save)) } },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.a11y_edit)) } },
    )
}

/**
 * Le bouton qui enregistre le brouillon ([text] : « Enregistrer », « Créer le job »), grisé pendant l'enregistrement ;
 * s'il tarde (synchro du job à arrêter d'abord), il le dit, comme celui d'un stockage.
 */
@Composable
internal fun RowScope.WizardSaveButton(vm: MainViewModel, text: String, enabled: Boolean, onClick: () -> Unit) {
    val saving by vm.savingDraft.collectAsStateWithLifecycle()
    var slow by remember { mutableStateOf(false) }
    LaunchedEffect(saving) {
        slow = false
        if (saving) {
            delay(SAVING_LABEL_DELAY_MS)
            slow = true
        }
    }
    PillButton(
        if (slow) stringResource(R.string.cfg_add_saving) else text, onClick, Modifier.weight(2f),
        icon = Sym.Check, enabled = enabled && !saving,
    )
}

/**
 * Feuille de choix (port de la feuille de filtres d'ART : `ModalBottomSheet` `surfaceContainerLow`, titre
 * `gs(24,30,500)`, marges 20). [content] reçoit `dismiss`, qui referme la feuille en l'animant avant [onDismiss].
 */
@Composable
internal fun ChoiceSheet(
    title: String,
    onDismiss: () -> Unit,
    content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit,
) {
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    val scope = rememberCoroutineScope()
    val dismiss: () -> Unit = {
        scope.launch { state.hide() }.invokeOnCompletion { if (!state.isVisible) onDismiss() }
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surfaceContainerLow) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            Text(
                title, Modifier.padding(start = 4.dp, bottom = 16.dp).semantics { heading() },
                style = gs(24, 30, 500), color = cs.onSurface,
            )
            content(dismiss)
        }
    }
}

/** « Téléphone », « NAS · SMB », « Nextcloud · WebDAV », « Serveur FTP · FTPS ». */
@Composable
internal fun storageTitle(storage: Storage): String {
    val type = when (storage.type) {
        StorageType.PHONE -> return storage.name
        StorageType.SMB -> R.string.create_type_smb
        StorageType.SFTP -> R.string.create_type_sftp
        StorageType.WEBDAV -> R.string.create_type_webdav
        StorageType.FTP -> if (storage.secure) R.string.create_type_ftps else R.string.create_type_ftp
    }
    return stringResource(R.string.create_storage_title, storage.name, stringResource(type))
}

/**
 * La carte d'un côté du brouillon, null tant qu'aucun dossier n'est choisi, que son stockage a disparu, ou qu'il n'est
 * pas du bon genre pour [side] (un job v0.1 à recréer : le téléphone côté distant, ou un serveur côté local).
 */
@Composable
internal fun endpointInfo(storages: List<Storage>, storageId: Long?, path: String?, side: Side): EndpointInfo? {
    val storage = storages.firstOrNull { it.id == storageId }?.takeIf { it.fits(side) } ?: return null
    return EndpointInfo(storage.type, storageTitle(storage), path ?: "/")
}

/** Un stockage peut servir de [side] : le téléphone pour le dossier local, un stockage réseau pour le distant. */
internal fun Storage.fits(side: Side): Boolean = if (side == Side.Local) isPhone else !isPhone
