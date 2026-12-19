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
 * Synchro en cours du job [jobId] (maquette `EnCours.dc.html`) : `home` → Accueil ; `schedule` → Historique. À la fin
 * de la synchro, la navigation remplace cet écran par Synchro terminée.
 */
@Composable
fun EnCoursScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_en_cours),
        details = "jobId = $jobId",
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { nav.back() },
            PlaceholderLink(stringResource(R.string.a11y_home)) { nav.home() },
            PlaceholderLink(stringResource(R.string.screen_historique)) { nav.open(Screen.Historique) },
        ),
    )
}
