package com.allsync.ui.screens.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/** Bienvenue (maquette `Bienvenue.dc.html`) : « Commencer » → Autorisations. */
@Composable
fun BienvenueScreen(vm: MainViewModel, flow: OnboardingFlow) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_bienvenue),
        links = listOf(PlaceholderLink(stringResource(R.string.screen_permissions)) { flow.next() }),
    )
}
