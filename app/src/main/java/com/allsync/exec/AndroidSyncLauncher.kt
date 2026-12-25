package com.allsync.exec

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import android.util.Log
import androidx.annotation.RequiresApi
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.enumOr
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.StorageType
import com.allsync.sync.StopReason
import com.allsync.sync.SyncPlan
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job as CoroutineJob
import kotlinx.coroutines.launch

/**
 * Le lanceur de l'app (docs/spec/etape2.md §6.1) :
 * - Android 14+ et un stockage réseau dans le job : **job UIDT** ([SyncTransferJobService]), réseau requis sans
 *   exiger Internet (un NAS sans accès à Internet doit marcher) ;
 * - sinon, ou si le système refuse le job UIDT : **service au premier plan** `dataSync` ([SyncForegroundService]) ;
 * - si même le service est refusé (app en arrière-plan) : WorkManager ([WorkSyncScheduler.enqueueNow]).
 *
 * Le plan de l'Analyse passe par une table en mémoire (id du job → plan), jamais par les extras. « Tout lancer » met
 * les jobs dans une file exécutée l'un après l'autre par le même exécutant.
 */
class AndroidSyncLauncher(
    private val context: Context,
    private val scope: CoroutineScope,
    private val db: AllSyncDatabase,
    private val registry: RunRegistry,
    private val scheduler: () -> WorkSyncScheduler,
) : SyncLauncher {
    private val plans = ConcurrentHashMap<Long, SyncPlan>()
    private val active = ConcurrentHashMap<Long, CoroutineJob>()
    private val queue = ArrayDeque<QueuedRun>()
    private val stopRequested = ConcurrentHashMap.newKeySet<Long>()

    /** Synchros demandées mais pas encore commencées (double appui, job UIDT en attente de réseau) : id → heure. */
    private val starting = ConcurrentHashMap<Long, Long>()

    // ---- SyncLauncher -----------------------------------------------------------------------------------------------

    override fun start(jobId: Long, trigger: RunTrigger, plan: SyncPlan?) {
        if (isBusy(jobId)) return
        stopRequested.remove(jobId)
        if (plan != null) plans[jobId] = plan
        starting[jobId] = System.currentTimeMillis()
        scope.launch { dispatch(listOf(QueuedRun(jobId, trigger)), single = true, estimatedBytes = plan?.bytesToTransfer) }
    }

    override fun startAll(jobIds: List<Long>) {
        val ids = jobIds.filterNot { isBusy(it) }.distinct()
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        ids.forEach { stopRequested.remove(it); starting[it] = now }
        val runs = ids.map { QueuedRun(it, RunTrigger.Manual) }
        // Un exécutant de file tourne déjà : il prendra les nouveaux à la suite.
        if (queueExecutorRunning) {
            synchronized(queue) { queue.addAll(runs) }
            return
        }
        scope.launch { dispatch(runs, single = false, estimatedBytes = null) }
    }

    override fun pause(jobId: Long) = registry.pause(jobId)
    override fun resume(jobId: Long) = registry.resume(jobId)

    override fun stop(jobId: Long) {
        registry.requestStop(jobId, StopReason.User)
        plans.remove(jobId)
        synchronized(queue) { queue.removeAll { it.jobId == jobId } }
        val running = active[jobId]
        if (running != null) {
            running.cancel()
        } else {
            // Pas encore commencée : l'exécutant la sautera ; un job UIDT en attente de réseau est annulé.
            stopRequested += jobId
            // L'exécutant annulé ne viendra pas le dire : « Synchroniser » doit pouvoir la redemander tout de suite.
            starting.remove(jobId)
            if (Build.VERSION.SDK_INT >= 34) {
                context.getSystemService(JobScheduler::class.java)?.cancel(uidtJobId(jobId))
            }
        }
        // Aussi quand elle tourne : une reprise déjà en attente la relancerait quelques minutes plus tard.
        scope.launch { runCatching { scheduler().cancelImmediate(jobId) } }
    }

    // ---- Pour les exécutants ----------------------------------------------------------------------------------------

    /** Le plan de l'Analyse à réutiliser pour ce job (consommé). */
    fun takePlan(jobId: Long): SyncPlan? = plans.remove(jobId)

    /** Rattache la coroutine d'une synchro en cours (pour « Arrêter »). */
    fun attach(jobId: Long, job: CoroutineJob) {
        active[jobId] = job
        starting.remove(jobId)
    }

    fun detach(jobId: Long, job: CoroutineJob) {
        active.remove(jobId, job)
    }

    /** Prochaine synchro ajoutée par « Tout lancer » pendant qu'un exécutant de file tournait. */
    fun pollQueued(): QueuedRun? = synchronized(queue) { queue.removeFirstOrNull() }

    /** Le service au premier plan reçoit ses synchros par la file en mémoire (même processus). */
    fun enqueueForService(runs: List<QueuedRun>) {
        synchronized(queue) { runs.forEach { r -> if (queue.none { it.jobId == r.jobId }) queue.addLast(r) } }
    }

    /**
     * Un exécutant de file se termine alors que « Tout lancer » vient d'ajouter des jobs (course très courte) : on
     * les relance plutôt que de les laisser bloqués dans la file.
     */
    fun redispatchQueued() {
        val runs = synchronized(queue) { queue.toList().also { queue.clear() } }
        if (runs.isEmpty()) return
        // Appelé par l'exécutant de file qui se termine : son job UIDT peut encore paraître « prévu » à JobScheduler, ce
        // qui ne prouve plus qu'un exécutant viendra vider la file.
        scope.launch { dispatch(runs, single = false, estimatedBytes = null, queueJobFinished = true) }
    }

    fun hasQueued(): Boolean = synchronized(queue) { queue.isNotEmpty() }

    /** Vrai (une seule fois) si l'utilisateur a arrêté cette synchro avant qu'elle commence. */
    fun consumeStopRequest(jobId: Long): Boolean {
        val stopped = stopRequested.remove(jobId)
        if (stopped) starting.remove(jobId)
        return stopped
    }

    /** Un exécutant a fini (ou sauté) cette synchro. */
    fun released(jobId: Long) {
        starting.remove(jobId)
    }

    /** Vrai pendant qu'un exécutant de file (« Tout lancer ») tourne et lit [pollQueued]. */
    @Volatile
    var queueExecutorRunning = false

    private fun isBusy(jobId: Long): Boolean {
        val since = starting[jobId]
        val pending = since != null && System.currentTimeMillis() - since < STARTING_GRACE_MS
        return pending || registry.isRunning(jobId) || active.containsKey(jobId) ||
            synchronized(queue) { queue.any { it.jobId == jobId } }
    }

    // ---- Choix de l'exécutant ---------------------------------------------------------------------------------------

    private suspend fun dispatch(
        runs: List<QueuedRun>,
        single: Boolean,
        estimatedBytes: Long?,
        queueJobFinished: Boolean = false,
    ) {
        val needsNetwork = runs.any { needsNetwork(it.jobId) }
        if (Build.VERSION.SDK_INT >= 34 && needsNetwork && scheduleUidt(runs, single, estimatedBytes, queueJobFinished)) return
        if (SyncForegroundService.start(context, runs)) return
        // Dernier recours : WorkManager (accéléré si possible). La synchro partira dès que les contraintes le permettent.
        Log.w(SyncExecution.TAG, "Ni job UIDT ni service au premier plan : passage par WorkManager")
        runs.forEach {
            starting.remove(it.jobId)
            runCatching { scheduler().enqueueNow(it.jobId, it.trigger) }
        }
    }

    private suspend fun needsNetwork(jobId: Long): Boolean {
        val job = db.jobs().get(jobId) ?: return false
        val types = listOf(job.localStorageId, job.remoteStorageId).map { db.storages().get(it)?.type }
        return types.any { it != StorageType.PHONE.name }
    }

    @RequiresApi(34)
    private fun scheduleUidt(
        runs: List<QueuedRun>,
        single: Boolean,
        estimatedBytes: Long?,
        queueJobFinished: Boolean = false,
    ): Boolean {
        val js = context.getSystemService(JobScheduler::class.java) ?: return false
        val id = if (single) uidtJobId(runs.first().jobId) else UIDT_QUEUE_ID
        var runs = runs
        // Le job de file vient de finir (jobFinished déjà appelé) : s'il est encore listé, ce n'est plus la preuve qu'un
        // exécutant viendra. On le remplace par un job neuf qui reprend ses synchros prévues et les nôtres.
        if (!single && queueJobFinished && !queueExecutorRunning) {
            js.getPendingJob(id)?.let { pending ->
                val ids = pending.extras.getLongArray(SyncTransferJobService.EXTRA_JOB_IDS) ?: LongArray(0)
                val triggers = pending.extras.getStringArray(SyncTransferJobService.EXTRA_TRIGGERS).orEmpty()
                val planned = ids.mapIndexed { i, jobId -> QueuedRun(jobId, enumOr(triggers.getOrNull(i), RunTrigger.Manual)) }
                runs = (planned + runs).distinctBy { it.jobId }
                js.cancel(id)
            }
        }
        if (js.getPendingJob(id) != null) {
            // Même job déjà prévu ou en cours : pour une file, on complète sa file en mémoire.
            if (!single) synchronized(queue) { queue.addAll(runs) }
            return true
        }
        val extras = PersistableBundle().apply {
            putLongArray(SyncTransferJobService.EXTRA_JOB_IDS, runs.map { it.jobId }.toLongArray())
            putStringArray(SyncTransferJobService.EXTRA_TRIGGERS, runs.map { it.trigger.name }.toTypedArray())
            putBoolean(SyncTransferJobService.EXTRA_QUEUE, !single)
        }
        // Un NAS du réseau local n'a pas forcément Internet, et peut n'être joignable que par un VPN.
        val network = localNetworkRequest(unmetered = false)
        val info = JobInfo.Builder(id, ComponentName(context, SyncTransferJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetwork(network)
            .setExtras(extras)
            .apply {
                if (estimatedBytes != null && estimatedBytes > 0) {
                    setEstimatedNetworkBytes(estimatedBytes, JobInfo.NETWORK_BYTES_UNKNOWN.toLong())
                }
            }
            .build()
        return try {
            js.schedule(info) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            // App pas visible, quota, autorisation retirée : on passe au service.
            Log.w(SyncExecution.TAG, "Job UIDT refusé", e)
            false
        }
    }

    companion object {
        /**
         * Ids JobScheduler des jobs UIDT, loin de ceux de WorkManager (qui part de 0 et monte d'un par travail) :
         * collision impossible en pratique.
         */
        const val UIDT_QUEUE_ID = 1_900_000_000

        /** Au-delà, une demande pas encore commencée n'empêche plus de relancer (exécutant perdu). */
        private const val STARTING_GRACE_MS = 30_000L

        fun uidtJobId(jobId: Long): Int = UIDT_QUEUE_ID + 1 + (jobId % 100_000_000).toInt()
    }
}
