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
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.allsync.data.AppSettings
import com.allsync.data.MobileDataUse
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.enumOr
import com.allsync.data.db.toModel
import com.allsync.data.model.Job
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.StorageType
import com.allsync.sync.RunState
import com.allsync.data.db.runFailureOf
import com.allsync.data.db.runState
import java.time.ZoneId
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
         * - « Seulement en Wi-Fi » ou Réglages › Données mobiles autre que « Toujours » : réseau non facturé à l'usage ;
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

        /**
         * Reprise d'une synchro interrompue. Lancée par l'utilisateur ([job] null) : le réseau seulement. Automatique
         * (planifiée, « nouveau fichier ») : les contraintes du job, « Seulement en Wi-Fi » et « en charge » compris.
         */
        fun forResume(
            sourceType: StorageType?,
            destinationType: StorageType?,
            settings: AppSettings,
            job: Job? = null,
        ): SyncConstraints {
            if (job != null) return of(job, sourceType, destinationType, settings).copy(requiresBatteryNotLow = false)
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
 * (`sync-<id>`) ou, à heure fixe, une synchro lancée par une alarme (`daily-<id>`, [DailyAlarms]), le déclencheur « nouveau fichier » sur le MediaStore (`newfile-<id>`), les reprises
 * (`resume-<id>`), la synchro qui suit la correction d'un stockage (`fixed-<id>`), et la maintenance quotidienne.
 */
class WorkSyncScheduler(
    private val context: Context,
    private val db: AllSyncDatabase,
    private val settings: Flow<AppSettings>,
    /** Mis en pause par l'utilisateur ([RunRegistry.isPaused]) : aucune reprise ne part à sa place. */
    private val isPaused: (Long) -> Boolean = { false },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val clock: () -> Long = System::currentTimeMillis,
) : SyncScheduler {
    private val wm: WorkManager get() = WorkManager.getInstance(context)

    private suspend fun currentSettings(): AppSettings = runCatching { settings.first() }.getOrDefault(AppSettings())

    private val slots = DailySlots(context)
    private val alarms = DailyAlarms(context)

    /**
     * Une planification à la fois : l'alarme d'un job à heure fixe réveille souvent le processus, qui reprogramme tout en
     * même temps. Deux passages concurrents lanceraient deux synchros pour la même heure.
     */
    private val lock = Mutex()

    override suspend fun schedule(job: Job): Unit = withContext(Dispatchers.IO) { lock.withLock { scheduleLocked(job.id) } }

    /** Le job est relu ici : l'appelant a pu attendre pendant qu'il changeait. */
    private suspend fun scheduleLocked(jobId: Long) {
        val job = db.jobs().get(jobId)?.toModel()
        if (job == null) {
            cancelLocked(jobId)
            return
        }
        val s = currentSettings()
        val source = db.storages().get(job.local.storageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val destination =
            db.storages().get(job.remote.storageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val active = s.backgroundSync && job.enabled && job.isValid
        val constraints = SyncConstraints.of(job, source, destination, s)

        val dailyAt = job.triggers.dailyAt
        if (active && job.triggers.scheduled && dailyAt != null) {
            // Chaque jour à une heure précise.
            replaceWork(periodicName(job.id), job.id)
            scheduleDaily(job.id, dailyAt, constraints)
        } else if (active && job.triggers.scheduled) {
            // Planification périodique.
            forgetDaily(job.id)
            replaceWork(dailyName(job.id), job.id)
            val minutes = job.triggers.interval.minutes
            val last = db.jobs().get(job.id)?.lastRunAt
            val next = nextRunAt(clock(), last, minutes)
            val wanted = constraints.toWork()
            val current = workInfos(periodicName(job.id)).firstOrNull { !it.state.isFinished }
            val unchanged = current != null && sameConstraints(current.constraints, wanted) &&
                current.periodicityInfo?.repeatIntervalMillis == TimeUnit.MINUTES.toMillis(minutes)
            if (unchanged && db.jobs().get(job.id)?.nextRunAt != null) {
                // Rien de changé (démarrage de l'app, job renommé) : l'horaire en place reste. Le reprogrammer avancerait la
                // synchro, WorkManager comptant le délai depuis la première programmation.
            } else {
                val request = PeriodicWorkRequestBuilder<SyncWorker>(minutes, TimeUnit.MINUTES)
                    .setConstraints(wanted)
                    .setInitialDelay((next - clock()).coerceAtLeast(0), TimeUnit.MILLISECONDS)
                    .apply {
                        // Travail déjà programmé : la date voulue telle quelle, sauf pendant l'attente d'un nouvel essai
                        // (elle la remplacerait).
                        if (current != null && current.runAttemptCount == 0) setNextScheduleTimeOverride(next)
                    }
                    .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
                    .setInputData(SyncWorker.input(job.id, RunTrigger.Scheduled))
                    .addTag(TAG)
                    .build()
                wm.enqueueUniquePeriodicWork(periodicName(job.id), ExistingPeriodicWorkPolicy.UPDATE, request)
                db.jobs().setNextRunAt(job.id, next)
            }
        } else {
            wm.cancelUniqueWork(periodicName(job.id))
            forgetDaily(job.id)
            wm.cancelUniqueWork(dailyName(job.id))
            db.jobs().setNextRunAt(job.id, null)
        }

        // La synchro due à un stockage corrigé attend peut-être encore : elle suit les réglages du job.
        if (active) updateWaiting(workInfos(fixedName(job.id)), constraints.toWork()) { fixedRequest(job.id, constraints) }
        else wm.cancelUniqueWork(fixedName(job.id))

        // « À chaque nouveau fichier » : fiable en arrière-plan seulement pour le téléphone (Q6), et seulement pour une
        // méthode qui envoie depuis lui.
        if (active && job.triggers.onNewFile && job.method.sendsFromPhone && source == StorageType.PHONE) {
            ensureNewFile(job.id, constraints)
        } else {
            cancelNewFile(job.id)
        }
    }

    /**
     * Le rendez-vous de chaque jour à [at] : pose l'alarme du prochain passage, et confie à WorkManager celui qui est arrivé
     * ou qui a été manqué (téléphone éteint, app arrêtée de force, alarme perdue), une seule fois. WorkManager attend les
     * contraintes du job ; un passage qui les attend encore le lendemain vaut pour les deux.
     *
     * `jobs.next_run_at` garde l'heure du passage qui attend (l'alerte « synchro manquée » la surveille), sinon le prochain.
     */
    private suspend fun scheduleDaily(jobId: Long, at: Int, constraints: SyncConstraints) {
        val now = clock()
        val known = slots.get(jobId)?.takeIf { it.at == at }
        var works = workInfos(dailyName(jobId))
        if (known == null && works.any { !it.state.isFinished && it.state != WorkInfo.State.RUNNING }) {
            // Autre heure choisie : le passage de l'ancienne, qui attendait encore, n'a plus lieu d'être.
            wm.cancelUniqueWork(dailyName(jobId)).result.get()
            works = emptyList()
        }
        val waiting = works.any { !it.state.isFinished }
        val expected = db.jobs().get(jobId)?.nextRunAt
        val slot = if (known != null && known.isDue(now)) {
            // Déjà confié si le processus est mort avant de l'écrire.
            if (works.none { slotTag(known.next) in it.tags }) {
                wm.enqueueUniqueWork(dailyName(jobId), ExistingWorkPolicy.KEEP, dailyRequest(jobId, known.next, constraints).build())
                    .result.get()
            }
            known.copy(last = known.next).after(now, zone())
        } else {
            known?.after(now, zone()) ?: DailySlot.of(at, now, zone())
        }
        val last = slot.last
        if (last != null) updateWaiting(works, constraints.toWork()) { dailyRequest(jobId, last, constraints) }
        slots.put(jobId, slot)
        alarms.set(jobId, slot.next)

        val pending = waiting || known != null && known.isDue(now)
        val shown = when {
            !pending || last == null -> slot.next
            waiting && expected != null && expected <= now -> expected // il attend depuis plus longtemps
            else -> last
        }
        if (shown != expected) db.jobs().setNextRunAt(jobId, shown)
    }

    private fun dailyRequest(jobId: Long, slot: Long, constraints: SyncConstraints) = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(constraints.toWork())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
        .setInputData(SyncWorker.input(jobId, RunTrigger.Scheduled, at = slot))
        .addTag(TAG)
        .addTag(slotTag(slot))

    /** Le dernier passage à heure fixe arrivé : un travail qui attendait encore celui d'avant vaut aussi pour lui. */
    internal fun lastDailySlot(jobId: Long): Long? = slots.get(jobId)?.last

    private fun forgetDaily(jobId: Long) {
        alarms.cancel(jobId)
        slots.remove(jobId)
    }

    /**
     * Le job passe d'un intervalle à une heure fixe (ou l'inverse) : le travail [name] n'a plus lieu d'être. S'il tourne, la
     * synchro qu'il porte est finie par une reprise au lieu d'être laissée en plan.
     */
    private suspend fun replaceWork(name: String, jobId: Long) {
        val running = workInfos(name).any { it.state == WorkInfo.State.RUNNING }
        wm.cancelUniqueWork(name)
        if (running) enqueueResume(jobId, trigger = RunTrigger.Scheduled)
    }

    /** L'alarme du job [jobId] a sonné. */
    suspend fun rescheduleDaily(jobId: Long): Unit = withContext(Dispatchers.IO) { lock.withLock { scheduleLocked(jobId) } }

    override suspend fun rearmDaily(): Unit = withContext(Dispatchers.IO) {
        for (job in db.jobs().all()) {
            if (job.dailyAt == null || !job.enabled || !job.scheduled) continue
            runCatching { rescheduleDaily(job.id) }.onFailure { Log.w(TAG, "Heure fixe du job ${job.id}", it) }
        }
    }

    /**
     * Le déclencheur « nouveau fichier » d'un job (enregistrement, démarrage de l'app, redémarrage). Un déclencheur déjà
     * armé avec les mêmes contraintes est gardé tel quel : le remplacer perdrait un changement déjà vu qui n'attend plus
     * que le Wi-Fi ou la charge.
     *
     * Contraintes changées : ce qui n'a pas commencé (déclencheurs, rattrapage, nouvel essai) les prend sur place. Un
     * passage en cours finit avec les siennes : l'annuler couperait sa synchro sans reprise, et ses photos attendraient
     * la prochaine.
     */
    internal suspend fun ensureNewFile(jobId: Long, constraints: SyncConstraints) {
        val wanted = newFileConstraints(constraints)
        val slots = (0..1).map { slot -> workInfos(newFileName(jobId, slot)).filter { !it.state.isFinished } }
        slots.forEachIndexed { slot, works -> updateWaiting(works, wanted) { newFileRequest(jobId, slot, wanted) } }
        updateWaiting(workInfos(catchUpName(jobId)), constraints.toWork()) { catchUpRequest(jobId, constraints) }
        updateWaiting(workInfos(retryName(jobId)), constraints.toWork()) { retryRequest(jobId, constraints) }

        if (slots.flatten().any { it.state != WorkInfo.State.RUNNING }) return
        val free = slots.indexOfFirst { it.isEmpty() }
        if (free >= 0) enqueueNewFile(jobId, free, wanted, ExistingWorkPolicy.REPLACE)
        else enqueueNewFile(jobId, 0, wanted, ExistingWorkPolicy.APPEND_OR_REPLACE)
    }

    /** Donne [wanted] à ceux de [works] qui attendent avec d'autres contraintes, sans les remplacer ni toucher à un en cours. */
    private fun updateWaiting(works: List<WorkInfo>, wanted: Constraints, request: () -> OneTimeWorkRequest.Builder) {
        for (work in works) {
            if (work.state.isFinished || work.state == WorkInfo.State.RUNNING || sameConstraints(work.constraints, wanted)) continue
            wm.updateWork(request().setId(work.id).build())
        }
    }

    /**
     * Au début d'un passage du créneau [slot] : arme l'autre créneau, pour que les médias ajoutés pendant la synchro
     * déclenchent eux aussi un passage (JobScheduler n'observe le contenu que pour un travail en attente). Un passage
     * de l'autre créneau en cours est suivi (APPEND_OR_REPLACE) ; un autre déjà armé est gardé.
     */
    internal suspend fun armOtherNewFileSlot(jobId: Long, slot: Int, constraints: SyncConstraints) {
        val other = 1 - slot.coerceIn(0, 1)
        val name = newFileName(jobId, other)
        val states = workInfos(name).map { it.state }
        val policy = when {
            WorkInfo.State.RUNNING in states -> ExistingWorkPolicy.APPEND_OR_REPLACE
            states.any { !it.isFinished } -> return
            else -> ExistingWorkPolicy.REPLACE
        }
        enqueueNewFile(jobId, other, newFileConstraints(constraints), policy)
    }

    /**
     * Un passage « nouveau fichier » a trouvé le job déjà en cours : les médias qui l'ont déclenché seraient perdus si
     * la synchro en cours les avait déjà dépassés. Une synchro de rattrapage suit, sans déclencheur de contenu.
     */
    suspend fun enqueueNewFileCatchUp(jobId: Long, constraints: SyncConstraints) {
        wm.enqueueUniqueWork(catchUpName(jobId), ExistingWorkPolicy.KEEP, catchUpRequest(jobId, constraints).build())
    }

    private fun catchUpRequest(jobId: Long, constraints: SyncConstraints) = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(constraints.toWork())
        .setInitialDelay(CATCH_UP_DELAY_S, TimeUnit.SECONDS)
        .setBackoffCriteria(BackoffPolicy.LINEAR, CATCH_UP_DELAY_S, TimeUnit.SECONDS)
        .setInputData(SyncWorker.input(jobId, RunTrigger.NewFile, slot = SyncWorker.CATCH_UP_SLOT))
        .addTag(TAG)

    /**
     * Une synchro « nouveau fichier » a échoué parce que le stockage ne répondait pas (autre Wi-Fi, NAS en veille) : un
     * nouvel essai sans déclencheur de contenu, sinon les photos attendraient la prochaine photo.
     */
    suspend fun enqueueNewFileRetry(jobId: Long, constraints: SyncConstraints) {
        wm.enqueueUniqueWork(retryName(jobId), ExistingWorkPolicy.KEEP, retryRequest(jobId, constraints).build())
    }

    private fun retryRequest(jobId: Long, constraints: SyncConstraints) = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(constraints.toWork())
        .setInitialDelay(BACKOFF_MINUTES, TimeUnit.MINUTES)
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
        .setInputData(SyncWorker.input(jobId, RunTrigger.NewFile, slot = SyncWorker.RETRY_SLOT))
        .addTag(TAG)

    /**
     * Les jobs dont la dernière synchro, « nouveau fichier », a échoué sur un stockage injoignable et a épuisé ses nouveaux
     * essais (une journée hors de chez soi) : l'entretien quotidien en relance une série.
     */
    suspend fun retryFailedNewFiles(isRunning: (Long) -> Boolean) {
        for (job in db.jobs().all()) {
            if (isRunning(job.id)) continue
            val last = job.lastRunId?.let { db.runs().get(it) } ?: continue
            if (last.trigger != RunTrigger.NewFile.name || last.runState() != RunState.Failed) continue
            if (runFailureOf(last.failureKind, last.failureStorageId, last.failureDetail) !is RunFailure.StorageUnreachable) continue
            runCatching { newFileConstraintsOf(job.id)?.let { enqueueNewFileRetry(job.id, it) } }
        }
    }

    override suspend fun retryAfterFix(jobId: Long): Unit = withContext(Dispatchers.IO) {
        val entity = db.jobs().get(jobId) ?: return@withContext
        val job = entity.toModel()
        val s = currentSettings()
        if (!s.backgroundSync || !job.enabled || !job.isValid || isPaused(jobId)) return@withContext
        fun type(name: String?) = name?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val constraints = SyncConstraints.of(
            job, type(db.storages().get(entity.localStorageId)?.type), type(db.storages().get(entity.remoteStorageId)?.type), s,
        )
        val states = workInfos(fixedName(jobId)).map { it.state }.filterNot { it.isFinished }
        val policy = when {
            // Pas encore partie, ou en attente d'un nouvel essai : une seule, tout de suite.
            WorkInfo.State.RUNNING !in states -> ExistingWorkPolicy.REPLACE
            states.size > 1 -> return@withContext
            // Elle tourne avec l'ancien mot de passe : une autre la suit, sans effet si elle réussit.
            else -> ExistingWorkPolicy.APPEND_OR_REPLACE
        }
        wm.enqueueUniqueWork(fixedName(jobId), policy, fixedRequest(jobId, constraints).build())
    }

    private fun fixedRequest(jobId: Long, constraints: SyncConstraints) = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(constraints.toWork())
        .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
        .setInputData(SyncWorker.input(jobId, RunTrigger.Retry))
        .addTag(TAG)

    /** Contraintes du déclencheur « nouveau fichier » du job, null s'il ne doit pas (ou plus) être armé. */
    internal suspend fun newFileConstraintsOf(jobId: Long): SyncConstraints? {
        val entity = db.jobs().get(jobId) ?: return null
        val job = entity.toModel()
        val s = settings.first()
        val source = db.storages().get(entity.localStorageId)?.type
        val destination = db.storages().get(entity.remoteStorageId)?.type
        if (!job.enabled || !job.isValid || !job.triggers.onNewFile || !job.method.sendsFromPhone || !s.backgroundSync ||
            source != StorageType.PHONE.name
        ) {
            return null
        }
        return SyncConstraints.of(
            job, StorageType.PHONE, destination?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }, s,
        )
    }

    private fun cancelNewFile(jobId: Long) {
        wm.cancelUniqueWork(newFileName(jobId, 0))
        wm.cancelUniqueWork(newFileName(jobId, 1))
        wm.cancelUniqueWork(catchUpName(jobId))
        wm.cancelUniqueWork(retryName(jobId))
    }

    private fun newFileConstraints(constraints: SyncConstraints): Constraints = constraints.builder()
        .addContentUriTrigger(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true)
        .addContentUriTrigger(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true)
        .addContentUriTrigger(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), true)
        .setTriggerContentUpdateDelay(30, TimeUnit.SECONDS)
        .setTriggerContentMaxDelay(2, TimeUnit.MINUTES)
        .build()

    private fun sameConstraints(a: Constraints, b: Constraints): Boolean =
        a.requiresCharging() == b.requiresCharging() && a.requiresBatteryNotLow() == b.requiresBatteryNotLow() &&
            a.requiredNetworkType == b.requiredNetworkType &&
            a.requiredNetworkRequest?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ==
            b.requiredNetworkRequest?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)

    private fun enqueueNewFile(jobId: Long, slot: Int, constraints: Constraints, policy: ExistingWorkPolicy) {
        wm.enqueueUniqueWork(newFileName(jobId, slot), policy, newFileRequest(jobId, slot, constraints).build())
    }

    private fun newFileRequest(jobId: Long, slot: Int, constraints: Constraints) = OneTimeWorkRequestBuilder<SyncWorker>()
        .setConstraints(constraints)
        .setInputData(SyncWorker.input(jobId, RunTrigger.NewFile, slot))
        .addTag(TAG)

    private suspend fun workInfos(name: String): List<WorkInfo> = runCatching {
        withContext(Dispatchers.IO) { wm.getWorkInfosForUniqueWork(name).get() }
    }.getOrDefault(emptyList())

    override suspend fun cancel(jobId: Long): Unit = withContext(Dispatchers.IO) { lock.withLock { cancelLocked(jobId) } }

    private fun cancelLocked(jobId: Long) {
        wm.cancelUniqueWork(periodicName(jobId))
        forgetDaily(jobId)
        wm.cancelUniqueWork(dailyName(jobId))
        cancelNewFile(jobId)
        wm.cancelUniqueWork(resumeName(jobId))
        wm.cancelUniqueWork(nowName(jobId))
        wm.cancelUniqueWork(fixedName(jobId))
    }

    /**
     * « Arrêter » : annule les synchros du job qui partiraient toutes seules dans les minutes qui suivent (reprise, demande
     * en attente, rattrapage et nouvel essai « nouveau fichier », stockage corrigé). La planification et les déclencheurs restent.
     */
    suspend fun cancelImmediate(jobId: Long) {
        wm.cancelUniqueWork(resumeName(jobId))
        wm.cancelUniqueWork(nowName(jobId))
        wm.cancelUniqueWork(catchUpName(jobId))
        wm.cancelUniqueWork(retryName(jobId))
        wm.cancelUniqueWork(fixedName(jobId))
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
    }

    /**
     * Reprise d'une synchro interrompue (fin du service, job UIDT arrêté, processus tué) dès que le réseau le permet.
     * Synchronisation en arrière-plan coupée ou job en pause : une synchro lancée par l'utilisateur est reprise quand même
     * si son interruption a moins de 24 h ([ManualResume]) ; une automatique, non. Une synchro que l'utilisateur a mise en
     * pause attend « Reprendre ».
     *
     * @param fresh la synchro n'avait pas commencé : elle part même s'il n'y a aucune exécution à reprendre.
     * @param trigger ce qui l'avait lancée, quand l'appelant le sait ; sinon lu dans l'exécution interrompue.
     */
    suspend fun enqueueResume(
        jobId: Long,
        delayMs: Long = 0,
        fresh: Boolean = false,
        trigger: RunTrigger? = null,
    ) = withContext(Dispatchers.IO) {
        if (isPaused(jobId)) return@withContext
        val s = currentSettings()
        val job = db.jobs().get(jobId) ?: return@withContext
        val interrupted = db.runs().unfinishedForJob(jobId)?.let { enumOr(it.trigger, RunTrigger.Manual) }
        val origin = if (fresh) trigger ?: interrupted else interrupted ?: trigger
        val manual = origin == RunTrigger.Manual
        if (job.invalidReason != null || !manual && !s.backgroundSync) return@withContext
        if (manual && !fresh && (!s.backgroundSync || !job.enabled) && interrupted != null &&
            !ManualResume.closeStale(db, jobId, clock())
        ) {
            return@withContext
        }
        val source = db.storages().get(job.localStorageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        val destination =
            db.storages().get(job.remoteStorageId)?.type?.let { runCatching { StorageType.valueOf(it) }.getOrNull() }
        // La synchro interrompue était-elle automatique ? Ses contraintes la suivent alors dans la reprise.
        val automatic = origin == RunTrigger.Scheduled || origin == RunTrigger.NewFile || origin == RunTrigger.Retry
        val request = OneTimeWorkRequestBuilder<SyncWorker>()
            .setConstraints(SyncConstraints.forResume(source, destination, s, job.toModel().takeIf { automatic }).toWork())
            .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, BACKOFF_MINUTES, TimeUnit.MINUTES)
            .setInputData(SyncWorker.input(jobId, RunTrigger.Resume, fresh = fresh, manual = manual, at = clock()))
            .addTag(TAG)
            .build()
        // Une demande pas encore commencée ne doit pas se perdre derrière une reprise qui n'aurait plus rien à reprendre.
        // Une reprise qui tourne n'est pas coupée pour autant : elle fait déjà le travail.
        val replace = fresh && workInfos(resumeName(jobId)).none { it.state == WorkInfo.State.RUNNING }
        wm.enqueueUniqueWork(resumeName(jobId), if (replace) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP, request)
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

    /** Après une synchro planifiée : la prochaine est à un intervalle d'ici, ou à l'heure fixe suivante. */
    suspend fun refreshNextRun(jobId: Long) {
        val job = db.jobs().get(jobId) ?: return
        if (!job.enabled || !job.scheduled || !currentSettings().backgroundSync) return
        val next = if (job.dailyAt != null) slots.get(jobId)?.next ?: return
        else nextRunAt(clock(), clock(), job.intervalMinutes)
        db.jobs().setNextRunAt(jobId, next)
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

        /** La synchro du jour d'un job à heure fixe, et l'étiquette de son passage. */
        fun dailyName(jobId: Long) = "daily-$jobId"
        private fun slotTag(slot: Long) = "slot-$slot"
        const val CATCH_UP_DELAY_S = 60L

        /** Les deux créneaux du déclencheur « nouveau fichier » (0 : « newfile-<id> », 1 : « newfile-<id>-b »). */
        fun newFileName(jobId: Long, slot: Int = 0) = if (slot == 1) "newfile-$jobId-b" else "newfile-$jobId"
        fun catchUpName(jobId: Long) = "newfile-catchup-$jobId"
        fun retryName(jobId: Long) = "newfile-retry-$jobId"
        fun resumeName(jobId: Long) = "resume-$jobId"
        fun fixedName(jobId: Long) = "fixed-$jobId"
        fun nowName(jobId: Long) = "now-$jobId"
    }
}
