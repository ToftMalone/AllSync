package com.allsync.ui.components

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext

/** `Manifest.permission.ACCESS_LOCAL_NETWORK`, qui n'existe qu'à partir d'Android 17 (API 37). */
private const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
private const val LOCAL_NETWORK_SDK = 37

/** Vrai si Android demande l'autorisation « réseau local » et qu'elle n'est pas encore accordée. */
fun needsLocalNetworkPermission(context: Context): Boolean =
    Build.VERSION.SDK_INT >= LOCAL_NETWORK_SDK &&
        context.checkSelfPermission(LOCAL_NETWORK) != PackageManager.PERMISSION_GRANTED

/**
 * Avant une recherche d'appareils : demande l'autorisation « réseau local » (Android 17+) si elle manque, et renvoie
 * vrai une fois la réponse donnée (accordée ou non : refusée, la recherche ne trouve simplement rien).
 */
@Composable
fun rememberLocalNetworkReady(): Boolean {
    val context = LocalContext.current
    var ready by rememberSaveable { mutableStateOf(!needsLocalNetworkPermission(context)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ready = true }
    LaunchedEffect(Unit) { if (!ready) launcher.launch(LOCAL_NETWORK) }
    return ready
}
