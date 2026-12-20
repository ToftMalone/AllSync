package com.allsync.exec

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiInfo
import android.os.PowerManager
import android.provider.Settings
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** Optimisation de batterie (Réglages, Autorisations, conseil de l'alerte « synchro manquée »). */
object BatteryOptimization {
    /** Vrai si l'app est exemptée : les synchros planifiées ne sont pas retardées par le mode Doze. */
    fun isIgnoring(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(context.packageName) == true

    /** Dialogue système « Autoriser AllSync à s'exécuter en arrière-plan ? » (REQUEST_IGNORE_BATTERY_OPTIMIZATIONS). */
    @SuppressLint("BatteryLife")
    fun requestIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${context.packageName}"))

    /** Liste système des exemptions (pour revenir en arrière). */
    fun settingsIntent(): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}

/** État du réseau, pour les messages de l'interface et la découverte. */
object NetworkStatus {
    data class State(val connected: Boolean, val unmetered: Boolean, val wifi: Boolean, val ethernet: Boolean)

    fun current(context: Context): State {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        val caps = cm?.getNetworkCapabilities(cm.activeNetwork) ?: return State(false, false, false, false)
        return State(
            connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
            unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED),
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
            ethernet = caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET),
        )
    }

    /**
     * Nom du Wi-Fi actuel, seulement si l'utilisateur a activé l'option qui en a besoin ([optedIn]) **et** accordé la
     * position précise ; sinon null, sans jamais rien demander. (L'option « seulement sur mon Wi-Fi » n'existe pas
     * encore dans Nouveau job : rien ne l'appelle à l'étape 2.)
     */
    suspend fun wifiSsid(context: Context, optedIn: Boolean): String? {
        if (!optedIn) return null
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return null
        }
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        // Depuis Android 12, le nom n'est donné qu'à un rappel qui le demande (FLAG_INCLUDE_LOCATION_INFO).
        return withTimeoutOrNull(2_000) {
            suspendCancellableCoroutine { cont ->
                val callback = object : ConnectivityManager.NetworkCallback(ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO) {
                    override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                        val ssid = (caps.transportInfo as? WifiInfo)?.let { cleanSsid(it.ssid) }
                        runCatching { cm.unregisterNetworkCallback(this) }
                        if (cont.isActive) cont.resume(ssid)
                    }
                }
                cm.registerDefaultNetworkCallback(callback)
                cont.invokeOnCancellation { runCatching { cm.unregisterNetworkCallback(callback) } }
            }
        }
    }

    /** « "Maison" » → « Maison » ; « <unknown ssid> » (position refusée) → null. */
    fun cleanSsid(raw: String?): String? {
        val s = raw?.trim() ?: return null
        if (s.isEmpty() || s == WifiUnknownSsid) return null
        return if (s.length >= 2 && s.startsWith('"') && s.endsWith('"')) s.substring(1, s.length - 1) else s
    }

    private const val WifiUnknownSsid = "<unknown ssid>"
}
