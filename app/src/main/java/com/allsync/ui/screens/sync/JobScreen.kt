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
 * Détail du job [jobId] (maquette `Job.dc.html`) : lignes de réglages → Nouveau job 2/3 en modification
 * (`vm.editJob`) ; Dernière synchro → Synchro terminée ; Analyser → Analyse ; Synchroniser → Synchro en cours.
 */
@Composable
fun JobScreen(jobId: Long, vm: MainViewModel, nav: Navigator) {
    val jobs by vm.repository.jobs.collectAsStateWithLifecycle()
    val job = jobs.firstOrNull { it.id == jobId }
    PlaceholderScreen(
        title = job?.name ?: stringResource(R.string.screen_job),
        details = "jobId = $jobId",
        links = buildList {
            add(PlaceholderLink(stringResource(R.string.action_back)) { nav.back() })
            add(PlaceholderLink(stringResource(R.string.a11y_home)) { nav.home() })
            add(PlaceholderLink(stringResource(R.string.screen_nouveau_2)) { vm.editJob(jobId, step = 2) })
            add(PlaceholderLink(stringResource(R.string.screen_nouveau_3)) { vm.editJob(jobId, step = 3) })
            job?.lastRunId?.let { runId -> add(PlaceholderLink(stringResource(R.string.screen_termine)) { nav.open(Screen.Termine(runId)) }) }
            add(PlaceholderLink(stringResource(R.string.screen_analyse)) {
                vm.repository.analyze(jobId)
                nav.open(Screen.Analyse(jobId))
            })
            add(PlaceholderLink(stringResource(R.string.action_sync)) {
                vm.repository.startSync(jobId)
                nav.open(Screen.EnCours(jobId))
            })
        },
    )
}
