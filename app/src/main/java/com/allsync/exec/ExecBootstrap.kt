package com.allsync.exec

import android.content.Context
import android.util.Log
import com.allsync.data.AppSettings
import com.allsync.notify.SyncNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Démarrage de l'arrière-plan, une fois par processus (docs/spec/etape2.md §6.3) : canaux de notification,
 * reprogrammation de tous les jobs, reprise des exécutions restées en cours et de la file « Tout lancer »
 * ([AndroidSyncLauncher.resumeLost]), puis reprogrammation à chaque changement de Réglages › Synchronisation en
 * arrière-plan ou Données mobiles.
 *
 * Lancé par `DefaultAppContainer` à la création du planificateur (donc dès que le dépôt ou un worker le demande).
 */
internal object ExecBootstrap {
    @Volatile private var started = false

    fun start(
        context: Context,
        scope: CoroutineScope,
        settings: Flow<AppSettings>,
        scheduler: WorkSyncScheduler,
        registry: RunRegistry,
        resumeLost: suspend () -> Unit = {},
    ) {
        synchronized(this) {
            if (started) return
            started = true
        }
        runCatching { SyncNotifications.ensureChannels(context) }
        // Processus tué pendant une synchro : sa notification « en cours », sans personne derrière, resterait affichée.
        runCatching { SyncNotifications.clearStaleProgress(context, registry::isRunning) }
        // WorkManager absent (tests Robolectric sans initialisation) : pas de contrôle de mise à jour, rien d'autre à faire.
        runCatching { UpdateCheckWorker.schedule(context) }
        scope.launch {
            try {
                // Première valeur : démarrage de l'app ; suivantes : réglage changé.
                var first = true
                settings.map { it.backgroundSync to it.mobileData }.distinctUntilChanged().collect {
                    runCatching { scheduler.rescheduleAll() }.onFailure { e -> Log.w(SyncExecution.TAG, "Planification", e) }
                    if (first) {
                        first = false
                        runCatching { scheduler.resumeUnfinished(registry::isRunning) }
                        runCatching { resumeLost() }.onFailure { e -> Log.w(SyncExecution.TAG, "File « Tout lancer »", e) }
                    }
                }
            } catch (e: IllegalStateException) {
                // WorkManager absent (tests Robolectric sans initialisation) : rien à planifier.
                Log.w(SyncExecution.TAG, "WorkManager indisponible", e)
            }
        }
    }
}
