package com.allsync.exec

import android.app.Notification
import android.content.Context
import com.allsync.notify.SyncNotifications
import com.allsync.sync.SyncProgress
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * La notification de progression d'une synchro, commune à tous les exécutants : au plus une mise à jour par seconde, et
 * tout de suite à chaque pause / reprise (pendant une pause, le moteur n'émet plus rien).
 *
 * @property visible faux tant que la synchro de cet exécutant n'a pas commencé.
 * @property foreground faux tant que l'exécutant n'est pas au premier plan : si le processus meurt, Android ne retire pas
 *   la notification avec lui. Elle s'efface alors d'elle-même, faute de mise à jour.
 */
internal class ProgressRenderer(
    private val context: Context,
    private val registry: RunRegistry,
    private val jobId: Long,
    private val jobName: String,
    private val notificationId: Int,
    private val clock: () -> Long = System::currentTimeMillis,
    @Volatile var visible: Boolean = true,
    @Volatile var foreground: Boolean = true,
) {
    @Volatile private var last: SyncProgress? = null
    private var lastPostAt = 0L
    private var closed = false

    fun onProgress(p: SyncProgress) {
        last = p
        post(force = false)
    }

    /** L'état actuel, pour prendre le premier plan ; « Préparation… » avant le premier avancement. */
    fun current(): Notification = last?.let { SyncNotifications.progress(context, jobName, it, isPaused()) }
        ?: SyncNotifications.preparing(context, jobName, jobId)

    @Synchronized
    fun post(force: Boolean) {
        val p = last ?: return
        if (!visible || closed) return
        val now = clock()
        if (!force && now - lastPostAt < 1_000) return
        lastPostAt = now
        val timeout = if (foreground) null else ORPHAN_TIMEOUT_MS
        SyncNotifications.notify(context, notificationId, SyncNotifications.progress(context, jobName, p, isPaused(), timeout))
    }

    /** Plus rien n'est affiché ensuite, même par un avancement en retard. */
    @Synchronized
    fun close() {
        closed = true
    }

    /** Pause / Reprendre (depuis l'app ou la notification) : la notification change tout de suite. */
    fun watchPause(scope: CoroutineScope): Job =
        scope.launch { registry.pausedFlow(jobId).drop(1).collect { post(force = true) } }

    private fun isPaused() = registry.control(jobId)?.paused?.value ?: false

    private companion object {
        /** Plus que les 10 min laissées par Android à un travail qui n'est pas au premier plan. */
        const val ORPHAN_TIMEOUT_MS = 15 * 60_000L
    }
}
