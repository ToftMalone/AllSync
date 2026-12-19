package com.allsync.ui.screens.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Prêt (maquette `Pret.dc.html`) : [storageId] = stockage ajouté juste avant, null après « Passer ».
 * Idée ou « Créer un job vide » → Nouveau job (étape 1) ; « Aller à l’accueil » → Accueil.
 */
@Composable
fun PretScreen(storageId: Long?, vm: MainViewModel, flow: OnboardingFlow) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_pret),
        details = storageId?.let { "storageId = $it" },
        links = listOf(
            PlaceholderLink(stringResource(R.string.new_job)) {
                vm.startDraft()
                flow.finish(Screen.Nouveau1())
            },
            PlaceholderLink(stringResource(R.string.screen_accueil)) { flow.finish() },
        ),
    )
}
