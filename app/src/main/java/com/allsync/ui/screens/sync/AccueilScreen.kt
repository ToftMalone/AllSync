package com.allsync.ui.screens.sync

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.JobStatus
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Accueil, onglet Jobs (maquette `Accueil.dc.html`) : `tune` → Réglages ; hero → Synchro en cours ; JobCard → Synchro
 * en cours (en cours), Analyse (conflits) ou Détail du job (sinon). Le FAB et le dock sont dessinés par MainShell.
 */
@Composable
fun AccueilScreen(vm: MainViewModel, nav: Navigator) {
    val jobs by vm.repository.jobs.collectAsStateWithLifecycle()
    PlaceholderScreen(
        title = stringResource(R.string.app_name),
        links = listOf(PlaceholderLink(stringResource(R.string.screen_reglages)) { nav.open(Screen.Reglages) }) +
            jobs.map { job ->
                PlaceholderLink(job.name) {
                    nav.open(
                        when (job.status) {
                            JobStatus.Running -> Screen.EnCours(job.id)
                            JobStatus.Conflicts -> Screen.Analyse(job.id)
                            else -> Screen.Job(job.id)
                        },
                    )
                }
            },
    )
}
