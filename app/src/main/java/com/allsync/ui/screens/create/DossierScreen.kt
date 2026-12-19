package com.allsync.ui.screens.create

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Side
import com.allsync.nav.Navigator
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Choix d'un dossier pour le côté [side] du job en préparation (maquette `Dossier.dc.html`, contenu par
 * `repository.listFolder`) : la descente dans les dossiers passe par `ToolBack` ; « Choisir » écrit le dossier dans
 * `vm.draft` puis revient à l'étape 1.
 */
@Composable
fun DossierScreen(side: Side, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_dossier),
        details = "side = $side",
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { nav.back() },
            PlaceholderLink(stringResource(R.string.action_choose)) {
                val chosen = if (side == Side.Source) Endpoint(FakeIds.PHONE, "/DCIM/Camera") else Endpoint(FakeIds.NAS, "/photos/Pixel")
                vm.updateDraft { it.withEndpoint(side, chosen) }
                nav.back()
            },
        ),
    )
}
