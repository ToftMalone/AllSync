package com.allsync.util

import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.allsync.exec.localNetworkRequest

/** Un réseau connecté suffit à une synchro demandée à la main ([localNetworkRequest]) ; suivi en direct, vrai dans le doute. */
@Composable
fun rememberOnline(): State<Boolean> {
    val context = LocalContext.current
    var networks by remember { mutableStateOf<Set<Network>?>(null) }
    DisposableEffect(context) {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { networks = networks.orEmpty() + network }
            override fun onLost(network: Network) { networks = networks.orEmpty() - network }
        }
        // Android annonce aussitôt les réseaux déjà connectés, et ne dit rien s'il n'y en a aucun.
        val registered = runCatching {
            manager.registerNetworkCallback(localNetworkRequest(unmetered = false), callback, Handler(Looper.getMainLooper()))
        }.isSuccess
        if (registered) networks = emptySet()
        onDispose { if (registered) manager.unregisterNetworkCallback(callback) }
    }
    return remember { derivedStateOf { networks?.isNotEmpty() ?: true } }
}
