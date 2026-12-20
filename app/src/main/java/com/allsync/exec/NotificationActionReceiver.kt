package com.allsync.exec

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.allsync.AllSyncApplication
import com.allsync.di.AppContainer

/** Le conteneur de l'app depuis un service, un worker ou un récepteur (docs/spec/etape2.md §2.2). */
internal val Context.appContainer: AppContainer
    get() = (applicationContext as AllSyncApplication).container

/** La portée de l'application, pour un travail qui doit survivre à un service ou un récepteur. */
internal val Context.appScope: kotlinx.coroutines.CoroutineScope
    get() = (applicationContext as AllSyncApplication).appScope

/** Actions « Pause », « Reprendre » et « Arrêter » de la notification de progression. */
class NotificationActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val jobId = intent.getLongExtra(EXTRA_JOB_ID, -1L).takeIf { it >= 0 } ?: return
        val launcher = context.appContainer.launcher
        when (intent.action) {
            ACTION_PAUSE -> launcher.pause(jobId)
            ACTION_RESUME -> launcher.resume(jobId)
            ACTION_STOP -> launcher.stop(jobId)
        }
    }

    companion object {
        const val ACTION_PAUSE = "com.allsync.action.PAUSE_SYNC"
        const val ACTION_RESUME = "com.allsync.action.RESUME_SYNC"
        const val ACTION_STOP = "com.allsync.action.STOP_SYNC"
        private const val EXTRA_JOB_ID = "com.allsync.extra.JOB_ID"

        fun intent(context: Context, action: String, jobId: Long): PendingIntent {
            val i = Intent(context, NotificationActionReceiver::class.java)
                .setAction(action)
                .setPackage(context.packageName)
                .putExtra(EXTRA_JOB_ID, jobId)
            val code = (action.hashCode() * 31 + jobId.hashCode())
            return PendingIntent.getBroadcast(context, code, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
    }
}
