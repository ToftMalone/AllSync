package com.allsync.notify

import android.app.Notification
import android.content.Context
import com.allsync.R
import com.allsync.data.AppSettings
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.RunEntity
import com.allsync.data.db.enumOr
import com.allsync.data.db.runFailureOf
import com.allsync.data.db.toHistoryEntry
import com.allsync.data.model.NotifyWhen
import com.allsync.data.model.RunFailure
import com.allsync.exec.SyncNotifier
import com.allsync.sync.RunState
import com.allsync.sync.SyncOutcome
import com.allsync.util.formatCount
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/** Ce que la fin d'une exécution doit montrer : rien, le canal des résultats ou celui des conflits et erreurs. */
enum class EndNotice { None, Result, Issue }

/**
 * Règle de « Notifier à la fin » (docs/spec/etape2.md §6.2), en fonction pure :
 * - arrêtée par l'utilisateur ou interrompue (reprise prévue) : rien ;
 * - réussie : seulement si le job dit « À chaque synchro » ;
 * - conflits, erreurs, échec : si le job ne dit pas « Jamais » et que Réglages › « Conflits et erreurs » est actif.
 */
fun endNotice(state: RunState, notify: NotifyWhen, notifyIssues: Boolean): EndNotice = when (state) {
    RunState.Success -> if (notify == NotifyWhen.Always) EndNotice.Result else EndNotice.None
    RunState.Partial, RunState.Conflicts, RunState.Failed ->
        if (notify != NotifyWhen.Never && notifyIssues) EndNotice.Issue else EndNotice.None
    RunState.Running, RunState.Paused, RunState.Interrupted, RunState.Cancelled -> EndNotice.None
}

/** Notifications de fin de synchro, selon le job et les réglages. */
class AndroidSyncNotifier(
    private val context: Context,
    private val db: AllSyncDatabase,
    private val settings: Flow<AppSettings>,
) : SyncNotifier {
    override suspend fun onFinished(outcome: SyncOutcome) {
        val job = db.jobs().get(outcome.jobId) ?: return
        val notify = enumOr(job.notifyWhen, NotifyWhen.OnError)
        val notifyIssues = runCatching { settings.first().notifyIssues }.getOrDefault(true)
        val notice = endNotice(outcome.state, notify, notifyIssues)
        if (notice == EndNotice.None) return
        val run = db.runs().get(outcome.runId)
        SyncNotifications.ensureChannels(context)
        SyncNotifications.notify(
            context, SyncNotifications.resultId(outcome.jobId), build(job.name, outcome, run, notice),
        )
    }

    private fun build(jobName: String, outcome: SyncOutcome, run: RunEntity?, notice: EndNotice): Notification {
        val title = when (outcome.state) {
            RunState.Success -> context.getString(R.string.exec_done_success_title, jobName)
            RunState.Partial -> context.getString(R.string.exec_done_partial_title, jobName)
            RunState.Conflicts -> context.getString(R.string.exec_done_conflicts_title, jobName)
            else -> context.getString(R.string.exec_done_failed_title, jobName)
        }
        val res = context.resources
        val text = when (outcome.state) {
            RunState.Failed -> failureText(
                outcome.failure ?: run?.let { runFailureOf(it.failureKind, it.failureStorageId, it.failureDetail) },
            )
            RunState.Conflicts -> {
                val n = run?.conflicts ?: 0
                res.getQuantityString(R.plurals.exec_done_conflicts, n, formatCount(n))
            }
            RunState.Partial -> {
                val n = run?.errors ?: 0
                res.getQuantityString(R.plurals.exec_done_errors, n, formatCount(n))
            }
            else -> {
                // Dans le sens de la synchro : « 3 fichiers envoyés », « 2 fichiers reçus », « 3 envoyés, 2 reçus ».
                val sent = run?.sent ?: 0
                val received = run?.received ?: 0
                // Une synchro qui n'a fait que supprimer le dit aussi : « 80 fichiers supprimés ».
                val removed = run?.toHistoryEntry()?.removed ?: 0
                val renamed = run?.renamed ?: 0
                val alone = listOf(sent, received, renamed, removed).count { it > 0 } == 1
                val parts = listOfNotNull(
                    sent.takeIf { it > 0 }?.let {
                        res.getQuantityString(if (alone) R.plurals.exec_done_sent else R.plurals.exec_done_sent_short, it, formatCount(it))
                    },
                    received.takeIf { it > 0 }?.let {
                        res.getQuantityString(if (alone) R.plurals.exec_done_received else R.plurals.exec_done_received_short, it, formatCount(it))
                    },
                    renamed.takeIf { it > 0 }?.let {
                        res.getQuantityString(if (alone) R.plurals.exec_done_renamed else R.plurals.exec_done_renamed_short, it, formatCount(it))
                    },
                    removed.takeIf { it > 0 }?.let {
                        res.getQuantityString(if (alone) R.plurals.exec_done_deleted else R.plurals.exec_done_deleted_short, it, formatCount(it))
                    },
                )
                if (parts.isEmpty()) context.getString(R.string.exec_done_nothing)
                else parts.reduce { a, b -> context.getString(R.string.exec_done_sent_received, a, b) }
            }
        }
        val channel = if (notice == EndNotice.Issue) SyncNotifications.CHANNEL_ISSUES else SyncNotifications.CHANNEL_RESULTS
        return Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_stat_sync)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setCategory(if (notice == EndNotice.Issue) Notification.CATEGORY_ERROR else Notification.CATEGORY_STATUS)
            .setContentIntent(SyncNotifications.openResultIntent(context, outcome.jobId, outcome.runId))
            .build()
    }

    private fun failureText(failure: RunFailure?): String = when (failure) {
        is RunFailure.StorageUnreachable -> context.getString(R.string.exec_fail_unreachable)
        is RunFailure.AuthRejected -> context.getString(R.string.exec_fail_auth)
        is RunFailure.IdentityChanged -> context.getString(R.string.exec_fail_identity)
        is RunFailure.IdentityUnknown -> context.getString(R.string.exec_fail_identity_unknown)
        is RunFailure.CertificateMismatch -> context.getString(R.string.exec_fail_certificate)
        // Le chemin relatif du job seulement (jamais d'hôte ni d'identifiant).
        is RunFailure.FolderMissing -> context.getString(R.string.exec_fail_folder, failure.path)
        is RunFailure.FolderEmptied -> context.getString(R.string.exec_fail_folder_emptied, failure.path)
        is RunFailure.NoSpace -> context.getString(R.string.exec_fail_space)
        RunFailure.AllFilesAccessMissing -> context.getString(R.string.exec_fail_all_files)
        RunFailure.LocalNetworkDenied -> context.getString(R.string.exec_fail_local_network)
        RunFailure.Interrupted -> context.getString(R.string.exec_fail_interrupted)
        is RunFailure.Unexpected -> context.getString(
            when {
                failure.message == RunFailure.JOB_INVALID -> R.string.exec_fail_job_invalid
                failure.message == RunFailure.ENCRYPTION_PASSWORD_MISSING -> R.string.exec_fail_encryption_password
                failure.message == RunFailure.ENCRYPTED_FOLDER_UNREADABLE -> R.string.exec_fail_encrypted_folder
                failure.message == RunFailure.FOLDER_ENCRYPTED -> R.string.exec_fail_folder_encrypted
                failure.guard is RunFailure.Guard.MassDeletion -> R.string.exec_fail_deletions
                failure.guard is RunFailure.Guard.NestedFolders -> R.string.dash_failure_nested
                else -> R.string.exec_fail_other
            },
        )
        null -> context.getString(R.string.exec_fail_other)
    }
}
