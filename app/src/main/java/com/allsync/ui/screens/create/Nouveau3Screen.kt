package com.allsync.ui.screens.create

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.Endpoint
import com.allsync.nav.Navigator
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Nouveau job, étape 3 (maquette `Nouveau3.dc.html`) : filtres et options. Retour → étape 2 ; « Créer le job » →
 * Détail du nouveau job (l'assistant quitte la pile). [editJobId] non nul : modification (Annuler / Enregistrer).
 */
@Composable
fun Nouveau3Screen(editJobId: Long?, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_nouveau_3),
        details = editJobId?.let { "editJobId = $it" },
        links = buildList {
            add(PlaceholderLink(stringResource(R.string.action_back)) { nav.back() })
            if (editJobId == null) {
                add(PlaceholderLink(stringResource(R.string.action_cancel)) { nav.closeWizard() })
                add(PlaceholderLink(stringResource(R.string.action_create_job)) {
                    // Écran provisoire : complète le brouillon avec des valeurs de démonstration s'il en manque.
                    vm.updateDraft {
                        it.copy(
                            name = it.name.ifBlank { "Photos" },
                            source = it.source ?: Endpoint(FakeIds.PHONE, "/DCIM/Camera"),
                            destination = it.destination ?: Endpoint(FakeIds.NAS, "/photos/Pixel"),
                        )
                    }
                    vm.saveDraft()
                })
            } else {
                add(PlaceholderLink(stringResource(R.string.action_save)) { vm.saveDraft() })
            }
        },
    )
}
