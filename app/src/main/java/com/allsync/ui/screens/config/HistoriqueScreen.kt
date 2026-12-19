package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.RunOutcome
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
    val history by vm.repository.history.collectAsStateWithLifecycle()
    val jobs by vm.repository.jobs.collectAsStateWithLifecycle()
    PlaceholderScreen(
        title = stringResource(R.string.screen_historique),
        links = history.map { entry ->
            val name = jobs.firstOrNull { it.id == entry.jobId }?.name.orEmpty()
            PlaceholderLink("$name · ${entry.at.toLocalTime()}") {
                nav.open(
                    when (entry.outcome) {
                        RunOutcome.Success -> Screen.Termine(entry.runId)
                        RunOutcome.Conflicts -> Screen.Analyse(entry.jobId)
                        RunOutcome.Failed -> Screen.Job(entry.jobId)
                    },
                )
            }
        },
    )
}
