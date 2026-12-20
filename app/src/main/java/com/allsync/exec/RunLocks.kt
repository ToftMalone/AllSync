package com.allsync.exec

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Verrous tenus pendant une synchro, quel que soit l'exécutant (job UIDT, service au premier plan, worker) :
 *
 * - un verrou de veille partiel (`PARTIAL_WAKE_LOCK`) : le processeur ne s'endort pas écran éteint. JobScheduler et
 *   WorkManager en tiennent déjà un pour leurs travaux, mais pas le service au premier plan (Android 12–13, UIDT refusé) ;
 * - deux verrous Wi-Fi, pour que la puce ne passe pas en économie d'énergie entre deux réponses du serveur (chaque
 *   aller-retour prendrait alors des dizaines de millisecondes) :
 *   `WIFI_MODE_FULL_LOW_LATENCY` n'agit que quand l'app est au premier plan, écran allumé ; `WIFI_MODE_FULL_HIGH_PERF`
 *   couvre le reste (écran éteint) là où le système le respecte encore (déprécié en API 34, sans garantie). Le système
 *   applique le plus fort des deux qui s'applique : les tenir ensemble ne coûte rien de plus.
 *
 * Partagés entre synchros simultanées (compteur) : pris à la première, rendus à la fin de la dernière. Délai de
 * sécurité : sans nouvelle de la synchro pendant [timeoutMs], tout est rendu quand même ; une synchro en cours le
 * repousse toutes les [refreshMs]. Un verrou refusé (permission, service absent) n'empêche jamais la synchro.
 */
internal class RunLocks(
    private val timeoutMs: Long = TIMEOUT_MS,
    private val refreshMs: Long = REFRESH_MS,
) {
    private val mutex = Any()
    private var holders = 0
    private var wake: PowerManager.WakeLock? = null
    private var wifi: List<WifiManager.WifiLock> = emptyList()
    private var context: Context? = null
    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private val expire = Runnable {
        synchronized(mutex) {
            Log.w(SyncExecution.TAG, "Verrous de synchro rendus après le délai de sécurité")
            releaseLocks()
        }
    }

    /** Exécute [block] en tenant les verrous ; ils sont rendus à la fin, même sur erreur ou annulation. */
    suspend fun <T> holding(context: Context, block: suspend () -> T): T {
        acquire(context)
        try {
            return coroutineScope {
                val refresher = launch {
                    while (true) {
                        delay(refreshMs)
                        refresh()
                    }
                }
                try {
                    block()
                } finally {
                    refresher.cancel()
                }
            }
        } finally {
            release()
        }
    }

    fun acquire(context: Context) = synchronized(mutex) {
        holders++
        this.context = context.applicationContext ?: context
        hold()
    }

    /** Repousse le délai de sécurité (et reprend les verrous s'il a expiré) tant qu'une synchro tourne. */
    fun refresh() = synchronized(mutex) {
        if (holders > 0) hold()
    }

    fun release() = synchronized(mutex) {
        if (holders == 0) return@synchronized
        holders--
        if (holders == 0) releaseLocks()
    }

    @get:VisibleForTesting
    val holderCount: Int get() = synchronized(mutex) { holders }

    @VisibleForTesting
    fun locksForTest(): Pair<PowerManager.WakeLock?, List<WifiManager.WifiLock>> = synchronized(mutex) { wake to wifi }

    private fun hold() {
        val ctx = context ?: return
        runCatching {
            val w = wake ?: ctx.getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, TAG)
                ?.apply { setReferenceCounted(false) }
                ?.also { wake = it }
            // Non compté : un nouvel appel repousse seulement l'échéance.
            w?.acquire(timeoutMs)
        }.onFailure { Log.w(SyncExecution.TAG, "Verrou de veille refusé", it) }
        runCatching {
            if (wifi.isEmpty()) {
                val wm = ctx.getSystemService(WifiManager::class.java)
                if (wm != null) wifi = WIFI_MODES.map { mode -> wm.createWifiLock(mode, TAG).apply { setReferenceCounted(false) } }
            }
            wifi.forEach { if (!it.isHeld) it.acquire() }
        }.onFailure { Log.w(SyncExecution.TAG, "Verrou Wi-Fi refusé", it) }
        handler.removeCallbacks(expire)
        handler.postDelayed(expire, timeoutMs)
    }

    private fun releaseLocks() {
        handler.removeCallbacks(expire)
        runCatching { wake?.takeIf { it.isHeld }?.release() }
            .onFailure { Log.w(SyncExecution.TAG, "Verrou de veille non rendu", it) }
        wifi.forEach { lock ->
            runCatching { if (lock.isHeld) lock.release() }
                .onFailure { Log.w(SyncExecution.TAG, "Verrou Wi-Fi non rendu", it) }
        }
    }

    companion object {
        private const val TAG = "AllSync:sync"

        /** Délai de sécurité, repoussé tant que la synchro tourne. */
        const val TIMEOUT_MS = 30 * 60_000L
        const val REFRESH_MS = 10 * 60_000L

        @Suppress("DEPRECATION")
        private val WIFI_MODES = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)

        /** Ceux de l'app, partagés par tous les exécutants. */
        val shared = RunLocks()
    }
}
