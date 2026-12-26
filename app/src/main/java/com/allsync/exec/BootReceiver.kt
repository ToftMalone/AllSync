package com.allsync.exec

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import kotlinx.coroutines.launch

/**
 * Après un redémarrage ou une mise à jour de l'app : reprogramme les synchros automatiques et les reprises, par
 * WorkManager seulement (Android interdit de démarrer un service `dataSync` depuis BOOT_COMPLETED). Heure ou fuseau du
 * téléphone changés : les jobs à heure fixe suivent.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val clockChanged = intent.action == Intent.ACTION_TIME_CHANGED || intent.action == Intent.ACTION_TIMEZONE_CHANGED
        if (!clockChanged && intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        val pending = goAsync()
        val c = context.appContainer
        context.appScope.launch {
            try {
                if (clockChanged) {
                    c.scheduler.rearmDaily()
                    return@launch
                }
                c.scheduler.rescheduleAll()
                (c.scheduler as? WorkSyncScheduler)?.resumeUnfinished(c.registry::isRunning)
            } catch (e: Exception) {
                Log.w(SyncExecution.TAG, "Reprogrammation au démarrage", e)
            } finally {
                pending.finish()
            }
        }
    }
}
