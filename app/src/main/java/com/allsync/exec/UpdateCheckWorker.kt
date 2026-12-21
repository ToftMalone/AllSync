package com.allsync.exec

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.allsync.notify.UpdateNotifier
import com.allsync.update.AppUpdater
import com.allsync.update.UpdateState
import java.util.concurrent.TimeUnit

/**
 * Contrôle de mise à jour en arrière-plan, toutes les 5 h (réseau requis) : s'il y a une release GitHub plus récente
 * que la version installée, une notification « Version X disponible » le dit, une seule fois par version. Hors ligne ou
 * GitHub injoignable : rien, le contrôle suivant réessaie.
 */
class UpdateCheckWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        checkAndNotify(applicationContext, applicationContext.appContainer.updater)
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "update-check"
        const val EVERY_HOURS = 5L

        /** Programme le contrôle (une seule fois : un second appel garde le premier, l'horaire n'est pas repoussé). */
        fun schedule(context: Context) {
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_NAME, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<UpdateCheckWorker>(EVERY_HOURS, TimeUnit.HOURS)
                    // Pas de contrôle à la minute où l'app s'ouvre : elle vient de chercher elle-même.
                    .setInitialDelay(EVERY_HOURS, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build(),
            )
        }

        /** Cherche une release plus récente et la notifie ; sans release, retire une ancienne notification. */
        suspend fun checkAndNotify(context: Context, updater: AppUpdater) {
            runCatching { updater.check() }
            updater.forgetFailedCheck()
            when (val s = updater.state.value) {
                is UpdateState.Available -> UpdateNotifier.notifyIfNew(context, s.info)
                is UpdateState.UpToDate -> UpdateNotifier.cancel(context)
                else -> Unit
            }
        }
    }
}
