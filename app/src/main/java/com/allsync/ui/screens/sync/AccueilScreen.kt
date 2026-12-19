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
 * Accueil, onglet Jobs (maquette `Accueil.dc.html`) : `tune` → Réglages ; hero → Synchro en cours ; JobCard → Détail
 * (OK), Synchro en cours (en cours) ou Analyse (conflits). Le FAB et le dock sont dessinés par MainShell.
 */
@Composable
fun AccueilScreen(vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.app_name),
        links = listOf(
            PlaceholderLink(stringResource(R.string.screen_reglages)) { nav.open(Screen.Reglages) },
            PlaceholderLink(stringResource(R.string.screen_job)) { nav.open(Screen.Job(1L)) },
            PlaceholderLink(stringResource(R.string.screen_en_cours)) { nav.open(Screen.EnCours(2L)) },
            PlaceholderLink(stringResource(R.string.screen_analyse)) { nav.open(Screen.Analyse(4L)) },
        ),
    )
}
