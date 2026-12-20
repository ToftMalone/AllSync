package com.allsync.exec

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.allsync.data.db.enumOr
import com.allsync.data.db.toModel
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.StorageType
import com.allsync.notify.SyncNotifications
import com.allsync.storage.StoragePaths
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

/**
 * Une synchro automatique (planifiée, « nouveau fichier », reprise, ou dernier recours du lanceur), exécutée par
 * WorkManager (docs/spec/etape2.md §6.3).
 *
 * - Passe au premier plan (`dataSync`) quand le plan dépasse ~50 Mo ou 200 fichiers, pour ne pas être coupée au bout
 *   de 10 min ; sinon elle reste discrète.
 * - Arrêtée par le système (contraintes perdues, quota) : le moteur passe en Interrupted et WorkManager relance.
 * - Échec passager (stockage injoignable) : nouvel essai avec un délai qui double depuis 5 min, 3 fois au plus.
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.appContainer
        val jobId = inputData.getLong(KEY_JOB_ID, -1L).takeIf { it >= 0 } ?: return Result.failure()
        val trigger = enumOr(inputData.getString(KEY_TRIGGER), RunTrigger.Scheduled)
        val scheduler = c.scheduler as? WorkSyncScheduler
        val entity = c.database.jobs().get(jobId) ?: return Result.success()
        val settings = runCatching { c.settings.settings.first() }.getOrNull()
        val background = trigger != RunTrigger.Manual
        if (background && (settings?.backgroundSync == false || !entity.enabled)) return Result.success()

        val slot = inputData.getInt(KEY_SLOT, 0)
        val newFile = if (trigger == RunTrigger.NewFile) runCatching { newFileConstraints(jobId) }.getOrNull() else null
        // L'autre créneau observe les médias pendant ce passage (sinon ceux ajoutés pendant la synchro seraient perdus).
        if (scheduler != null && newFile != null && slot != CATCH_UP_SLOT) {
            runCatching { scheduler.armOtherNewFileSlot(jobId, slot, newFile) }
        }

        try {
            if (trigger == RunTrigger.NewFile && !newFileConcernsJob(entity.localPath)) return Result.success()
            val launcher = c.launcher as? AndroidSyncLauncher
            // Processeur et Wi-Fi éveillés pendant la synchro (rendus à la fin, même sur arrêt ou erreur).
            val outcome = RunLocks.shared.holding(applicationContext) {
                runSync(c.runner, c.registry, launcher, jobId, trigger, entity.name)
            }
            if (outcome == null && c.registry.isRunning(jobId)) {
                // Le job tourne déjà (synchro manuelle, ou celle qu'on vient d'interrompre qui n'a pas encore rendu la
                // main) : une reprise ou un rattrapage réessaie plus tard au lieu de se perdre.
                if (trigger == RunTrigger.NewFile && slot != CATCH_UP_SLOT) {
                    if (scheduler != null && newFile != null) scheduler.enqueueNewFileCatchUp(jobId, newFile)
                } else if ((trigger == RunTrigger.Resume || trigger == RunTrigger.NewFile) && runAttemptCount < MAX_BUSY_RETRIES) {
                    return Result.retry()
                }
                return Result.success()
            }
            if (outcome != null && outcome.shouldRetry && trigger != RunTrigger.NewFile && runAttemptCount < MAX_RETRIES) {
                val delay = backoffMs(runAttemptCount)
                runCatching { c.database.runs().setRetryAt(outcome.runId, System.currentTimeMillis() + delay) }
                return Result.retry()
            }
            return Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(SyncExecution.TAG, "Synchro automatique du job $jobId", e)
            return Result.success()
        } finally {
            if (scheduler != null && trigger == RunTrigger.Scheduled) runCatching { scheduler.refreshNextRun(jobId) }
        }
    }

    private suspend fun runSync(
        runner: SyncRunner,
        registry: RunRegistry,
        launcher: AndroidSyncLauncher?,
        jobId: Long,
        trigger: RunTrigger,
        jobName: String,
    ): SyncOutcome? = coroutineScope {
        var foreground = false
        var lastPost = 0L
        val notificationId = SyncNotifications.progressId(jobId)
        SyncNotifications.ensureChannels(applicationContext)
        val work = async {
            runner.run(jobId, trigger, launcher?.takePlan(jobId)) { p: SyncProgress ->
                val big = p.totalBytes > FOREGROUND_BYTES || p.totalFiles > FOREGROUND_FILES
                val now = System.currentTimeMillis()
                val paused = registry.control(jobId)?.paused?.value ?: false
                if (big && !foreground) {
                    foreground = true
                    lastPost = now
                    val n = SyncNotifications.progress(applicationContext, jobName, p, paused)
                    // Refusé (Android 12+ en arrière-plan sans exemption) : la synchro continue sans premier plan.
                    runCatching {
                        setForegroundAsync(ForegroundInfo(notificationId, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
                    }
                } else if (foreground && now - lastPost >= 1_000) {
                    lastPost = now
                    SyncNotifications.notify(
                        applicationContext, notificationId,
                        SyncNotifications.progress(applicationContext, jobName, p, paused),
                    )
                }
            }
        }
        // « Arrêter » (app ou notification) annule seulement cette synchro, pas le travail WorkManager.
        launcher?.attach(jobId, work)
        try {
            work.await()
        } catch (e: CancellationException) {
            ensureActive()
            null
        } finally {
            launcher?.detach(jobId, work)
            launcher?.released(jobId)
        }
    }

    /** Contraintes du déclencheur « nouveau fichier » du job, null s'il ne doit plus être armé. */
    private suspend fun newFileConstraints(jobId: Long): SyncConstraints? {
        val c = applicationContext.appContainer
        val entity = c.database.jobs().get(jobId) ?: return null
        val job = entity.toModel()
        val settings = c.settings.settings.first()
        val source = c.database.storages().get(entity.localStorageId)?.type
        val destination = c.database.storages().get(entity.remoteStorageId)?.type
        if (!job.enabled || !job.isValid || !job.triggers.onNewFile || !job.method.sendsFromPhone || !settings.backgroundSync ||
            source != StorageType.PHONE.name
        ) {
            return null
        }
        return SyncConstraints.of(
            job, StorageType.PHONE, destination?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }, settings,
        )
    }

    /**
     * Vrai si un des médias qui ont déclenché le travail est sous le dossier local du job. Sans détail (trop de
     * changements d'un coup) ou si le MediaStore ne répond pas, on synchronise quand même (choix prudent).
     */
    private fun newFileConcernsJob(sourcePath: String): Boolean {
        val uris = triggeredContentUris
        if (uris.isEmpty()) return true
        val root = StoragePaths.normalize(sourcePath)
        for (uri in uris.take(MAX_URIS_CHECKED)) {
            val rel = relativePathOf(uri) ?: return true
            if (isUnder(rel, root)) return true
        }
        return uris.size > MAX_URIS_CHECKED
    }

    private fun relativePathOf(uri: Uri): String? = runCatching {
        applicationContext.contentResolver.query(
            uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else ""
        }
    }.getOrNull()

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_TRIGGER = "trigger"
        const val KEY_SLOT = "slot"
        const val MAX_RETRIES = 3

        /** Créneau d'une synchro de rattrapage « nouveau fichier » (sans déclencheur de contenu). */
        const val CATCH_UP_SLOT = -1

        /** Nouveaux essais d'une reprise (ou d'un rattrapage) qui trouve le job encore en cours. */
        private const val MAX_BUSY_RETRIES = 10
        private const val MAX_URIS_CHECKED = 50
        private const val FOREGROUND_BYTES = 50_000_000L
        private const val FOREGROUND_FILES = 200

        fun input(jobId: Long, trigger: RunTrigger, slot: Int = 0): Data =
            Data.Builder().putLong(KEY_JOB_ID, jobId).putString(KEY_TRIGGER, trigger.name).putInt(KEY_SLOT, slot).build()

        /** Délai du nouvel essai n° [attempt] (0 = premier) : 5 min, 10, 20…, plafonné à 5 h comme WorkManager. */
        fun backoffMs(attempt: Int): Long =
            (WorkSyncScheduler.BACKOFF_MINUTES * 60_000L shl attempt.coerceIn(0, 10)).coerceAtMost(5 * 3_600_000L)

        /**
         * Vrai si [relativePath] du MediaStore (« DCIM/Camera/ », vide pour la racine) est dans le dossier [root] du
         * job (chemin du téléphone normalisé, « /DCIM »). Un média supprimé (chemin vide) compte : la racine.
         */
        fun isUnder(relativePath: String, root: String): Boolean {
            val media = "/" + relativePath.trim('/')
            val r = root.trimEnd('/').ifEmpty { "/" }
            if (r == "/") return true
            return media.equals(r, ignoreCase = true) || media.startsWith("$r/", ignoreCase = true) ||
                relativePath.isEmpty()
        }
    }
}
