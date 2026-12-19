package com.allsync.ui.screens.create

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Nouveau job, étape 2 (maquette `Nouveau2.dc.html`) : mode et quand synchroniser. Retour → étape 1 ; Suivant →
 * étape 3. [editJobId] non nul : modification du job depuis son Détail (Annuler / Enregistrer).
 */
@Composable
fun Nouveau2Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_nouveau_2),
        details = editJobId?.let { "editJobId = $it" },
        links = buildList {
            add(PlaceholderLink(stringResource(R.string.action_back)) { nav.back() })
            if (editJobId == null) {
                add(PlaceholderLink(stringResource(R.string.action_cancel)) { nav.closeWizard() })
                add(PlaceholderLink(stringResource(R.string.action_next)) { nav.open(Screen.Nouveau3()) })
            } else {
                add(PlaceholderLink(stringResource(R.string.action_save)) { vm.saveDraft() })
            }
        },
    )
}
