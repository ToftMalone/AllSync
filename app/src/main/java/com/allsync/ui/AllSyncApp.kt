package com.allsync.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.ui.screens.onboarding.Onboarding
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.cs

/** Racine de l'interface : le thème, puis le parcours d'accueil ou l'app. */
@Composable
fun AllSyncApp(vm: MainViewModel) {
    // Rien tant que les réglages ne sont pas lus : l'accueil ne doit pas apparaître une image à tort.
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    AllSyncTheme(settings) {
        Box(Modifier.fillMaxSize().background(cs.surface)) {
            if (!settings.onboardingDone) Onboarding(vm) else MainShell(vm)
        }
    }
}
