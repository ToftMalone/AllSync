package com.allsync.ui.screens.sync

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Synchro terminée, exécution [runId] (maquette `Termine.dc.html`) : Fermer / Terminé → Accueil ; Voir le journal →
 * Historique.
 */
@Composable
fun TermineScreen(runId: Long, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_termine),
        details = "runId = $runId",
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_close)) { nav.home() },
            PlaceholderLink(stringResource(R.string.screen_historique)) { nav.open(Screen.Historique) },
        ),
    )
}
