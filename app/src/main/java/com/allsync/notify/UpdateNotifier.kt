package com.allsync.notify

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.allsync.MainActivity
import com.allsync.R
import com.allsync.update.UpdateInfo

/**
 * La notification « Version X disponible » du contrôle de mise à jour en arrière-plan : une seule fois par version
 * (même si le contrôle la retrouve toutes les 5 h), remplacée par la suivante, retirée quand l'app est à jour.
 * Toucher ouvre l'app sur la fenêtre de mise à jour. Aucun secret ni chemin dedans.
 */
object UpdateNotifier {
    /** Intent de l'activité : ouvrir la fenêtre de mise à jour. */
    const val ACTION_OPEN_UPDATE = "com.allsync.action.OPEN_UPDATE"
    const val NOTIFICATION_ID = 5_000_000

    private const val PREFS = "updates"
    private const val KEY_NOTIFIED = "notified_tag"

    /** Notifie [info] si cette version n'a pas déjà été annoncée ; vrai si une notification est partie. */
    fun notifyIfNew(context: Context, info: UpdateInfo): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_NOTIFIED, null) == info.tag) return false
        if (!SyncNotifications.canPost(context)) return false
        SyncNotifications.ensureChannels(context)
        SyncNotifications.notify(context, NOTIFICATION_ID, build(context, info))
        // Retenue seulement une fois partie : sans autorisation de notifier, la prochaine vérification réessaie.
        prefs.edit().putString(KEY_NOTIFIED, info.tag).apply()
        return true
    }

    fun cancel(context: Context) = SyncNotifications.cancel(context, NOTIFICATION_ID)

    fun build(context: Context, info: UpdateInfo): Notification {
        val intent = Intent(context, MainActivity::class.java)
            .setAction(ACTION_OPEN_UPDATE)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return Notification.Builder(context, SyncNotifications.CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(context.getString(R.string.update_notif_title, info.version))
            .setContentText(context.getString(R.string.update_notif_text))
            .setCategory(Notification.CATEGORY_RECOMMENDATION)
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context, NOTIFICATION_ID, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
            .build()
    }
}
