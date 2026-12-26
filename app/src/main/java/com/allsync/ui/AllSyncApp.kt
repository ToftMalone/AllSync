package com.allsync.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.Toaster
import com.allsync.ui.screens.config.UpdateDialog
import com.allsync.ui.screens.onboarding.Onboarding
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.cs

/** Racine de l'interface : le thème, puis le parcours d'accueil ou l'app. */
@Composable
fun AllSyncApp(vm: MainViewModel) {
    // Rien tant que les réglages ne sont pas lus : l'accueil ne doit pas apparaître une image à tort.
    val settings = vm.settings.collectAsStateWithLifecycle().value ?: return
    // Un seul message court pour toute l'app ; chaque coquille le dessine au-dessus de ses barres du bas.
    val toaster = remember { Toaster() }
    val resources = LocalResources.current
    LaunchedEffect(vm, resources) { vm.messages.collect { toaster.show(resources.getString(it)) } }
    val activity = LocalActivity.current as? ComponentActivity
    LaunchedEffect(activity, settings.theme) { activity?.edgeToEdge(vm) }
    AllSyncTheme(settings) {
        CompositionLocalProvider(LocalToaster provides toaster) {
            Box(Modifier.fillMaxSize().background(cs.surface)) {
                if (!settings.onboardingDone) Onboarding(vm) else {
                    MainShell(vm)
                    UpdateDialog(vm)
                }
            }
        }
    }
}
