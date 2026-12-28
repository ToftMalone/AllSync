package com.allsync.exec

import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import androidx.work.CoroutineWorker
import androidx.work.Data
import androidx.annotation.VisibleForTesting
import androidx.work.ForegroundInfo
import androidx.work.WorkInfo
import androidx.work.WorkerParameters
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.enumOr
import com.allsync.data.db.runState
import com.allsync.data.db.toModel
import com.allsync.data.model.Job
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.SyncMethod
import com.allsync.notify.SyncNotifications
import com.allsync.storage.StoragePaths
import com.allsync.sync.RunState
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncProgress
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Une synchro automatique (planifiée, « nouveau fichier », reprise, stockage corrigé, ou dernier recours du lanceur), exécutée par
 * WorkManager (docs/spec/etape2.md §6.3).
 *
 * - Passe au premier plan (`dataSync`) quand le plan dépasse ~50 Mo ou 200 fichiers, ou au bout de 2 min (parcours ou
 *   comparaison longs), pour ne pas être coupée au bout de 10 min.
 * - La notification de progression est là dès que la synchro commence, premier plan ou pas (même refusé par Android).
 * - Arrêtée par le système (contraintes perdues, quota) : le moteur passe en Interrupted et WorkManager relance. Un
 *   passage « nouveau fichier » relancé attendrait un nouveau média : une reprise, sans déclencheur, le remplace.
 * - Échec passager (stockage injoignable) : nouvel essai avec un délai qui double depuis 5 min, 3 fois au plus (pour
 *   « nouveau fichier », par un travail à part, lui aussi sans déclencheur : [RETRY_SLOT]).
 */
class SyncWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val c = applicationContext.appContainer
        val jobId = inputData.getLong(KEY_JOB_ID, -1L).takeIf { it >= 0 } ?: return Result.failure()
        val trigger = enumOr(inputData.getString(KEY_TRIGGER), RunTrigger.Scheduled)
        val scheduler = c.scheduler as? WorkSyncScheduler
        val entity = c.database.jobs().get(jobId) ?: return Result.success()
        val settings = runCatching { c.settings.settings.first() }.getOrNull()
        val fresh = inputData.getBoolean(KEY_FRESH, false)
        // Reprise d'une synchro que l'utilisateur a lancée lui-même : réglage coupé ou job en pause compris, si elle est récente.
        val manual = trigger == RunTrigger.Manual || trigger == RunTrigger.Resume && (
            inputData.getBoolean(KEY_MANUAL, false) ||
                !fresh && c.database.runs().unfinishedForJob(jobId)?.trigger == RunTrigger.Manual.name
            )
        val background = !manual
        if (background && (settings?.backgroundSync == false || !entity.enabled)) return Result.success()
        // Le travail a pu attendre le réseau des jours, ou avoir été planifié par une version sans cette limite.
        // En pause, l'exécution interrompue attend « Reprendre », même au-delà de 24 h : elle n'est pas fermée ici.
        if (manual && trigger == RunTrigger.Resume && c.registry.isPaused(jobId)) return Result.success()
        if (manual && trigger == RunTrigger.Resume && (settings?.backgroundSync == false || !entity.enabled) &&
            !c.registry.isRunning(jobId)
        ) {
            val now = System.currentTimeMillis()
            val interrupted = !fresh && c.database.runs().unfinishedForJob(jobId) != null
            val recent =
                if (interrupted) ManualResume.closeStale(c.database, jobId, now)
                else ManualResume.isRecent(inputData.getLong(KEY_AT, 0), now)
            if (!recent) return Result.success()
        }

        val slot = inputData.getInt(KEY_SLOT, 0)
        val newFile = if (trigger == RunTrigger.NewFile) runCatching { scheduler?.newFileConstraintsOf(jobId) }.getOrNull() else null
        // L'autre créneau observe les médias pendant ce passage (sinon ceux ajoutés pendant la synchro seraient perdus).
        if (scheduler != null && newFile != null && slot >= 0) {
            runCatching { scheduler.armOtherNewFileSlot(jobId, slot, newFile) }
        }

        // Une reprise n'a plus d'objet si la synchro interrompue a été finie, ou arrêtée par l'utilisateur, entre-temps.
        if (trigger == RunTrigger.Resume && !fresh && !c.registry.isRunning(jobId) &&
            !hasSomethingToResume(c.database, jobId, entity.lastRunId)
        ) {
            return Result.success()
        }

        // Stockage corrigé pendant que le job attendait le Wi-Fi ou la charge : une autre synchro a pu réussir depuis.
        if (trigger == RunTrigger.Retry && entity.lastRunId?.let { c.database.runs().get(it) }?.runState() != RunState.Failed) {
            return Result.success()
        }

        // À heure fixe, coupée par le système puis finie par une reprise : une seule synchro par passage.
        if (trigger == RunTrigger.Scheduled && entity.dailyAt != null && !c.registry.isRunning(jobId) &&
            alreadyDone(
                c.database, entity.lastRunId,
                // Le travail a pu attendre la charge ou le Wi-Fi jusqu'au passage suivant, confié à lui aussi.
                slotAt = maxOf(inputData.getLong(KEY_AT, 0), scheduler?.lastDailySlot(jobId) ?: 0),
            )
        ) {
            runCatching { scheduler?.refreshNextRun(jobId) }
            return Result.success()
        }

        try {
            // Mise en pause par l'utilisateur, puis arrêtée par le système : elle attend « Reprendre » ou « Arrêter ».
            if (c.registry.isPaused(jobId) && !c.registry.isRunning(jobId)) return Result.success()
            if (trigger == RunTrigger.NewFile && !newFileConcernsJob(entity.toModel())) return Result.success()
            val launcher = c.launcher as? AndroidSyncLauncher
            // Processeur et Wi-Fi éveillés pendant la synchro (rendus à la fin, même sur arrêt ou erreur).
            val outcome = RunLocks.shared.holding(applicationContext, c.registry.pausedFlow(jobId)) {
                // Jamais commencée : c'est toujours une synchro manuelle, et elle le reste si elle est interrompue à son tour.
                runSync(c.runner, c.registry, launcher, jobId, if (fresh && manual) RunTrigger.Manual else trigger, entity.name)
            }
            if (outcome == null && c.registry.isRunning(jobId)) {
                // Le job tourne déjà (synchro manuelle, ou celle qu'on vient d'interrompre qui n'a pas encore rendu la
                // main) : une reprise, un rattrapage ou la synchro du jour réessaie plus tard au lieu de se perdre.
                if (trigger == RunTrigger.NewFile && slot >= 0) {
                    newFileConstraintsNow(scheduler, jobId)?.let { scheduler?.enqueueNewFileCatchUp(jobId, it) }
                } else if ((trigger == RunTrigger.Resume || trigger == RunTrigger.NewFile || entity.dailyAt != null) &&
                    runAttemptCount < MAX_BUSY_RETRIES
                ) {
                    return Result.retry()
                }
                return Result.success()
            }
            if (outcome != null && outcome.shouldRetry && trigger == RunTrigger.NewFile && slot != RETRY_SLOT) {
                newFileConstraintsNow(scheduler, jobId)?.let {
                    runCatching { c.database.runs().setRetryAt(outcome.runId, System.currentTimeMillis() + backoffMs(0)) }
                    scheduler?.enqueueNewFileRetry(jobId, it)
                }
                return Result.success()
            }
            if (outcome != null && outcome.shouldRetry && runAttemptCount < MAX_RETRIES) {
                val delay = backoffMs(runAttemptCount)
                runCatching { c.database.runs().setRetryAt(outcome.runId, System.currentTimeMillis() + delay) }
                return Result.retry()
            }
            return Result.success()
        } catch (e: CancellationException) {
            // Coupée par le système (pas par l'app : job modifié ou désactivé) : le même travail attendrait un nouveau média.
            if (trigger == RunTrigger.NewFile && slot >= 0 && scheduler != null && isStopped &&
                stopReason != WorkInfo.STOP_REASON_CANCELLED_BY_APP
            ) {
                applicationContext.appScope.launch { runCatching { scheduler.enqueueResume(jobId) } }
            }
            throw e
        } catch (e: Exception) {
            Log.w(SyncExecution.TAG, "Synchro automatique du job $jobId", e)
            return Result.success()
        } finally {
            if (scheduler != null && trigger == RunTrigger.Scheduled) runCatching { scheduler.refreshNextRun(jobId) }
        }
    }

    /**
     * Les contraintes « nouveau fichier » relues à la fin du passage : « Wi-Fi uniquement » activé pendant qu'il tournait
     * vaut pour la synchro qui le suit. Null si le déclencheur n'est plus voulu.
     */
    private suspend fun newFileConstraintsNow(scheduler: WorkSyncScheduler?, jobId: Long): SyncConstraints? =
        runCatching { scheduler?.newFileConstraintsOf(jobId) }.getOrNull()

    /** Une exécution interrompue, ou l'échec passager d'une reprise dont c'est le nouvel essai. */
    private suspend fun hasSomethingToResume(db: AllSyncDatabase, jobId: Long, lastRunId: Long?): Boolean {
        if (db.runs().unfinishedForJob(jobId) != null) return true
        val last = lastRunId?.let { db.runs().get(it) } ?: return false
        return runAttemptCount > 0 && last.runState() == RunState.Failed && last.retryAt != null
    }

    /** La dernière exécution finie est-elle déjà celle du passage prévu à [slotAt] ? Une synchro manuelle ne le remplace pas. */
    private suspend fun alreadyDone(db: AllSyncDatabase, lastRunId: Long?, slotAt: Long): Boolean {
        val last = lastRunId?.let { db.runs().get(it) } ?: return false
        return last.startedAt >= slotAt && last.runState() != RunState.Failed && last.endedAt != null &&
            (last.trigger == RunTrigger.Scheduled.name || last.trigger == RunTrigger.Resume.name)
    }

    private suspend fun runSync(
        runner: SyncRunner,
        registry: RunRegistry,
        launcher: AndroidSyncLauncher?,
        jobId: Long,
        trigger: RunTrigger,
        jobName: String,
    ): SyncOutcome? = supervisorScope {
        val notificationId = SyncNotifications.progressId(jobId)
        SyncNotifications.ensureChannels(applicationContext)
        // Affichée au premier avancement seulement : le job tourne peut-être déjà ailleurs, avec le même identifiant.
        val renderer = ProgressRenderer(applicationContext, registry, jobId, jobName, notificationId, visible = false, foreground = false)
        val big = CompletableDeferred<Unit>()
        val promoter = launch {
            // Un parcours ou une comparaison d'empreintes n'annonce pas son volume : au bout d'un moment, on n'attend plus.
            withTimeoutOrNull(foregroundAfterMs) { big.await() }
            try {
                setForeground(ForegroundInfo(notificationId, renderer.current(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC))
                renderer.visible = true
                renderer.foreground = true
                renderer.post(force = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Refusé (Android 12+ en arrière-plan sans exemption) : la synchro continue, notification ordinaire comprise.
                Log.i(SyncExecution.TAG, "Premier plan refusé à la synchro automatique du job $jobId", e)
            }
        }
        val pauseWatcher = renderer.watchPause(this)
        val work = async {
            runner.run(jobId, trigger, launcher?.takePlan(jobId)) { p: SyncProgress ->
                if (p.totalBytes > FOREGROUND_BYTES || p.totalFiles > FOREGROUND_FILES) big.complete(Unit)
                renderer.visible = true
                renderer.onProgress(p)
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
            promoter.cancel()
            pauseWatcher.cancel()
            renderer.close()
            // Seulement la nôtre : un autre exécutant du même job (job UIDT) emploie le même identifiant.
            if (renderer.visible) SyncNotifications.cancel(applicationContext, notificationId)
        }
    }

    /**
     * Vrai si un des médias qui ont déclenché le travail est sous le dossier local du job. Sans détail (trop de
     * changements d'un coup) ou si le MediaStore ne répond pas, on synchronise quand même (choix prudent).
     *
     * Un média supprimé n'a plus de dossier connu : il ne compte que si la méthode reporte les suppressions du téléphone.
     * Une photo encore en cours d'écriture paraît supprimée elle aussi ; elle redéclenche une fois finie, et l'autre
     * créneau, déjà armé, la voit.
     */
    private fun newFileConcernsJob(job: Job): Boolean {
        val uris = triggeredContentUris
        if (uris.isEmpty()) return true
        val root = StoragePaths.normalize(job.local.path)
        val deletionsMatter = job.method == SyncMethod.TwoWay || job.method == SyncMethod.SendMirror
        for (uri in uris.take(MAX_URIS_CHECKED)) {
            when (val media = mediaOf(uri)) {
                Media.Unknown -> return true
                Media.Gone -> if (deletionsMatter) return true
                is Media.At -> if (isUnder(media.relativePath, root)) return true
            }
        }
        return uris.size > MAX_URIS_CHECKED
    }

    /** Ce que le MediaStore dit d'un média : son dossier, plus là, ou rien d'utilisable. */
    private sealed interface Media {
        data class At(val relativePath: String) : Media
        data object Gone : Media
        data object Unknown : Media
    }

    private fun mediaOf(uri: Uri): Media {
        // Une collection entière : aucun média précis à chercher.
        if (uri.lastPathSegment?.toLongOrNull() == null) return Media.Unknown
        return runCatching {
            applicationContext.contentResolver.query(
                uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH), null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0)?.let(Media::At) else Media.Gone
            }
        }.getOrNull() ?: Media.Unknown
    }

    companion object {
        const val KEY_JOB_ID = "job_id"
        const val KEY_TRIGGER = "trigger"
        const val KEY_SLOT = "slot"

        /** Vrai : une « reprise » d'une synchro demandée mais jamais commencée (l'exécutant a été arrêté avant). */
        const val KEY_FRESH = "fresh"

        /** Vrai : reprise d'une synchro lancée par l'utilisateur. */
        const val KEY_MANUAL = "manual"

        /** Quand la reprise a été demandée ; pour un job à heure fixe, l'heure prévue du passage. */
        const val KEY_AT = "at"
        const val MAX_RETRIES = 3

        /** Créneau d'une synchro de rattrapage « nouveau fichier » (sans déclencheur de contenu). */
        const val CATCH_UP_SLOT = -1

        /** Créneau du nouvel essai d'une synchro « nouveau fichier » en échec passager (sans déclencheur de contenu). */
        const val RETRY_SLOT = -2

        /** Délai avant de demander le premier plan sans attendre le plan : loin des 10 min d'un travail ordinaire. */
        @VisibleForTesting
        var foregroundAfterMs = 2 * 60_000L

        /** Nouveaux essais d'une reprise (ou d'un rattrapage) qui trouve le job encore en cours. */
        private const val MAX_BUSY_RETRIES = 10
        private const val MAX_URIS_CHECKED = 50
        private const val FOREGROUND_BYTES = 50_000_000L
        private const val FOREGROUND_FILES = 200

        fun input(
            jobId: Long,
            trigger: RunTrigger,
            slot: Int = 0,
            fresh: Boolean = false,
            manual: Boolean = false,
            at: Long = System.currentTimeMillis(),
        ): Data =
            Data.Builder().putLong(KEY_JOB_ID, jobId).putString(KEY_TRIGGER, trigger.name).putInt(KEY_SLOT, slot)
                .putBoolean(KEY_FRESH, fresh).putBoolean(KEY_MANUAL, manual).putLong(KEY_AT, at).build()

        /** Délai du nouvel essai n° [attempt] (0 = premier) : 5 min, 10, 20…, plafonné à 5 h comme WorkManager. */
        fun backoffMs(attempt: Int): Long =
            (WorkSyncScheduler.BACKOFF_MINUTES * 60_000L shl attempt.coerceIn(0, 10)).coerceAtMost(5 * 3_600_000L)

        /**
         * Vrai si [relativePath] du MediaStore (« DCIM/Camera/ », vide pour la racine) est dans le dossier [root] du
         * job (chemin du téléphone normalisé, « /DCIM »). Un chemin vide compte toujours : on ne sait pas mieux.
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
