package com.allsync.ui.screens.create

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Side
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Nouveau job, étape 1 (maquette `Nouveau1.dc.html`) : nom, source, destination. Parcourir → Dossier ; Ajouter un
 * stockage → Ajouter un stockage ; Suivant → étape 2 ; X / Annuler → ferme l'assistant. [editJobId] non nul :
 * modification du job (Annuler / Enregistrer).
 */
@Composable
fun Nouveau1Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_nouveau_1),
        details = editJobId?.let { "editJobId = $it" },
        links = buildList {
            add(PlaceholderLink(stringResource(R.string.action_cancel)) { if (editJobId == null) nav.closeWizard() else nav.back() })
            add(PlaceholderLink(stringResource(R.string.screen_dossier)) { nav.open(Screen.Dossier(Side.Source)) })
            add(PlaceholderLink(stringResource(R.string.screen_ajout_stockage)) { nav.open(Screen.AjoutStockage()) })
            if (editJobId == null) add(PlaceholderLink(stringResource(R.string.action_next)) { nav.open(Screen.Nouveau2()) })
            else add(PlaceholderLink(stringResource(R.string.action_save)) { vm.saveDraft() })
        },
    )
}
