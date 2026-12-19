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
 * Détail du job [jobId] (maquette `Job.dc.html`) : lignes de réglages → Nouveau job 2/3 en modification ; Dernière
 * synchro → Synchro terminée ; Analyser → Analyse ; Synchroniser → Synchro en cours.
 */
@Composable
fun JobScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_job),
        details = "jobId = $jobId",
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { nav.back() },
            PlaceholderLink(stringResource(R.string.a11y_home)) { nav.home() },
            PlaceholderLink(stringResource(R.string.screen_nouveau_2)) { nav.open(Screen.Nouveau2(editJobId = jobId)) },
            PlaceholderLink(stringResource(R.string.screen_nouveau_3)) { nav.open(Screen.Nouveau3(editJobId = jobId)) },
            PlaceholderLink(stringResource(R.string.screen_analyse)) { nav.open(Screen.Analyse(jobId)) },
            PlaceholderLink(stringResource(R.string.screen_en_cours)) { nav.open(Screen.EnCours(jobId)) },
        ),
    )
}
