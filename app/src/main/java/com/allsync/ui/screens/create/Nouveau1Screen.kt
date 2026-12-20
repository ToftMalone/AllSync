package com.allsync.ui.screens.create

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.DashedAddTile
import com.allsync.ui.components.EndpointPair
import com.allsync.ui.components.FieldSize
import com.allsync.ui.components.FilledField
import com.allsync.ui.components.PairLayout
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.pairDirection
import com.allsync.ui.components.rise
import com.allsync.ui.theme.Sym

/**
 * Nouveau job, étape 1 (maquette `Nouveau1.dc.html`) : nom, source, destination. Parcourir → Dossier ; Inverser ;
 * Ajouter un stockage → Ajouter un stockage ; Suivant → étape 2 (une fois le nom, la source et la destination
 * donnés) ; X / Annuler → ferme l'assistant (après « Abandonner ce job ? » si quelque chose a changé). [editJobId]
 * non nul : modification du job (Annuler / Enregistrer).
 */
@Composable
fun Nouveau1Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val editing = editJobId != null
    val close = rememberWizardClose(vm, nav, draft, editing, backLeaves = true)
    val focus = LocalFocusManager.current

    WizardPage(
        step = 1,
        editing = editing,
        onClose = close,
        actions = {
            PillButton(stringResource(R.string.action_cancel), close, Modifier.weight(1f), style = PillStyle.Outlined)
            if (editing) {
                PillButton(
                    stringResource(R.string.action_save), { vm.saveDraft() }, Modifier.weight(2f),
                    icon = Sym.Check, enabled = draft.isComplete,
                )
            } else {
                PillButton(
                    stringResource(R.string.action_next), { nav.open(Screen.Nouveau2()) }, Modifier.weight(2f),
                    icon = Sym.ArrowForward, iconAfter = true, enabled = draft.isComplete,
                )
            }
        },
    ) {
        FilledField(
            value = draft.name,
            onValueChange = { name -> vm.updateDraft { it.copy(name = name) } },
            modifier = Modifier.padding(top = 20.dp).rise(0),
            label = stringResource(R.string.create_name_label),
            size = FieldSize.Large,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        )
        EndpointPair(
            // Ordre provisoire (local puis distant) : l'écran sera refait pour la v2 (distant en haut, local dessous).
            source = endpointInfo(storages, draft.local?.storageId, draft.local?.path),
            dest = endpointInfo(storages, draft.remote?.storageId, draft.remote?.path),
            direction = draft.method.pairDirection(),
            layout = PairLayout.Vertical,
            modifier = Modifier.padding(top = 20.dp).rise(1),
            // Plus d'inversion : le sens vient de la méthode (Nouveau job 2).
            onSwap = null,
            onBrowse = { side ->
                focus.clearFocus()
                nav.open(Screen.Dossier(side))
            },
        )
        DashedAddTile(
            title = stringResource(R.string.create_add_storage),
            subtitle = stringResource(R.string.create_add_storage_detail),
            onClick = {
                focus.clearFocus()
                nav.open(Screen.AjoutStockage())
            },
            modifier = Modifier.padding(top = 16.dp).rise(2),
        )
    }
}
