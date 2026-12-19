package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/** Réglages (maquette `Reglages.dc.html`) : Retour → Accueil. Thème et couleurs dynamiques via `vm.updateSettings`. */
@Composable
fun ReglagesScreen(vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_reglages),
        links = listOf(PlaceholderLink(stringResource(R.string.action_back)) { nav.back() }),
    )
}
