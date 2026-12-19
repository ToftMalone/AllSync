package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/** Stockages, onglet (maquette `Stockages.dc.html`) : « Ajouter » → Ajouter un stockage ; une carte → modification. */
@Composable
fun StockagesScreen(vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_stockages),
        links = listOf(
            PlaceholderLink(stringResource(R.string.screen_ajout_stockage)) { nav.open(Screen.AjoutStockage()) },
        ),
    )
}
