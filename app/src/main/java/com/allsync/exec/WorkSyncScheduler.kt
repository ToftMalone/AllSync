package com.allsync.exec

import android.content.Context
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.provider.MediaStore
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.allsync.data.AppSettings
import com.allsync.data.MobileDataUse
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.toModel
import com.allsync.data.model.Job
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.StorageType
import com.allsync.sync.RunState
import com.allsync.data.db.runState
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** Les contraintes d'une synchro automatique, calculées sans Android (testables). */
data class SyncConstraints(
    val network: NetworkType,
    val requiresCharging: Boolean,
    val requiresBatteryNotLow: Boolean,
) {
    fun toWork(): Constraints = builder().build()

    /** Les contraintes, à compléter (déclencheur de contenu). */
    fun builder(): Constraints.Builder = Constraints.Builder()
        .apply {
            // setRequiredNetworkType exigerait INTERNET et VALIDATED : un NAS d'un Wi-Fi sans Internet ne serait jamais
            // synchronisé en arrière-plan (§6.1). D'où une demande de réseau explicite.
            if (network == NetworkType.NOT_REQUIRED) setRequiredNetworkType(network)
            else setRequiredNetworkRequest(localNetworkRequest(unmetered = network == NetworkType.UNMETERED), network)
        }
        .setRequiresCharging(requiresCharging)
        .setRequiresBatteryNotLow(requiresBatteryNotLow)

    companion object {
        /**
         * docs/spec/etape2.md §6.3 :
         * - les deux côtés sur le téléphone : pas de réseau ;
         * - « Seulement en Wi-Fi » ou Réglages › Données mobiles autre que « Toujours » : réseau non facturé à l'usage
         *   (« Petits fichiers » ne peut pas être garanti par WorkManager : traité comme « Jamais », le choix prudent) ;
         * - sinon : n'importe quel réseau connecté.
         */
        fun of(job: Job, sourceType: StorageType?, destinationType: StorageType?, settings: AppSettings): SyncConstraints {
            val local = sourceType == StorageType.PHONE && destinationType == StorageType.PHONE
            val network = when {
                local -> NetworkType.NOT_REQUIRED
                job.triggers.wifiOnly || settings.mobileData != MobileDataUse.Always -> NetworkType.UNMETERED
                else -> NetworkType.CONNECTED
            }
            return SyncConstraints(network, job.triggers.chargingOnly, requiresBatteryNotLow = true)
        }

        /** Reprise d'une synchro interrompue : le réseau seulement (l'utilisateur l'avait lancée). */
        fun forResume(sourceType: StorageType?, destinationType: StorageType?, settings: AppSettings): SyncConstraints {
            val local = sourceType == StorageType.PHONE && destinationType == StorageType.PHONE
            val network = when {
                local -> NetworkType.NOT_REQUIRED
                settings.mobileData != MobileDataUse.Always -> NetworkType.UNMETERED
                else -> NetworkType.CONNECTED
            }
            return SyncConstraints(network, requiresCharging = false, requiresBatteryNotLow = false)
        }
    }
}

/**
 * Un réseau qui suffit pour joindre un stockage : sans exiger Internet ni sa validation (NAS d'un réseau local), VPN
 * compris (NAS joint par Tailscale ou WireGuard, VPN toujours actif) ; non facturé à l'usage si [unmetered].
 */
fun localNetworkRequest(unmetered: Boolean): NetworkRequest = NetworkRequest.Builder()
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
    .apply { if (unmetered) addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) }
    .build()

/**
 * Prochaine synchro planifiée affichée (et surveillée par l'alerte « synchro manquée ») : dernière exécution +
 * intervalle, jamais dans le passé, arrondie à la minute supérieure.
 */
fun nextRunAt(now: Long, lastRunAt: Long?, intervalMinutes: Long): Long {
    val interval = intervalMinutes * 60_000L
    val base = lastRunAt?.plus(interval) ?: (now + interval)
    val at = maxOf(base, now)
    return (at + 59_999L) / 60_000L * 60_000L
}

/**
 * Les synchros automatiques par WorkManager (docs/spec/etape2.md §6.3) : une synchro périodique unique par job
 * (`sync-<id>`), le déclencheur « nouveau fichier » sur le MediaStore (`newfile-<id>`), les reprises
 * (`resume-<id>`), et la maintenance quotidienne.
 */
class WorkSyncScheduler(
    private val context: Context,
    private val db: AllSyncDatabase,
    private val settings: Flow<AppSettings>,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncScheduler {
    private val wm: WorkManager get() = WorkManager.getInstance(context)

    private suspend fun currentSettings(): AppSettings = runCatching { settings.first() }.getOrDefault(AppSettings())

    override suspend fun schedule(job: Job): Unit = withContext(Dispatchers.IO) {
        val s = currentSettings()
        val source = db.storages().get(job.source.storageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val destination =
            db.storages().get(job.destination.storageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val active = s.backgroundSync && job.enabled
        val constraints = SyncConstraints.of(job, source, destination, s)

        // Planification périodique.
        if (active && job.triggers.scheduled) {
            val minutes = job.triggers.interval.minutes
            val last = db.jobs().get(job.id)?.lastRunAt
            val next = nextRunAt(clock(), last, minutes)
            val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                .setConstraints(constraints.toWork())
                .setInitialDelay((next - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
                .setInputData(SyncWorker.input(job.id, RunTrigger.Scheduled))
                .addTag(TAG)
                .build()
            wm.enqueueUniquePeriodicWork(periodicName(job.id), ExistingPeriodicWorkPolicy.UPDATE, request)
            db.jobs().setNextRunAt(job.id, next)
        } else {
            wm.cancelUniqueWork(periodicName(job.id))
            db.jobs().setNextRunAt(job.id, null)
        }

        // « À chaque nouveau fichier » : fiable en arrière-plan seulement pour une source sur le téléphone (Q6).
        if (active && job.triggers.onNewFile && source == StorageType.PHONE) {
            armNewFile(job.id, constraints, replaceIdle = true)
        } else {
            wm.cancelUniqueWork(newFileName(job.id))
        }
    }

    /**
     * Arme le déclencheur de contenu (un travail à usage unique, réarmé à chaque passage). Un passage en cours n'est
     * jamais remplacé : il réarme lui-même à la fin ([replaceIdle] faux = à la suite).
     */
    internal suspend fun armNewFile(jobId: Long, constraints: SyncConstraints, replaceIdle: Boolean) {
        val builder = constraints.builder().let { base ->
            base
                .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
                .addContentUriTrigger(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true)
                .setTriggerContentUpdateDelay(30, TimeUnit.SECONDS)
                .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
                .build()
        }
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(builder)
            .setInputData(SyncWorker.input(jobId, RunTrigger.NewFile))
            .addTag(TAG)
            .build()
        val running = runCatching {
            withContext(Dispatchers.IO) { wm.getWorkInfosForUniqueWork(newFileName(jobId)).get() }
        }.getOrDefault(emptyList()).any { it.state == WorkInfo.State.RUNNING }
        val policy = when {
            running || !replaceIdle -> ExistingWorkPolicy.APPEND_OR_REPLACE
            else -> ExistingWorkPolicy.REPLACE
        }
        wm.enqueueUniqueWork(newFileName(jobId), policy, request)
    }

    override suspend fun cancel(jobId: Long) {
        wm.cancelUniqueWork(periodicName(jobId))
        wm.cancelUniqueWork(newFileName(jobId))
        wm.cancelUniqueWork(resumeName(jobId))
        wm.cancelUniqueWork(nowName(jobId))
    }

    /** Annule les travaux pas encore commencés d'un job (« Arrêter » sur une synchro en attente). */
    suspend fun cancelImmediate(jobId: Long) {
        wm.cancelUniqueWork(resumeName(jobId))
        wm.cancelUniqueWork(nowName(jobId))
    }

    override suspend fun rescheduleAll(): Unit = withContext(Dispatchers.IO) {
        val jobs = db.jobs().all()
        for (entity in jobs) {
            runCatching { schedule(entity.toModel()) }.onFailure { Log.w(TAG, "Planification du job ${entity.id}", it) }
        }
        wm.enqueueUniquePeriodicWork(
            MAINTENANCE, ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<MaintenanceWorker>(1, TimeUnit.DAYS)
                .setConstraints(Constraints.Builder().setRequiresBatteryNotLow(true).build())
                .addTag(TAG)
                .build(),
        )
        Unit
    }

    /**
     * Reprise d'une synchro interrompue (fin du service, job UIDT arrêté, processus tué) dès que le réseau le permet.
     * Rien si la synchronisation en arrière-plan est coupée : la reprise se fera à la prochaine synchro manuelle.
     */
    suspend fun enqueueResume(jobId: Long, delayMs: Long = 0) = withContext(Dispatchers.IO) {
        val s = currentSettings()
        if (!s.backgroundSync) return@withContext
        val job = db.jobs().get(jobId) ?: return@withContext
        val source = db.storages().get(job.sourceStorageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val destination =
            db.storages().get(job.destinationStorageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(SyncConstraints.forResume(source, destination, s).toWork())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .setInputData(SyncWorker.input(jobId, RunTrigger.Resume))
            .addTag(TAG)
            .build()
        wm.enqueueUniqueWork(resumeName(jobId), ExistingWorkPolicy.KEEP, request)
        Unit
    }

    /** Dernier recours du lanceur : une synchro demandée tout de suite, accélérée si le quota le permet. */
    suspend fun enqueueNow(jobId: Long, trigger: RunTrigger) = withContext(Dispatchers.IO) {
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.NOT_REQUIRED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(SyncWorker.input(jobId, trigger))
            .addTag(TAG)
            .build()
        wm.enqueueUniqueWork(nowName(jobId), ExistingWorkPolicy.KEEP, request)
        Unit
    }

    /** Après une synchro planifiée : la prochaine est à un intervalle d'ici. */
    suspend fun refreshNextRun(jobId: Long) {
        val job = db.jobs().get(jobId) ?: return
        if (!job.enabled || !job.scheduled || !currentSettings().backgroundSync) return
        db.jobs().setNextRunAt(jobId, nextRunAt(clock(), clock(), job.intervalMinutes))
    }

    /** Exécutions restées « en cours » (processus tué) ou interrompues : une reprise par job. */
    suspend fun resumeUnfinished(isRunning: (Long) -> Boolean) {
        val runs = db.runs().unfinished()
        runs.filter { it.runState() != RunState.Cancelled }
            .map { it.jobId }
            .distinct()
            .filterNot(isRunning)
            .forEach { runCatching { enqueueResume(it) } }
    }

    companion object {
        const val TAG = "allsync-sync"
        const val MAINTENANCE = "maintenance"
        const val BACKOFF_MINUTES = 5L

        fun periodicName(jobId: Long) = "sync-$jobId"
        fun newFileName(jobId: Long) = "newfile-$jobId"
        fun resumeName(jobId: Long) = "resume-$jobId"
        fun nowName(jobId: Long) = "now-$jobId"
    }
}
