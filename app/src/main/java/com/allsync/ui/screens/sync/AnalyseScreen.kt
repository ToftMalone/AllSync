package com.allsync.ui.screens.sync

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/** Analyse du job [jobId] (maquette `Analyse.dc.html`) : Retour → Job ; « Synchroniser N fichiers » → Synchro en cours. */
@Composable
fun AnalyseScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_analyse),
        details = "jobId = $jobId",
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { nav.back() },
            PlaceholderLink(stringResource(R.string.screen_en_cours)) { nav.replaceTop(Screen.EnCours(jobId)) },
        ),
    )
}
