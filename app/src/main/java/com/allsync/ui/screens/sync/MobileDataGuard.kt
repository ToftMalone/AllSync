package com.allsync.ui.screens.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.work.NetworkType
import com.allsync.R
import com.allsync.data.AppSettings
import com.allsync.data.model.Job
import com.allsync.data.model.StorageType
import com.allsync.exec.SyncConstraints
import com.allsync.ui.theme.AllSyncTheme

/** Le réseau en cours, quand il est facturé à l'usage. */
internal enum class MeteredNetwork { MobileData, Other }

/**
 * Le réseau que prendrait une synchro lancée maintenant, s'il est facturé à l'usage au sens des synchros automatiques
 * ([SyncConstraints]) ; null hors ligne ou sur un réseau libre. Un VPN sans données mobiles dessous n'est pas signalé :
 * Android le dit souvent facturé même sur le Wi-Fi de la maison.
 */
internal fun Context.meteredNetwork(): MeteredNetwork? {
    val caps = runCatching {
        getSystemService(ConnectivityManager::class.java).let { it.getNetworkCapabilities(it.activeNetwork) }
    }.getOrNull() ?: return null
    if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) return null
    val fixed = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    return when {
        !fixed && caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> MeteredNetwork.MobileData
        caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> null
        else -> MeteredNetwork.Other
    }
}

/** « Wi-Fi uniquement » du job ou Réglages › Données mobiles : ses synchros automatiques attendraient un réseau libre. */
internal fun Job.waitsForFreeNetwork(settings: AppSettings): Boolean =
    // Le dossier distant n'est jamais sur le téléphone (un job qui l'aurait est à recréer, donc impossible à lancer).
    SyncConstraints.of(this, null, StorageType.PHONE, settings).network == NetworkType.UNMETERED

/**
 * Le passage obligé d'une synchro lancée à la main : renvoie l'action du bouton, qui lance [onStart], après avoir demandé
 * une fois si l'un des [jobs] est prévu pour le Wi-Fi alors que le téléphone est en données mobiles (ou sur un Wi-Fi
 * facturé à l'usage). « Annuler » ne lance rien. La question survit à une rotation ; elle se ferme si [about], ce que
 * l'écran montre et que l'utilisateur confirme, change dessous.
 */
@Composable
internal fun rememberManualStart(jobs: List<Job>, about: Any? = null, onStart: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val settings = AllSyncTheme.settings
    var asked by rememberSaveable(about) { mutableStateOf<MeteredNetwork?>(null) }
    asked?.let { network ->
        val mobile = network == MeteredNetwork.MobileData
        ConfirmDialog(
            title = stringResource(if (mobile) R.string.sync_mobile_title else R.string.sync_metered_title),
            text = if (jobs.size > 1) {
                // Seulement celles que le Wi-Fi attend : les autres ont le droit aux données mobiles.
                pluralStringResource(
                    if (mobile) R.plurals.sync_mobile_text_all else R.plurals.sync_metered_text_all,
                    jobs.count { it.waitsForFreeNetwork(settings) },
                )
            } else {
                stringResource(if (mobile) R.string.sync_mobile_text else R.string.sync_metered_text)
            },
            confirm = stringResource(R.string.action_sync),
            onConfirm = onStart,
            onDismiss = { asked = null },
        )
    }
    return {
        val network = if (jobs.any { it.waitsForFreeNetwork(settings) }) context.meteredNetwork() else null
        if (network == null) onStart() else asked = network
    }
}
