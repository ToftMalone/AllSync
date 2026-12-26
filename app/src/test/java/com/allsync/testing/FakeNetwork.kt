package com.allsync.testing

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/** Met le téléphone sur un réseau porté par [transports] (`NetworkCapabilities.TRANSPORT_…`) ; aucun : hors ligne. */
fun Context.setActiveNetwork(vararg transports: Int, metered: Boolean = false) {
    val manager = getSystemService(ConnectivityManager::class.java)
    if (transports.isEmpty()) return shadowOf(manager).setDefaultNetworkActive(false).also { shadowOf(manager).setActiveNetworkInfo(null) }
    val caps = ShadowNetworkCapabilities.newInstance()
    transports.forEach { shadowOf(caps).addTransportType(it) }
    if (metered) shadowOf(caps).removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    else shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    shadowOf(manager).setNetworkCapabilities(checkNotNull(manager.activeNetwork), caps)
}
