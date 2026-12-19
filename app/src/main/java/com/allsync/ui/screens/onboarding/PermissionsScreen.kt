package com.allsync.ui.screens.onboarding

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/** Autorisations (maquette `Permissions.dc.html`) : « Continuer » → Premier stockage. */
@Composable
fun PermissionsScreen(vm: MainViewModel, flow: OnboardingFlow) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_permissions),
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { flow.back() },
            PlaceholderLink(stringResource(R.string.screen_premier_stockage)) { flow.next() },
        ),
    )
}
