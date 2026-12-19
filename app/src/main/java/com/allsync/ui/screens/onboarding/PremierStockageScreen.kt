package com.allsync.ui.screens.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.StorageType
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Premier stockage (maquette `PremierStockage.dc.html`) : un appareil trouvé ou une tuile de type → Ajouter un
 * stockage pré-rempli ; « Passer pour l’instant » → Prêt.
 */
@Composable
fun PremierStockageScreen(vm: MainViewModel, flow: OnboardingFlow) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_premier_stockage),
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { flow.back() },
            PlaceholderLink(stringResource(R.string.screen_ajout_stockage)) { flow.addStorage(StorageType.SMB, "192.168.1.20") },
            PlaceholderLink(stringResource(R.string.placeholder_skip)) { flow.skipStorage() },
        ),
    )
}
