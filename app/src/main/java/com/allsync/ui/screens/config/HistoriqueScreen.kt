package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Historique, onglet (maquette `Historique.dc.html`) : ligne réussie → Synchro terminée ; avec conflits → Analyse ;
 * échec → Détail du job.
 */
@Composable
fun HistoriqueScreen(vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_historique),
        links = listOf(
            PlaceholderLink(stringResource(R.string.screen_termine)) { nav.open(Screen.Termine(101L)) },
            PlaceholderLink(stringResource(R.string.screen_analyse)) { nav.open(Screen.Analyse(4L)) },
            PlaceholderLink(stringResource(R.string.screen_job)) { nav.open(Screen.Job(1L)) },
        ),
    )
}
