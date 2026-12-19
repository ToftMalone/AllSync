package com.allsync.ui.screens.sync

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Synchro en cours du job [jobId] (maquette `EnCours.dc.html`, données dans `repository.runs[jobId]`) : `home` →
 * Accueil ; `schedule` → Historique ; Mettre en pause / Reprendre. À la fin de la synchro, la navigation remplace cet
 * écran par Synchro terminée.
 */
@Composable
fun EnCoursScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    val runs by vm.repository.runs.collectAsStateWithLifecycle()
    val run = runs[jobId]
    PlaceholderScreen(
        title = stringResource(R.string.screen_en_cours),
        details = run?.let { "${it.percent} % · ${it.doneFiles} / ${it.totalFiles}" + if (it.paused) " · pause" else "" },
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { nav.back() },
            PlaceholderLink(stringResource(R.string.a11y_home)) { nav.home() },
            PlaceholderLink("⏯") { if (run?.paused == true) vm.repository.resumeSync(jobId) else vm.repository.pauseSync(jobId) },
            PlaceholderLink(stringResource(R.string.screen_historique)) { nav.open(Screen.Historique) },
        ),
    )
}
