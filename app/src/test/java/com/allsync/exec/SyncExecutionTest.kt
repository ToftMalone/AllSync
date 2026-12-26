package com.allsync.exec

import android.Manifest
import android.app.Application
import android.app.job.JobScheduler
import android.net.NetworkCapabilities
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import com.allsync.data.AppSettings
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.RunTrigger
import com.allsync.sync.RunControl
import com.allsync.sync.RunState
import com.allsync.sync.StopReason
import com.allsync.sync.SyncEngine
import com.allsync.sync.SyncListener
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncPhase
import com.allsync.sync.SyncPlan
import com.allsync.sync.SyncProgress
import com.allsync.sync.SyncRequest
import java.util.Collections
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** La file d'un exécutant : l'une après l'autre, « Arrêter » ne touche que la synchro visée. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SyncExecutionTest {
    private lateinit var app: Application
    private lateinit var db: AllSyncDatabase
    private lateinit var scope: CoroutineScope
    private val registry = RunRegistry()
    private val started = Collections.synchronizedList(mutableListOf<Long>())
    private val crash = Collections.synchronizedSet(HashSet<Long>())
    private val release = HashMap<Long, CompletableDeferred<Unit>>()
    private val stopReasons = Collections.synchronizedMap(HashMap<Long, StopReason?>())

    /** Moteur factice : chaque synchro attend qu'on la libère. */
    private val engine = object : SyncEngine {
        override suspend fun analyze(jobId: Long, listener: SyncListener): SyncPlan = error("inutile")

        override suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener): SyncOutcome {
            started += request.jobId
            if (request.jobId in crash) error("panne du moteur")
            listener.onProgress(SyncProgress(request.jobId, request.jobId, 0, SyncPhase.Transferring, totalFiles = 2, doneFiles = 1))
            try {
                release.getValue(request.jobId).await()
            } catch (e: CancellationException) {
                stopReasons[request.jobId] = control.stopReason
                throw e
            }
            return SyncOutcome(request.jobId, request.jobId, RunState.Success)
        }
    }

    private lateinit var launcher: AndroidSyncLauncher
    private var a = 0L
    private var b = 0L
    private var c = 0L

    @Before
    fun setUp() = runBlocking {
        app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WorkManagerTestInitHelper.initializeTestWorkManager(app, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        db = AllSyncDatabase.inMemory(app)
        val phone = db.storages().insert(StorageEntity(type = "PHONE", name = "Téléphone", auth = "None"))
        fun job(n: String) = JobEntity(
            name = n, localStorageId = phone, localPath = "/$n", remoteStorageId = phone,
            remotePath = "/copie-$n", method = "SendOnly",
        )
        a = db.jobs().insert(job("a"))
        b = db.jobs().insert(job("b"))
        c = db.jobs().insert(job("c"))
        listOf(a, b, c).forEach { release[it] = CompletableDeferred() }
        val scheduler = WorkSyncScheduler(app, db, MutableStateFlow(AppSettings()))
        launcher = AndroidSyncLauncher(app, scope, db, registry) { scheduler }
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private suspend fun waitUntil(check: () -> Boolean) = withTimeout(5_000) {
        while (!check()) delay(10)
    }

    @Test
    fun runs_one_after_the_other_and_stop_only_hits_its_target() = runBlocking {
        val runner = SyncRunner(engine, registry, SyncNotifier.None)
        val exec = SyncExecution(app, db, runner, registry, launcher, notificationId = 42)
        val done = scope.async {
            exec.runAll(listOf(a, b, c).map { QueuedRun(it, RunTrigger.Manual) }, drainLauncherQueue = false)
        }
        waitUntil { started.size == 1 }
        assertEquals(listOf(a), started.toList())
        // Processeur et Wi-Fi éveillés pendant la synchro.
        assertEquals(1, RunLocks.shared.holderCount)
        // « Arrêter » c avant qu'elle commence : elle sera sautée.
        launcher.stop(c)
        // « Arrêter » a pendant qu'elle tourne : arrêt utilisateur, b part ensuite.
        launcher.stop(a)
        waitUntil { started.size == 2 }
        assertEquals(StopReason.User, stopReasons[a])
        assertEquals(listOf(a, b), started.toList())
        release.getValue(b).complete(Unit)
        val outcomes = withTimeout(5_000) { done.await() }
        assertEquals(listOf(b), outcomes.map { it.jobId })
        assertEquals(listOf(a, b), started.toList())
        // Rendus après l'arrêt de a comme après la fin de b.
        assertEquals(0, RunLocks.shared.holderCount)
        assertEquals(emptyMap<Long, Any>(), registry.runs.value)
    }

    @Test
    fun an_engine_crash_does_not_stop_the_queue_nor_escape() = runBlocking {
        crash += a
        val exec = SyncExecution(app, db, SyncRunner(engine, registry, SyncNotifier.None), registry, launcher, notificationId = 42)
        release.getValue(b).complete(Unit)
        val outcomes = withTimeout(5_000) {
            exec.runAll(listOf(a, b).map { QueuedRun(it, RunTrigger.Manual) }, drainLauncherQueue = false)
        }
        assertEquals(listOf(b), outcomes.map { it.jobId })
        assertEquals(0, RunLocks.shared.holderCount)
    }

    @Test
    fun stopping_a_running_sync_also_cancels_its_queued_resume() = runBlocking {
        val scheduler = WorkSyncScheduler(app, db, MutableStateFlow(AppSettings()))
        scheduler.enqueueResume(a, delayMs = 60_000)
        fun state() = WorkManager.getInstance(app).getWorkInfosForUniqueWork(WorkSyncScheduler.resumeName(a)).get().single().state
        assertEquals(WorkInfo.State.ENQUEUED, state())
        val exec = SyncExecution(app, db, SyncRunner(engine, registry, SyncNotifier.None), registry, launcher, notificationId = 42)
        val done = scope.async { exec.runAll(listOf(QueuedRun(a, RunTrigger.Manual)), drainLauncherQueue = false) }
        waitUntil { started.size == 1 }
        launcher.stop(a)
        withTimeout(5_000) { done.await() }
        waitUntil { state() == WorkInfo.State.CANCELLED }
    }

    @Test
    fun a_job_already_running_elsewhere_is_not_started_twice() = runBlocking {
        val control = registry.tryStart(a)!!
        val runner = SyncRunner(engine, registry, SyncNotifier.None)
        val exec = SyncExecution(app, db, runner, registry, launcher, notificationId = 42)
        val outcomes = exec.runAll(listOf(QueuedRun(a, RunTrigger.Manual)), drainLauncherQueue = false)
        assertEquals(0, outcomes.size)
        assertEquals(0, started.size)
        registry.finish(a, null)
        control.resume()
    }

    @Test
    fun a_paused_sync_cut_by_the_system_waits_for_the_user_even_in_a_new_process() = runBlocking {
        val wm = WorkManager.getInstance(app)
        fun resumes(id: Long) = wm.getWorkInfosForUniqueWork(WorkSyncScheduler.resumeName(id)).get().size
        val abandoned = Collections.synchronizedList(mutableListOf<Long>())

        /** Un processus : ce qu'il sait des pauses vient du téléphone. */
        class Process {
            val registry = RunRegistry(PausedRuns(app))
            val scheduler = WorkSyncScheduler(app, db, MutableStateFlow(AppSettings()), registry::isPaused)
            val launcher = AndroidSyncLauncher(app, scope, db, registry, { abandoned += it }) { scheduler }
            fun run(id: Long) = scope.async {
                SyncExecution(app, db, SyncRunner(engine, registry, SyncNotifier.None), registry, launcher, notificationId = 42)
                    .runAll(listOf(QueuedRun(id, RunTrigger.Manual)), drainLauncherQueue = false)
            }
        }

        val before = Process()
        val work = before.run(a)
        waitUntil { a in before.registry.runs.value }
        before.launcher.pause(a)
        db.runs().insert(RunEntity(jobId = a, trigger = "Manual", state = "Running", startedAt = System.currentTimeMillis()))
        db.runs().insert(RunEntity(jobId = b, trigger = "Manual", state = "Running", startedAt = System.currentTimeMillis()))
        before.registry.requestStop(a, StopReason.System)
        before.scheduler.enqueueResume(a)
        work.cancel()
        waitUntil { !before.registry.isRunning(a) }
        assertEquals(0, resumes(a))

        // Nouveau processus : b reprend, a attend toujours, « Tout lancer » compris.
        val after = Process()
        after.scheduler.resumeUnfinished(after.registry::isRunning)
        assertEquals(listOf(0, 1), listOf(resumes(a), resumes(b)))
        after.launcher.startAll(listOf(a, c))
        assertEquals(setOf(c), WaitingRuns(app).all().keys)
        withTimeout(5_000) { after.run(a).await() }
        assertEquals(listOf(a), started.toList())

        // « Reprendre » : elle repart, et n'est plus en pause pour le processus suivant.
        after.launcher.resume(a)
        assertEquals(mapOf(a to false), after.registry.held.value)
        val resumed = after.run(a)
        waitUntil { started.size == 2 }
        release.getValue(a).complete(Unit)
        withTimeout(5_000) { resumed.await() }
        assertEquals(emptyMap<Long, Boolean>(), after.registry.held.value)
        assertEquals(emptySet<Long>(), PausedRuns(app).all())

        // « Arrêter » pendant la pause : l'exécution interrompue est abandonnée.
        PausedRuns(app).add(b)
        val last = Process()
        last.launcher.stop(b)
        waitUntil { !last.registry.isRunning(b) }
        assertEquals(listOf(b), abandoned.toList())
        assertEquals(emptySet<Long>(), PausedRuns(app).all())
    }

    @Test
    fun stopping_a_paused_sync_while_the_system_is_cutting_it_ends_it() = runBlocking {
        registry.tryStart(a)
        registry.pause(a)
        registry.requestStop(a, StopReason.System)
        launcher.stop(a)
        assertEquals(StopReason.User, registry.control(a)!!.stopReason)
        registry.finish(a, null)
        assertFalse(registry.isPaused(a))
    }

    /** Un job vers un NAS : il passe par un job UIDT. */
    private suspend fun nasJob(n: String): JobEntity {
        val storages = db.storages().all()
        val nas = storages.firstOrNull { it.type == "SMB" }?.id
            ?: db.storages().insert(StorageEntity(type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        return JobEntity(
            name = n, localStorageId = storages.first { it.type == "PHONE" }.id, localPath = "/$n", remoteStorageId = nas,
            remotePath = "/", method = "SendOnly",
        )
    }

    @Test
    fun the_user_initiated_job_accepts_a_vpn_and_a_network_without_internet() = runBlocking {
        val id = db.jobs().insert(nasJob("n"))
        launcher.start(id)
        val js = app.getSystemService(JobScheduler::class.java)
        waitUntil { js.getPendingJob(AndroidSyncLauncher.uidtJobId(id)) != null }
        val network = js.getPendingJob(AndroidSyncLauncher.uidtJobId(id))!!.requiredNetwork!!
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN))
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET))
        assertFalse(network.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED))
    }

    @Test
    fun a_sync_waiting_in_the_queue_runs_once_when_started_by_hand() = runBlocking {
        val exec = SyncExecution(app, db, SyncRunner(engine, registry, SyncNotifier.None), registry, launcher, notificationId = 42)
        val done = scope.async { exec.runAll(listOf(a, b, c).map { QueuedRun(it, RunTrigger.Manual) }, drainLauncherQueue = false) }
        waitUntil { started.size == 1 }
        fun asked() = generateSequence { shadowOf(app).nextStartedService }
            .flatMap { it.getLongArrayExtra("com.allsync.extra.JOB_IDS")!!.toList() }.toList()
        // « Tout lancer » encore une fois : b et c attendent déjà.
        launcher.startAll(listOf(a, b, c))
        delay(200)
        assertEquals(emptyList<Long>(), asked())
        // « Synchroniser » b : elle part maintenant, et la file ne la refera pas.
        launcher.start(b)
        val now = mutableListOf<Long>()
        waitUntil { now += asked(); now.isNotEmpty() }
        assertEquals(listOf(b), now)
        release.getValue(a).complete(Unit)
        release.getValue(c).complete(Unit)
        withTimeout(5_000) { done.await() }
        assertEquals(listOf(a, c), started.toList())
    }

    @Test
    fun syncs_still_waiting_when_the_phone_restarts_are_started_again() = runBlocking {
        val js = app.getSystemService(JobScheduler::class.java)
        val scheduler = WorkSyncScheduler(app, db, MutableStateFlow(AppSettings()))
        fun newProcess() = AndroidSyncLauncher(app, scope, db, RunRegistry()) { scheduler }
        fun resumed(id: Long) = WorkManager.getInstance(app).getWorkInfosForUniqueWork(WorkSyncScheduler.resumeName(id)).get()
            .any { it.state == WorkInfo.State.ENQUEUED }
        val (first, second, stopped, paused, begun, old) = List(6) { db.jobs().insert(nasJob("j$it")) }
        launcher.startAll(listOf(first, second, stopped, paused, begun, old))
        waitUntil { js.getPendingJob(AndroidSyncLauncher.UIDT_QUEUE_ID) != null }
        launcher.stop(stopped)
        db.jobs().setEnabled(paused, false)
        db.runs().insert(RunEntity(jobId = begun, trigger = "Manual", state = "Running", startedAt = 1)) // reprise à part
        WaitingRuns(app).add(listOf(old), System.currentTimeMillis() - 25 * 3_600_000L)

        // Processus tué : JobScheduler garde la file, rien à refaire.
        newProcess().resumeLost()
        assertFalse(resumed(first) || resumed(second))
        // Téléphone redémarré : il l'a oubliée.
        js.cancelAll()
        newProcess().resumeLost()
        assertEquals(listOf(true, true, false, false, false, false), listOf(first, second, stopped, paused, begun, old).map(::resumed))
        assertEquals(emptyMap<Long, Long>(), WaitingRuns(app).all())
    }

    @Test
    fun a_waiting_sync_started_by_hand_is_not_started_again_with_the_process() = runBlocking {
        val js = app.getSystemService(JobScheduler::class.java)
        val scheduler = WorkSyncScheduler(app, db, MutableStateFlow(AppSettings()))
        val id = db.jobs().insert(nasJob("n"))
        WaitingRuns(app).add(listOf(id), System.currentTimeMillis())
        launcher.start(id) // sortie de la file : elle a son propre job, que JobScheduler garde
        waitUntil { js.getPendingJob(AndroidSyncLauncher.uidtJobId(id)) != null }
        AndroidSyncLauncher(app, scope, db, RunRegistry()) { scheduler }.resumeLost()
        assertEquals(0, WorkManager.getInstance(app).getWorkInfosForUniqueWork(WorkSyncScheduler.resumeName(id)).get().size)
    }

    @Test
    fun a_finished_queue_leaves_nothing_to_start_again() = runBlocking {
        launcher.startAll(listOf(a, b))
        assertEquals(setOf(a, b), WaitingRuns(app).all().keys)
        listOf(a, b).forEach { release.getValue(it).complete(Unit) }
        val exec = SyncExecution(app, db, SyncRunner(engine, registry, SyncNotifier.None), registry, launcher, notificationId = 42)
        withTimeout(5_000) { exec.runAll(listOf(a, b).map { QueuedRun(it, RunTrigger.Manual) }, drainLauncherQueue = false) }
        assertEquals(emptySet<Long>(), WaitingRuns(app).all().keys)
    }

    private operator fun <E> List<E>.component6() = this[5]

    @Test
    fun a_sync_stopped_before_it_started_can_be_asked_again_at_once() = runBlocking {
        val id = db.jobs().insert(nasJob("n"))
        val js = app.getSystemService(JobScheduler::class.java)
        fun pending() = js.getPendingJob(AndroidSyncLauncher.uidtJobId(id)) != null
        launcher.start(id) // pas de réseau : le job attend
        waitUntil { pending() }
        launcher.stop(id)
        waitUntil { !pending() }
        launcher.start(id)
        waitUntil { pending() }
        assertFalse(launcher.consumeStopRequest(id))
    }

    @Test
    fun runs_added_while_the_queue_job_finishes_get_a_new_job() = runBlocking {
        val x = db.jobs().insert(nasJob("x"))
        val y = db.jobs().insert(nasJob("y"))
        val js = app.getSystemService(JobScheduler::class.java)
        // Le job de file de x, que JobScheduler liste encore alors que son exécutant vient de finir…
        launcher.startAll(listOf(x))
        waitUntil { js.getPendingJob(AndroidSyncLauncher.UIDT_QUEUE_ID) != null }
        // … et y, ajoutée à la file juste avant la fin.
        launcher.enqueueForService(listOf(QueuedRun(y, RunTrigger.Manual)))
        launcher.redispatchQueued()
        waitUntil { !launcher.hasQueued() && js.getPendingJob(AndroidSyncLauncher.UIDT_QUEUE_ID)?.extras
            ?.getLongArray(SyncTransferJobService.EXTRA_JOB_IDS)?.toList() == listOf(x, y) }
    }
}
