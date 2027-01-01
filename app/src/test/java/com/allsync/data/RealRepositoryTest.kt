package com.allsync.data

import org.junit.Assert.assertNull
import com.allsync.data.db.toEntity
import com.allsync.data.model.Side
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.StorageAuth
import org.robolectric.RuntimeEnvironment
import android.app.Application
import androidx.room3.withWriteTransaction
import com.allsync.data.config.ConfigTransfer
import com.allsync.data.config.ImportResult
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.ConflictEntity
import com.allsync.data.db.DELETIONS_TO_REVIEW
import com.allsync.data.db.FileStateEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.toEpochMs
import com.allsync.data.db.toModel
import com.allsync.data.model.Alert
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DashboardState
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Filters
import com.allsync.data.model.Job
import com.allsync.data.model.JobStatus
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.needsDeletionReview
import com.allsync.discovery.DeviceDiscovery
import com.allsync.exec.InProcessSyncLauncher
import com.allsync.exec.RunRegistry
import com.allsync.exec.SyncNotifier
import com.allsync.exec.SyncRunner
import com.allsync.exec.SyncScheduler
import com.allsync.secrets.InMemorySecretStore
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.storage.crypt.CryptKeys
import com.allsync.storage.crypt.CryptStorageClient
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.RunControl
import com.allsync.sync.RunState
import com.allsync.sync.StopReason
import com.allsync.sync.SyncEngine
import com.allsync.sync.SyncListener
import com.allsync.sync.SyncOutcome
import com.allsync.sync.SyncPlan
import com.allsync.sync.SyncRequest
import com.allsync.system.SystemStatus
import com.allsync.testing.MemoryStorage
import com.allsync.testing.MemoryStorageClientFactory
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Le dépôt réel sur une base Room en mémoire, avec des stockages en mémoire. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class RealRepositoryTest {
    @Volatile private var now = LocalDateTime.of(2026, 12, 20, 21, 30)
    private lateinit var scope: CoroutineScope
    private lateinit var db: AllSyncDatabase
    private lateinit var repo: RealRepository
    private val secrets = InMemorySecretStore()
    private val nasFiles = MemoryStorage()
    private val phoneFiles = MemoryStorage()
    private lateinit var engine: SyncEngine

    /** Retient l'analyse (même annulée, comme une lecture réseau bloquée) ou la synchro tant que la porte est fermée. */
    private var analysisGate: CompletableDeferred<Unit>? = null
    private var runGate: CompletableDeferred<Unit>? = null
    private val analyses = AtomicInteger()

    /** Date du plan rendu par une analyse retenue ; 1970 par défaut, trop vieux pour servir. */
    @Volatile private var analysedAt = 0L
    @Volatile private var runStarted = false
    @Volatile private var lastRequest: SyncRequest? = null
    @Volatile private var choicesAtStart: List<String?> = emptyList()
    @Volatile private var endError: Throwable? = null

    /** Ce que la synchro arrêtée écrit encore avant de rendre la main. */
    @Volatile private var beforeRunEnds: suspend () -> Unit = {}

    private inner class GatedEngine(private val real: SyncEngine) : SyncEngine {
        override suspend fun analyze(jobId: Long, listener: SyncListener): SyncPlan {
            analyses.incrementAndGet()
            val gate = analysisGate ?: return real.analyze(jobId, listener)
            withContext(NonCancellable) { gate.await() }
            return SyncPlan(jobId, analysedAt, 0, emptyList(), emptyList(), 0, 0, emptyList(), 0, 0, 0, "sig")
        }

        override suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener): SyncOutcome {
            choicesAtStart = db.conflicts().forJob(request.jobId).map { it.choice }
            lastRequest = request
            val gate = runGate ?: return real.run(request, control, listener)
            val run = RunEntity(jobId = request.jobId, trigger = "Manual", state = "Running", startedAt = 1)
                .let { it.copy(id = db.runs().insert(it)) }
            runStarted = true
            try {
                gate.await()
            } catch (e: CancellationException) {
                // Fermer la connexion prend du temps, puis le moteur écrit l'arrêt.
                withContext(NonCancellable) {
                    delay(300)
                    beforeRunEnds()
                    try {
                        val state = if (control.stopReason == StopReason.System) "Interrupted" else "Cancelled"
                        db.runs().upsert(run.copy(state = state, totalFiles = 10, doneFiles = 6))
                    } catch (e: Exception) {
                        endError = e
                    }
                }
                throw e
            }
            return SyncOutcome(run.id, request.jobId, RunState.Success)
        }

        override suspend fun abandon(jobId: Long) = real.abandon(jobId)
    }

    private lateinit var registry: RunRegistry
    private lateinit var launcher: InProcessSyncLauncher
    private val retried = java.util.Collections.synchronizedList(mutableListOf<Long>())

    /** Toute connexion à un stockage échoue ainsi. */
    @Volatile private var connectError: StorageError? = null

    /** Retient une connexion à ce stockage (serveur lent à répondre). */
    @Volatile private var connectGate: suspend (Storage) -> Unit = {}
    private val connecting = AtomicInteger()

    private suspend fun waitUntil(check: suspend () -> Boolean) = withTimeout(5_000) { while (!check()) delay(10) }

    private suspend fun sync(jobId: Long, trigger: RunTrigger = RunTrigger.Scheduled) =
        engine.run(SyncRequest(jobId, trigger), RunControl())

    private suspend fun nasJob(name: String = "Photos", method: SyncMethod = SyncMethod.SendOnly): Pair<Long, Long> {
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nasId = db.storages().all().firstOrNull { it.type == "SMB" }?.id
            ?: repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        return nasId to repo.saveJob(Job(0, name, remote = Endpoint(nasId, "/$name"), local = Endpoint(phone.id, "/DCIM"), method = method))
    }

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        val memory = MemoryStorageClientFactory(mapOf(1L to phoneFiles, 2L to nasFiles))
        val clients = object : StorageClientFactory {
            override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
                connecting.incrementAndGet()
                connectGate(storage)
                connectError?.let { throw StorageException(it) }
                return memory.create(storage, secret)
            }
        }
        registry = RunRegistry()
        engine = GatedEngine(DefaultSyncEngine(db, clients))
        val runner = SyncRunner(engine, registry, SyncNotifier.None)
        launcher = InProcessSyncLauncher(scope, runner, registry, engine::abandon)
        repo = RealRepository(
            scope = scope, db = db, secrets = secrets, clients = clients, engine = engine, registry = registry,
            launcher = launcher,
            scheduler = object : SyncScheduler by SyncScheduler.None {
                override suspend fun retryAfterFix(jobId: Long) {
                    retried += jobId
                }
            },
            discovery = DeviceDiscovery.None, system = SystemStatus.Fixed(), config = NoConfig,
            phoneStorageName = "Téléphone", clock = { now },
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        db.close()
    }

    private fun <T> await(block: suspend () -> T): T = runBlocking { withTimeout(5_000) { block() } }

    @Test
    fun `le telephone existe au premier lancement`() {
        val storages = await { repo.storages.first { it.isNotEmpty() } }
        assertEquals(listOf(StorageType.PHONE), storages.map { it.type })
        assertEquals("Téléphone", storages[0].name)
    }

    @Test
    fun `un stockage enregistre est verifie tout de suite`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } } // le téléphone d'abord : le NAS doit avoir l'id 2
        connectError = StorageError.AuthFailed
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas", username = "moi", auth = StorageAuth.Password))
        waitUntil { db.storages().get(nasId)!!.status == "AuthError" }
        // Le bon mot de passe enregistré : l'alerte part sans attendre la prochaine vérification.
        connectError = null
        repo.saveStorage(db.storages().get(nasId)!!.toModel(), StorageSecret.Password("bon".toCharArray()))
        waitUntil { db.storages().get(nasId)!!.status == "Online" }
    }

    @Test
    fun `une verification finie apres un changement de serveur est oubliee`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } }
        val gate = CompletableDeferred<Unit>()
        connectGate = { if (it.host == "ancien") gate.await() }
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "ancien"))
        waitUntil { connecting.get() == 1 }
        repo.saveStorage(db.storages().get(nasId)!!.toModel().copy(host = "nouveau"))
        waitUntil { db.storages().get(nasId)!!.status == "Online" }
        connectError = StorageError.Unreachable("ancien serveur")
        gate.complete(Unit)
        delay(200)
        assertEquals("Online", db.storages().get(nasId)!!.status)
    }

    @Test
    fun `une verification qui echoue tard n'efface pas une reponse plus recente`() = runBlocking {
        val (nasId, _) = nasJob()
        waitUntil { db.storages().get(nasId)!!.status == "Online" }
        val gate = CompletableDeferred<Unit>()
        connectGate = { gate.await() }
        val before = connecting.get()
        repo.refreshStorages()
        waitUntil { connecting.get() > before }
        // Pendant ce temps, une synchro joint le stockage.
        now = now.plusSeconds(30)
        db.storages().markOnline(nasId, now.toEpochMs(), null, null)
        now = now.plusSeconds(30)
        connectError = StorageError.Unreachable("délai dépassé")
        gate.complete(Unit)
        delay(200)
        assertEquals("Online", db.storages().get(nasId)!!.status)
        // Un échec commencé après cette réponse compte bien.
        repo.refreshStorages()
        waitUntil { db.storages().get(nasId)!!.status == "Offline" }
    }

    @Test
    fun `identite changee ou certificat d'une autre adresse - a verifier, pas hors ligne`() = runBlocking {
        val (nas, _) = nasJob()
        for ((error, status) in listOf(
            StorageError.FingerprintChanged("AA", "BB") to "IdentityUnknown",
            StorageError.Unreachable("x") to "Offline",
            StorageError.TlsError(names = listOf("nas.exemple.fr")) to "IdentityUnknown",
            StorageError.TlsError("handshake") to "Offline",
        )) {
            connectError = error
            waitUntil {
                repo.refreshStorages()
                db.storages().get(nas)!!.let { it.lastError == error::class.simpleName && it.status == status }
            }
        }
    }

    @Test
    fun `stockages et jobs se creent, se lisent et protegent les stockages utilises`() = runBlocking {
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nasId = repo.saveStorage(
            Storage(0, StorageType.SMB, "NAS", host = "nas.local", username = "thomas", share = "photos"),
            StorageSecret.Password("secret".toCharArray()),
        )
        assertEquals(2L, nasId)
        assertTrue(secrets.get(nasId) is StorageSecret.Password)
        val jobId = repo.saveJob(
            Job(0, "Photos", remote = Endpoint(nasId, "/Photos"), local = Endpoint(phone.id, "/DCIM"), method = SyncMethod.SendOnly),
        )
        val job = await { repo.jobs.first { it.isNotEmpty() } }.single()
        assertEquals(jobId, job.id)
        assertEquals(JobStatus.Idle, job.status)
        assertFalse(repo.deleteStorage(nasId))
        repo.deleteJob(jobId)
        assertTrue(repo.deleteStorage(nasId))
        assertEquals(null, secrets.get(nasId))
    }

    /** Une synchro mise en pause, puis arrêtée par Android. */
    private suspend fun pausedThenCut(): Long {
        val (_, jobId) = nasJob()
        runGate = CompletableDeferred()
        repo.startSync(jobId)
        waitUntil { runStarted }
        repo.pauseSync(jobId)
        launcher.cutBySystem(jobId)
        waitUntil { !registry.isRunning(jobId) }
        waitUntil { repo.runs.value[jobId]?.doneFiles == 6 }
        return jobId
    }

    @Test
    fun `une synchro en pause arretee par le systeme se voit toujours en pause`() = runBlocking {
        val jobId = pausedThenCut()
        with(repo.runs.value.getValue(jobId)) {
            assertTrue(pausedAtRest)
            assertEquals(60, percent)
        }
        waitUntil { repo.job(jobId)!!.status == JobStatus.Running }
        // « Tout lancer » la laisse en pause ; renommer ou désactiver le job aussi.
        lastRequest = null
        repo.startAll()
        repo.saveJob(repo.job(jobId)!!.copy(name = "Autre nom"))
        repo.setJobEnabled(jobId, false)
        delay(200)
        assertEquals(null, lastRequest)
        assertTrue(registry.isPaused(jobId))
        // « Reprendre » relance la même exécution.
        repo.resumeSync(jobId)
        waitUntil { lastRequest != null }
        assertFalse(registry.isPaused(jobId))
        runGate!!.complete(Unit)
        waitUntil { repo.runs.value.isEmpty() }
    }

    /** Analysée pendant sa pause, puis reprise : l'écran Analyse ne doit pas pouvoir rejouer ce plan d'avant. */
    @Test
    fun `reprendre une synchro arretee par le systeme oublie l'analyse faite entre-temps`() = runBlocking {
        val jobId = pausedThenCut()
        analysisGate = CompletableDeferred(Unit)
        repo.analyze(jobId)
        waitUntil { jobId in repo.analyses.value }
        repo.resumeSync(jobId)
        assertFalse(jobId in repo.analyses.value)
        waitUntil { registry.isRunning(jobId) }
        assertFalse(registry.isPaused(jobId))
        runGate!!.complete(Unit)
        waitUntil { repo.runs.value.isEmpty() }
    }

    @Test
    fun `arreter une synchro en pause que le systeme a deja arretee l'abandonne`() = runBlocking {
        val jobId = pausedThenCut()
        repo.stopSync(jobId)
        waitUntil { !registry.isRunning(jobId) && repo.runs.value.isEmpty() }
        assertEquals(null, db.runs().unfinishedForJob(jobId))
        waitUntil { repo.job(jobId)!!.status == JobStatus.Idle }
    }

    @Test
    fun `changer les reglages, les dossiers ou supprimer le job ne laisse pas de pause fantome`() = runBlocking {
        val jobId = pausedThenCut()
        repo.saveJob(repo.job(jobId)!!.copy(method = SyncMethod.SendMirror))
        assertFalse(registry.isPaused(jobId))
        assertEquals(null, db.runs().unfinishedForJob(jobId))
        // De nouveau en pause et coupée, puis le job est supprimé.
        registry.tryStart(jobId)
        registry.pause(jobId)
        registry.finish(jobId, null)
        assertTrue(registry.isPaused(jobId))
        repo.deleteJob(jobId)
        assertEquals(emptyMap<Long, Boolean>(), registry.held.value)
        waitUntil { repo.runs.value.isEmpty() }
    }

    @Test
    fun `synchroniser a la main leve la pause`() = runBlocking {
        val jobId = pausedThenCut()
        lastRequest = null
        repo.startSync(jobId)
        waitUntil { lastRequest != null }
        assertFalse(registry.isPaused(jobId))
        runGate!!.complete(Unit)
        waitUntil { repo.runs.value.isEmpty() }
    }

    @Test
    fun `un job sans dossier distant est garde mais invalide et reste desactive`() = runBlocking {
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        val bad = repo.saveJob(Job(0, "Copie", remote = Endpoint(phone.id, "/Copie"), local = Endpoint(phone.id, "/DCIM"), method = SyncMethod.SendOnly))
        with(db.jobs().get(bad)!!) {
            assertEquals("BothOnPhone", invalidReason)
            assertFalse(enabled)
        }
        repo.setJobEnabled(bad, true)
        assertFalse(db.jobs().get(bad)!!.enabled)
        val model = await { repo.jobs.first { it.isNotEmpty() } }.single()
        assertFalse(model.isValid)
        assertFalse(model.enabled)

        // Refait avec un vrai dossier distant : de nouveau valide, et réactivable.
        repo.saveJob(model.copy(remote = Endpoint(nasId, "/Copie"), enabled = true))
        with(db.jobs().get(bad)!!) {
            assertEquals(null, invalidReason)
            assertTrue(enabled)
        }
    }

    @Test
    fun `une execution terminee arrive dans l'historique et le statut du job`() = runBlocking {
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        val jobId = repo.saveJob(Job(0, "Photos", remote = Endpoint(nasId, "/"), local = Endpoint(phone.id, "/DCIM"), method = SyncMethod.SendMirror))
        val end = now.minusMinutes(8).toEpochMs()
        val runId = db.runs().insert(
            RunEntity(jobId = jobId, trigger = "Scheduled", state = "Partial", startedAt = end - 60_000, endedAt = end, sent = 38, errors = 12),
        )
        db.jobs().setLastRun(jobId, runId, end, end)
        val entry = await { repo.history.first { it.isNotEmpty() } }.single()
        assertEquals(RunOutcome.Success, entry.outcome)
        assertTrue(entry.automatic)
        assertEquals(12, entry.errors)
        // Le job et sa dernière exécution viennent de deux requêtes : l'une peut arriver juste avant l'autre.
        await { repo.jobs.first { l -> l.singleOrNull()?.let { it.lastRunId == runId && it.status == JobStatus.Ok } == true } }
        val dash = await { repo.dashboard.first { it.alerts.isNotEmpty() } }
        assertEquals(listOf("not-copied:$jobId"), dash.alerts.map { it.key })
    }

    @Test
    fun `parcourir et creer un dossier`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } }
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        nasFiles.write("/Photos/a.jpg", "a")
        nasFiles.write("/Documents/b.pdf", "b")
        nasFiles.write("/z.txt", "z")
        assertEquals(listOf("Documents", "Photos", "z.txt"), repo.listFolder(nasId, "/").map { it.name })
        assertEquals("/Photos/2026", repo.createFolder(nasId, "/Photos", "2026"))
        assertEquals(listOf("2026", "a.jpg"), repo.listFolder(nasId, "/Photos").map { it.name })
    }

    @Test
    fun `synchroniser depuis une analyse trop vieille - rien n'est lance, elle est refaite`() = runBlocking {
        val (_, jobId) = nasJob()
        analysisGate = CompletableDeferred(Unit) // plan daté de 1970
        runGate = CompletableDeferred()
        repo.analyze(jobId)
        waitUntil { jobId in repo.analyses.value }
        assertEquals(AllSyncRepository.ANALYSIS_EXPIRED, repo.startSync(jobId, fromAnalysis = true))
        waitUntil { analyses.get() == 2 && jobId in repo.analyses.value }
        delay(200)
        assertFalse(runStarted)
    }

    @Test
    fun `synchroniser hors de l'analyse ne rejoue pas son plan`() = runBlocking {
        analysisGate = CompletableDeferred(Unit)
        analysedAt = now.toEpochMs()
        runGate = CompletableDeferred(Unit)
        // Un job par essai : la fin d'une synchro oublie, un peu après, l'analyse de son job.
        suspend fun planUsed(fromAnalysis: Boolean): SyncPlan? {
            val (_, jobId) = nasJob("Photos $fromAnalysis")
            repo.analyze(jobId)
            waitUntil { jobId in repo.analyses.value }
            lastRequest = null
            repo.startSync(jobId, fromAnalysis)
            waitUntil { lastRequest != null && !registry.isRunning(jobId) }
            return lastRequest!!.plan
        }
        assertEquals(true, planUsed(fromAnalysis = true)?.deletionsConfirmed)
        assertNull(planUsed(fromAnalysis = false))
    }

    @Test
    fun `un job dont les conflits sont tranches n'est pas a jour avant de les appliquer`() = runBlocking {
        val (_, jobId) = nasJob()
        val ids = listOf("a", "b").map { db.conflicts().upsert(ConflictEntity(jobId = jobId, path = it, key = it, reason = "ModifiedBothSides", detectedAt = 1)) }
        await { repo.dashboard.first { d -> d.alerts.map { it.key } == listOf("conflicts:$jobId") } }
        repo.resolveConflict(jobId, ids[0], ConflictChoice.Local)
        repo.resolveConflict(jobId, ids[1], ConflictChoice.Both)
        val dash = await { repo.dashboard.first { d -> d.alerts.none { it is Alert.Conflicts } } }
        assertEquals(listOf<Alert>(Alert.ChoicesToApply(jobId, 2)), dash.alerts)
        assertEquals(DashboardState.Warning, dash.state)
        // Appliqués par une synchro : le moteur oublie ces conflits, tout est à jour.
        db.conflicts().clear(jobId)
        await { repo.dashboard.first { it.alerts.isEmpty() } }
        Unit
    }

    @Test
    fun `un mot de passe que le coffre refuse est signale, et reessayer n'ajoute pas un second stockage`() = runBlocking {
        val nas = Storage(0, StorageType.FTP, "NAS", host = "nas", username = "moi", auth = StorageAuth.Password)
        val typed = StorageSecret.Password("mdp".toCharArray())
        suspend fun refused(s: Storage) = runCatching { repo.saveStorage(s, typed) }.exceptionOrNull() as? SecretNotSavedException

        secrets.broken = true
        val id = refused(nas)!!.storageId
        assertEquals("le stockage est gardé", "nas", db.storages().get(id)!!.host)
        assertEquals(id, refused(nas.copy(id = id))!!.storageId)
        secrets.broken = false
        assertEquals(id, repo.saveStorage(nas.copy(id = id), typed))
        assertEquals(typed, secrets.get(id))
        assertEquals(1, db.storages().all().count { it.type == "FTP" })

        // Autre serveur, coffre en panne : l'ancien mot de passe ne revient pas à côté de la nouvelle adresse.
        secrets.broken = true
        assertEquals(id, refused(nas.copy(id = id, host = "autre"))!!.storageId)
        assertEquals("autre", db.storages().get(id)!!.host)
        assertNull(secrets.get(id))
    }

    @Test
    fun `corriger un stockage relance les jobs qu'il avait fait echouer, et eux seuls`() = runBlocking {
        val typed = StorageSecret.Password("bon".toCharArray())
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nas = Storage(0, StorageType.SMB, "NAS", host = "nas", username = "moi", auth = StorageAuth.Password)
            .let { it.copy(id = repo.saveStorage(it, typed)) }
        val other = repo.saveStorage(Storage(0, StorageType.SMB, "Autre", host = "autre", auth = StorageAuth.Password), typed)
        var n = 0L
        suspend fun failed(kind: String?, storage: Long = nas.id): Long {
            val id = repo.saveJob(
                Job(0, "J${n++}", remote = Endpoint(storage, "/J$n"), local = Endpoint(phone.id, "/DCIM/$n"), method = SyncMethod.SendOnly),
            )
            val run = db.runs().insert(
                RunEntity(
                    jobId = id, trigger = "Scheduled", state = if (kind == null) "Success" else "Failed", startedAt = 1, endedAt = 2,
                    failureKind = kind, failureStorageId = storage.takeIf { kind != null },
                ),
            )
            db.jobs().setLastRun(id, run, 2, null)
            return id
        }
        val rejected = failed("AuthRejected")
        val identity = failed("IdentityChanged")
        val offline = failed("StorageUnreachable")
        failed(null)
        failed("FolderMissing")
        failed("AuthRejected", storage = other)
        val disabled = failed("AuthRejected")
        repo.setJobEnabled(disabled, false)
        val paused = failed("AuthRejected")
        fun pause() {
            registry.tryStart(paused)
            registry.pause(paused)
            registry.finish(paused, null)
        }
        pause()
        suspend fun retriedBy(s: Storage, secret: StorageSecret? = null): Set<Long> {
            retried.clear()
            runCatching { repo.saveStorage(s, secret) }
            return retried.toSet().also { assertEquals(it.size, retried.size) }
        }

        // Renommé seulement, ou mot de passe que le coffre refuse : rien n'est corrigé.
        assertEquals(emptySet<Long>(), retriedBy(nas.copy(name = "Mon NAS")))
        secrets.broken = true
        assertEquals(emptySet<Long>(), retriedBy(nas, typed))
        secrets.broken = false
        assertEquals(setOf(rejected, identity), retriedBy(nas, typed))
        // Autre serveur sans retaper le mot de passe : il manque encore. Avec lui, l'injoignable repart aussi ; la synchro en
        // pause est arrêtée par le changement d'adresse, pas relancée.
        assertEquals(emptySet<Long>(), retriedBy(nas.copy(host = "nas2")))
        assertFalse(registry.isPaused(paused))
        pause()
        assertEquals(setOf(rejected, identity, offline), retriedBy(nas.copy(host = "nas3"), typed))
    }

    @Test
    fun `une synchro attend que les choix soient ecrits, dans l'ordre ou ils ont ete faits`() = runBlocking {
        val (_, jobId) = nasJob()
        val ids = listOf("a", "b", "c").map { db.conflicts().upsert(ConflictEntity(jobId = jobId, path = it, key = it, reason = "ModifiedBothSides", detectedAt = 1)) }
        runGate = CompletableDeferred(Unit)
        /** Garde la base occupée pendant [touches]. */
        suspend fun whileBusy(touches: suspend () -> Unit) {
            val held = CompletableDeferred<Unit>()
            val free = CompletableDeferred<Unit>()
            val busy = scope.launch { db.withWriteTransaction { held.complete(Unit); free.await() } }
            held.await()
            touches()
            delay(200)
            assertNull(lastRequest)
            free.complete(Unit)
            busy.join()
        }
        whileBusy {
            repo.resolveAllConflicts(jobId, ConflictChoice.Local)
            repo.resolveConflict(jobId, ids[1], ConflictChoice.Remote)
            repo.startSync(jobId, fromAnalysis = false)
            repo.stopSync(jobId) // arrêtée avant d'avoir commencé
        }
        waitUntil { db.conflicts().forJob(jobId).map { it.choice } == listOf("Local", "Remote", "Local") }
        delay(100)
        assertNull(lastRequest)
        whileBusy {
            ids.forEach { repo.resolveConflict(jobId, it, null) }
            repo.resolveAllConflicts(jobId, ConflictChoice.Both)
            repo.startSync(jobId, fromAnalysis = false)
        }
        waitUntil { lastRequest != null }
        assertEquals(listOf("Both", "Both", "Both"), choicesAtStart)
    }

    @Test
    fun `supprimer un job attend que sa synchro ait fini d'ecrire, meme si l'ecran se ferme`() = runBlocking {
        val (_, jobId) = nasJob()
        runGate = CompletableDeferred()
        repo.startSync(jobId, fromAnalysis = false)
        waitUntil { runStarted }
        val screen = scope.launch { repo.deleteJob(jobId) }
        delay(50)
        screen.cancel()
        waitUntil { db.jobs().get(jobId) == null }
        delay(400)
        assertEquals(null, endError)
        assertTrue(db.runs().unfinished().isEmpty())
    }

    @Test
    fun `changer les reglages d'un job arrete sa synchro au lieu de la faire echouer`() = runBlocking {
        val (_, jobId) = nasJob()
        runGate = CompletableDeferred()
        repo.startSync(jobId, fromAnalysis = false)
        waitUntil { runStarted }
        val job = db.jobs().get(jobId)!!.toModel()
        repo.saveJob(job.copy(name = "Vacances")) // rien que le moteur lise : la synchro continue
        assertTrue(registry.isRunning(jobId))
        val screen = scope.launch { repo.saveJob(job.copy(filters = Filters(exclude = listOf("*.tmp")))) }
        delay(50)
        screen.cancel() // écran fermé pendant l'attente : la modification n'est pas perdue
        waitUntil { db.jobs().get(jobId)!!.toModel().filters.exclude == listOf("*.tmp") }
        // Les nouveaux réglages ne sont écrits qu'une fois la synchro arrêtée ; elle n'est pas relancée.
        assertFalse(registry.isRunning(jobId))
        delay(100)
        assertFalse(registry.isRunning(jobId))
        assertTrue(db.runs().unfinished().isEmpty())
    }

    @Test
    fun `une synchro finie pendant l'attente d'un changement de reglages garde son bilan`() = runBlocking {
        val (_, jobId) = nasJob()
        runGate = CompletableDeferred()
        repo.startSync(jobId, fromAnalysis = false)
        waitUntil { runStarted }
        // Les mêmes écritures qu'une synchro qui finit juste avant d'être arrêtée.
        beforeRunEnds = {
            db.jobs().setLastRun(jobId, 77, 5_000, 5_000)
            db.jobs().setNextRunAt(jobId, 9_000)
        }
        val job = db.jobs().get(jobId)!!.toModel()
        repo.saveJob(job.copy(filters = Filters(exclude = listOf("*.tmp"))))
        val saved = db.jobs().get(jobId)!!
        assertEquals("*.tmp", saved.excludeGlobs)
        assertEquals(listOf<Long?>(77, 5_000, 5_000, 9_000), listOf(saved.lastRunId, saved.lastRunAt, saved.lastSuccessAt, saved.nextRunAt))
    }

    @Test
    fun `l'echec d'un job rare reste visible apres 2000 synchros d'un autre`() = runBlocking {
        val (_, rare) = nasJob("Rare")
        val (_, busy) = nasJob("Souvent")
        val end = now.minusDays(10).toEpochMs()
        val failed = db.runs().insert(
            RunEntity(jobId = rare, trigger = "Scheduled", state = "Failed", startedAt = end, endedAt = end, failureKind = "Unexpected", failureDetail = "x"),
        )
        db.jobs().setLastRun(rare, failed, end, null)
        repeat(2_001) { db.runs().insert(RunEntity(jobId = busy, trigger = "Scheduled", state = "Success", startedAt = end + it, endedAt = end + 1 + it)) }
        await { repo.history.first { it.size == 2_000 && it.none { e -> e.runId == failed } } }
        assertEquals(JobStatus.Failed, await { repo.jobs.first { l -> l.any { it.lastRunId == failed && it.status != JobStatus.Idle } } }.first { it.id == rare }.status)
        await { repo.dashboard.first { d -> d.alerts.any { it.key.endsWith(":$rare") } } }
        assertEquals(failed, repo.historyEntry(failed)?.runId)
        // Sortie de l'historique (90 jours) : ni échec ni « OK ».
        db.runs().deleteEndedBefore(end + 1)
        await { repo.jobs.first { l -> l.first { it.id == rare }.status == JobStatus.Idle } }
        Unit
    }

    @Test
    fun `une analyse en cours n'est pas doublee, et n'est pas publiee si le stockage a change`() = runBlocking {
        val (nasId, jobId) = nasJob()
        val gate = CompletableDeferred<Unit>()
        analysisGate = gate
        repo.analyze(jobId)
        repo.analyze(jobId)
        waitUntil { analyses.get() > 0 }
        delay(50)
        assertEquals(1, analyses.get())
        val saved = db.storages().get(nasId)!!.toModel()
        repo.saveStorage(saved.copy(host = "autre"))
        gate.complete(Unit)
        delay(200)
        assertTrue(repo.analyses.value.isEmpty())
        // La suivante, sur le nouveau serveur, est bien publiée.
        repo.analyze(jobId)
        await { repo.analyses.first { jobId in it } }
        assertEquals(2, analyses.get())
    }

    @Test
    fun `une synchro finie oublie l'analyse d'avant, et refait celle qui etait en cours`() = runBlocking {
        val (_, jobId) = nasJob()
        analysisGate = CompletableDeferred(Unit)
        repo.analyze(jobId)
        await { repo.analyses.first { jobId in it } }
        fun syncFinished() {
            registry.tryStart(jobId)!!
            registry.finish(jobId, SyncOutcome(1, jobId, RunState.Success))
        }
        syncFinished()
        await { repo.analyses.first { jobId !in it } }
        delay(50)
        assertEquals(1, analyses.get()) // personne ne la demandait
        val gate = CompletableDeferred<Unit>()
        analysisGate = gate
        repo.analyze(jobId)
        waitUntil { analyses.get() == 2 }
        syncFinished()
        waitUntil { analyses.get() == 3 }
        gate.complete(Unit)
        await { repo.analyses.first { jobId in it } }
        Unit
    }

    @Test
    fun `les synchros du mois sont comptees, pas celles d'avant`() = runBlocking {
        val (_, jobId) = nasJob()
        val december = now.minusDays(1).toEpochMs()
        db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Success", startedAt = december, endedAt = december))
        val november = now.minusMonths(1).toEpochMs()
        db.runs().insert(RunEntity(jobId = jobId, trigger = "Manual", state = "Success", startedAt = november, endedAt = november))
        await { repo.runsThisMonth.first { it == 1 } }
        Unit
    }

    private object NoConfig : ConfigTransfer {
        override suspend fun export() = "{}"
        override suspend fun import(json: String) = ImportResult(0, 0, emptyList())
    }

    @Test
    fun `changer le serveur d'un stockage oublie l'etat des jobs qui l'utilisent`() = runBlocking {
        val phone = await { repo.storages.first { it.isNotEmpty() } }.first()
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas", share = "docs"))
        val jobId = repo.saveJob(Job(0, "Docs", remote = Endpoint(nasId, "/"), local = Endpoint(phone.id, "/Documents"), method = SyncMethod.TwoWay))
        db.fileStates().upsert(FileStateEntity(jobId, "a.txt", "a.txt", false, 1, 1, dstSize = 1, dstModified = 1, syncedAt = 1))
        val saved = db.storages().get(nasId)!!.toModel()
        repo.saveStorage(saved.copy(name = "Mon NAS")) // même cible : l'état reste
        assertEquals(1, db.fileStates().forJob(jobId).size)
        repo.saveStorage(saved.copy(share = "autre")) // autre partage : premier passage, rien ne passe pour supprimé
        assertTrue(db.fileStates().forJob(jobId).isEmpty())
    }

    @Test
    fun `nouveau serveur - le dossier qui recoit est cree au premier passage, avec chaque methode d'envoi`() = runBlocking {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.SendMirror, SyncMethod.SendThenDelete)) {
            phoneFiles.write("/DCIM/a.jpg", "A")
            val (nasId, jobId) = nasJob("$method", method)
            assertEquals("$method", RunState.Success, sync(jobId).state)
            // Même serveur, dossier disparu : jamais recréé vide.
            nasFiles.files.clear()
            nasFiles.dirs.removeAll { it != "/" }
            assertEquals("$method", RunFailure.FolderMissing(nasId, "/$method"), sync(jobId).failure)
            repo.saveStorage(db.storages().get(nasId)!!.toModel().let { it.copy(host = it.host + "2") })
            phoneFiles.write("/DCIM/b.jpg", "B")
            assertEquals("$method", RunState.Success, sync(jobId).state)
            assertEquals("$method", "B", nasFiles.read("/$method/b.jpg"))
        }
    }

    /** Un job « Envoyer uniquement » qui a sauvegardé trois fichiers, effacés depuis du téléphone, où il y en a un nouveau. */
    private suspend fun savedThenEmptied(): Long {
        repeat(3) { phoneFiles.write("/DCIM/f$it.jpg", "F$it") }
        val (_, jobId) = nasJob()
        assertEquals(RunState.Success, sync(jobId).state)
        phoneFiles.files.clear()
        assertEquals(RunState.Success, sync(jobId).state)
        phoneFiles.write("/DCIM/neuf.jpg", "N")
        return jobId
    }

    private suspend fun setMethod(jobId: Long, method: SyncMethod) {
        repo.saveJob(db.jobs().get(jobId)!!.toModel().copy(method = method))
    }

    private fun saved() = nasFiles.files.keys.filter { it.startsWith("/Photos/f") }.size

    @Test
    fun `d'Envoyer uniquement a une methode qui supprime - rien n'est supprime avant de l'avoir montre dans l'Analyse`() = runBlocking {
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendMirror)) {
            val jobId = savedThenEmptied()
            setMethod(jobId, method)
            repeat(2) {
                for (trigger in RunTrigger.entries) {
                    val out = sync(jobId, trigger)
                    assertEquals("$method", RunState.Failed, out.state)
                    assertTrue("${out.failure}", out.failure.needsDeletionReview)
                    val guard = (out.failure as RunFailure.Unexpected).guard as RunFailure.Guard.MassDeletion
                    assertEquals(3 to false, guard.count to guard.onPhone)
                }
                // Un autre réglage enregistré entre-temps n'y change rien.
                repo.saveJob(db.jobs().get(jobId)!!.toModel().copy(name = "Autre nom"))
            }
            assertEquals(3, saved())

            repo.analyze(jobId)
            waitUntil { jobId in repo.analyses.value }
            val analysis = repo.analyses.value.getValue(jobId)
            assertEquals(3, analysis.deletionCount(Side.Remote))
            assertEquals("ceux du plan, avec leur taille", 3, analysis.deletions(Side.Remote).count { nasFiles.read("/Photos/${it.path}")?.length?.toLong() == it.sizeBytes })
            repo.startSync(jobId, fromAnalysis = true)
            waitUntil { saved() == 0 && !registry.isRunning(jobId) }
            // C'est vu une fois pour toutes : les suivantes sont des suppressions ordinaires de cette méthode.
            phoneFiles.write("/DCIM/autre.jpg", "A")
            assertEquals(RunState.Success, sync(jobId).state)
            phoneFiles.files.remove("/DCIM/neuf.jpg")
            assertEquals("$method", RunState.Success, sync(jobId).state)
            assertEquals(null, nasFiles.read("/Photos/neuf.jpg"))
            repo.deleteJob(jobId)
            nasFiles.files.clear()
            phoneFiles.files.clear()
        }
    }

    @Test
    fun `d'Envoyer puis supprimer a Envoi miroir - les fichiers deja ranges sur le NAS ne partent pas sans etre montres`() = runBlocking {
        repeat(3) { phoneFiles.write("/DCIM/f$it.jpg", "F$it") }
        val (_, jobId) = nasJob(method = SyncMethod.SendThenDelete)
        assertEquals(RunState.Success, sync(jobId).state)
        assertEquals(3, saved())
        assertTrue(phoneFiles.files.keys.none { it.endsWith(".jpg") })
        // Un fichier présent des deux côtés : la garde « tout un côté » ne suffirait pas.
        phoneFiles.write("/DCIM/neuf.jpg", "N")
        nasFiles.write("/Photos/neuf.jpg", "N")

        setMethod(jobId, SyncMethod.SendMirror)
        val out = sync(jobId)
        assertEquals(RunState.Failed, out.state)
        assertTrue("${out.failure}", out.failure.needsDeletionReview)
        assertEquals(3, saved())
    }

    @Test
    fun `methode changee puis premiere synchro sans suppression - la suite est ordinaire`() = runBlocking {
        repeat(3) { phoneFiles.write("/DCIM/f$it.jpg", "F$it") }
        val (_, jobId) = nasJob()
        sync(jobId)
        setMethod(jobId, SyncMethod.TwoWay)
        assertEquals(RunState.Success, sync(jobId).state)
        phoneFiles.files.remove("/DCIM/f0.jpg")
        assertEquals(RunState.Success, sync(jobId).state)
        assertEquals(2, saved())
    }

    @Test
    fun `methode changee, un dossier illisible - ce qu'il cache reste a montrer, et une seule confirmation suffit`() = runBlocking {
        repeat(3) { phoneFiles.write("/DCIM/d/f$it.jpg", "F$it") }
        phoneFiles.write("/DCIM/a.jpg", "A")
        val (_, jobId) = nasJob()
        sync(jobId)
        phoneFiles.files.keys.removeAll { it.startsWith("/DCIM/d/") }
        phoneFiles.dirs -= "/DCIM/d"
        sync(jobId)
        fun hidden() { nasFiles.failNext["/Photos/d"] = StorageError.AccessDenied("/Photos/d") }

        setMethod(jobId, SyncMethod.SendMirror)
        hidden()
        assertEquals(RunState.Partial, sync(jobId).state)
        assertTrue(sync(jobId).failure.needsDeletionReview)
        assertEquals(3, nasFiles.files.keys.count { it.startsWith("/Photos/d/") })

        nasFiles.write("/Photos/seul.jpg", "S")
        hidden()
        repo.analyze(jobId)
        waitUntil { jobId in repo.analyses.value }
        repo.startSync(jobId, fromAnalysis = true)
        waitUntil { nasFiles.read("/Photos/seul.jpg") == null && !registry.isRunning(jobId) }
        nasFiles.write("/Photos/seul.jpg", "S")
        hidden()
        assertEquals(RunState.Partial, sync(jobId).state)
        assertEquals(null, nasFiles.read("/Photos/seul.jpg"))
    }

    @Test
    fun `methode changee, une Analyse sans suppression a montrer - la confirmer ne vaut pas pour ce qu'elle n'a pas lu`() = runBlocking {
        repeat(3) { phoneFiles.write("/DCIM/d/f$it.jpg", "F$it") }
        phoneFiles.write("/DCIM/a.jpg", "A")
        val (_, jobId) = nasJob()
        sync(jobId)
        phoneFiles.files.keys.removeAll { it.startsWith("/DCIM/d/") }
        phoneFiles.dirs -= "/DCIM/d"
        sync(jobId)
        setMethod(jobId, SyncMethod.SendMirror)
        phoneFiles.write("/DCIM/neuf.jpg", "N")
        nasFiles.failNext["/Photos/d"] = StorageError.AccessDenied("/Photos/d")
        repo.analyze(jobId)
        waitUntil { jobId in repo.analyses.value }
        assertEquals(0, repo.analyses.value.getValue(jobId).deletionCount(Side.Remote))
        repo.startSync(jobId, fromAnalysis = true)
        waitUntil { nasFiles.read("/Photos/neuf.jpg") == "N" && !registry.isRunning(jobId) }
        val next = sync(jobId)
        assertTrue("$next", next.failure.needsDeletionReview)
        assertEquals(3, nasFiles.files.keys.count { it.startsWith("/Photos/d/") })
    }

    @Test
    fun `methode changee, suppressions confirmees puis arretees - le reste est redemande, sauf si c'est le systeme qui a coupe`() = runBlocking {
        for (reason in StopReason.entries) {
            val jobId = savedThenEmptied()
            setMethod(jobId, SyncMethod.SendMirror)
            val plan = engine.analyze(jobId).copy(deletionsConfirmed = true)
            val control = RunControl()
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val me = coroutineContext.job
                    engine.run(SyncRequest(jobId, RunTrigger.Manual, plan), control) { p ->
                        if (p.deletedFiles == 1) {
                            control.requestStop(reason)
                            me.cancel()
                        }
                    }
                }
            }
            assertEquals("$reason", 2, saved())
            val next = sync(jobId)
            if (reason == StopReason.User) {
                assertTrue("$next", next.failure.needsDeletionReview)
                assertEquals(2, saved())
            } else {
                assertEquals("$next", RunState.Success, next.state)
                assertEquals(0, saved())
            }
            repo.deleteJob(jobId)
            nasFiles.files.clear()
            phoneFiles.files.clear()
        }
    }

    /** Autre adresse pour le même NAS : l'état est oublié, pas la promesse de montrer les suppressions, dans les deux ordres. */
    @Test
    fun `methode changee et adresse du stockage changee - les suppressions restent a montrer`() = runBlocking {
        for (methodFirst in listOf(true, false)) {
            val jobId = savedThenEmptied()
            nasFiles.write("/Photos/neuf.jpg", "N") // des deux côtés : la garde « tout un côté » ne suffirait pas
            suspend fun move() {
                val nas = db.storages().get(db.jobs().get(jobId)!!.remoteStorageId)!!.toModel()
                repo.saveStorage(nas.copy(host = nas.host + "2"))
            }
            if (!methodFirst) move()
            setMethod(jobId, SyncMethod.SendMirror)
            if (methodFirst) move()
            val out = sync(jobId)
            assertTrue("methodFirst=$methodFirst $out", out.failure.needsDeletionReview)
            assertEquals(3, saved())
            repo.deleteJob(jobId)
            nasFiles.files.clear()
            phoneFiles.files.clear()
        }
    }

    @Test
    fun `methode changee, suppressions confirmees, coupees, reprises puis arretees - le reste est redemande`() = runBlocking {
        val jobId = savedThenEmptied()
        setMethod(jobId, SyncMethod.SendMirror)
        suspend fun cut(request: SyncRequest, reason: StopReason, after: Int) {
            val control = RunControl()
            coroutineScope {
                launch(start = CoroutineStart.UNDISPATCHED) {
                    val me = coroutineContext.job
                    engine.run(request, control) { p ->
                        if (saved() == after) {
                            control.requestStop(reason)
                            me.cancel()
                        }
                    }
                }
            }
        }
        cut(SyncRequest(jobId, RunTrigger.Manual, engine.analyze(jobId).copy(deletionsConfirmed = true)), StopReason.entries.first { it != StopReason.User }, after = 2)
        assertEquals(2, saved())
        cut(SyncRequest(jobId, RunTrigger.Resume), StopReason.User, after = 1)
        assertEquals(1, saved())
        assertTrue(sync(jobId).failure.needsDeletionReview)
        assertEquals(1, saved())
    }

    @Test
    fun `methode changee pendant la fin d'une synchro - la suppression reste a montrer`() = runBlocking {
        val jobId = savedThenEmptied()
        // Enregistré au tout dernier moment, quand le moteur ne relit plus les réglages.
        var saved = false
        val out = engine.run(SyncRequest(jobId, RunTrigger.Scheduled), RunControl()) { p ->
            if (p.phase == com.allsync.sync.SyncPhase.Finalizing && !saved) {
                saved = true
                runBlocking { setMethod(jobId, SyncMethod.SendMirror) }
            }
        }
        assertTrue("jamais enregistré", saved)
        assertEquals(RunState.Success, out.state)
        val next = sync(jobId)
        assertTrue("$next", next.failure.needsDeletionReview)
        assertEquals(3, saved())
    }

    @Test
    fun `methode changee - un dossier disparu n'est pas recree, meme si la methode change encore`() = runBlocking {
        val jobId = savedThenEmptied()
        nasFiles.files.clear()
        nasFiles.dirs.removeAll { it != "/" }
        for (method in listOf(SyncMethod.TwoWay, SyncMethod.SendThenDelete, SyncMethod.SendMirror)) {
            setMethod(jobId, method)
            assertTrue("$method", sync(jobId).failure is RunFailure.FolderMissing)
            assertFalse("/Photos" in nasFiles.dirs)
        }
        assertEquals("N", phoneFiles.read("/DCIM/neuf.jpg"))
    }

    @Test
    fun `le mot de passe garde n'est jamais donne a un autre serveur`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } }
        val old = StorageSecret.Password("secret".toCharArray())
        val nas = Storage(0, StorageType.FTP, "NAS", host = "nas", port = 21, username = "moi", secure = true, auth = StorageAuth.Password)
        val id = repo.saveStorage(nas, old)
        suspend fun saved() = db.storages().get(id)!!.toModel()
        // Même serveur : le coffre sert encore.
        for (s in listOf(saved().copy(host = " NAS "), saved().copy(port = 2121), saved().copy(share = "x"), saved().copy(name = "Autre nom"))) {
            assertTrue("$s", repo.testStorage(s) is StorageTestResult.Ok)
        }
        repo.saveStorage(saved().copy(name = "Mon NAS", port = 2121))
        assertEquals(old, secrets.get(id))
        val others = listOf(saved().copy(host = "pirate"), saved().copy(type = StorageType.SFTP), saved().copy(secure = false))
        for (s in others) {
            assertEquals("$s", StorageTestResult.RetypeSecret, repo.testStorage(s))
            assertTrue("$s", repo.testStorage(s, StorageSecret.Password("autre".toCharArray())) is StorageTestResult.Ok)
        }
        assertEquals(old, secrets.get(id)) // tester n'efface rien
        for (s in others) {
            secrets.put(id, old)
            db.storages().upsert(nas.copy(id = id).toEntity(null, 1, 1))
            repo.saveStorage(s)
            assertNull("$s", secrets.get(id))
        }
        // Avec le mot de passe retapé : c'est lui qui est gardé.
        val typed = StorageSecret.Password("nouveau".toCharArray())
        repo.saveStorage(saved().copy(host = "nas2"), typed)
        assertEquals(typed, secrets.get(id))
    }

    @Test
    fun `SFTP a une nouvelle adresse garde l'empreinte acceptee`() = runBlocking {
        val nas = Storage(0, StorageType.SFTP, "NAS", host = "nas", username = "moi", auth = StorageAuth.Password, pinnedFingerprint = "SHA256:abc")
        val id = repo.saveStorage(nas, StorageSecret.Password("a".toCharArray()))
        val edited = db.storages().get(id)!!.toModel().copy(host = "nas2", pinnedFingerprint = null)
        repo.saveStorage(edited, StorageSecret.Password("a".toCharArray()))
        assertEquals("SHA256:abc", db.storages().get(id)!!.pinnedFingerprint)
        // Un autre type n'hérite pas de l'empreinte d'une clé SSH.
        repo.saveStorage(edited.copy(type = StorageType.WEBDAV), StorageSecret.Password("a".toCharArray()))
        assertNull(db.storages().get(id)!!.pinnedFingerprint)
    }

    @Test
    fun `tester une modification pas enregistree ne remet pas le stockage en ligne`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } } // le téléphone d'abord : le NAS doit avoir l'id 2
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        waitUntil { db.storages().get(nasId)!!.status == "Online" } // la vérification faite à l'enregistrement
        db.storages().markFailed(nasId, 1, "Offline", "Unreachable")
        val saved = db.storages().get(nasId)!!.toModel()
        repo.testStorage(saved.copy(host = "autre-nas"), null)
        assertEquals("Offline", db.storages().get(nasId)!!.status)
        repo.testStorage(saved, null) // le stockage enregistré lui-même : oui
        assertEquals("Online", db.storages().get(nasId)!!.status)
    }

    // ---- Chiffrement --------------------------------------------------------------------------------------------------

    private fun typed(password: String) = StorageSecret.Password(password.toCharArray())

    private suspend fun kept(jobId: Long) = secrets.jobPassword(jobId)?.value?.concatToString()

    /** Le job [jobId] tel qu'enregistré, avec [change]. */
    private suspend fun edit(jobId: Long, password: StorageSecret.Password? = null, change: (Job) -> Job = { it }) =
        repo.saveJob(change(db.jobs().get(jobId)!!.toModel()), password)

    private fun Job.encrypted(on: Boolean = true) = copy(options = options.copy(encrypt = on))

    private suspend fun encryptedJob(password: String = "mot de passe"): Long {
        val (nasId, phoneId) = nasJob()
        val job = Job(
            id = 0, name = "Coffre", remote = Endpoint(nasId, "/Coffre"), local = Endpoint(phoneId, "/Photos"), method = SyncMethod.TwoWay,
        ).encrypted()
        return repo.saveJob(job, typed(password))
    }

    private suspend fun synced(jobId: Long) {
        db.jobs().setLastSuccessAt(jobId, 5_000)
        db.fileStates().upsertAll(listOf(FileStateEntity(jobId, "a.jpg", "a.jpg", isDirectory = false, srcSize = 1, srcModified = 1, dstSize = 1, dstModified = 1, syncedAt = 1)))
    }

    @Test
    fun `job chiffre - mot de passe dans le coffre, copie a la duplication, oublie avec le job`() = runBlocking {
        val id = encryptedJob()
        assertEquals("mot de passe", kept(id))
        assertTrue(db.jobs().get(id)!!.encrypt)
        val copy = repo.duplicateJob(id, "Coffre (copie)")
        assertEquals("mot de passe", kept(copy))
        db.jobs().get(copy)!!.let { assertTrue(it.encrypt && !it.enabled && it.lastRunId == null) }
        repo.deleteJob(id)
        assertNull(kept(id))
        assertEquals("mot de passe", kept(copy))
    }

    @Test
    fun `job chiffre - jamais enregistre sans mot de passe, ni si le coffre le refuse`() = runBlocking {
        val id = encryptedJob()
        val job = db.jobs().get(id)!!.toModel()
        val count = db.jobs().all().size
        assertTrue(runCatching { repo.saveJob(job.copy(id = 0)) }.isFailure)
        secrets.broken = true
        assertTrue(runCatching { repo.saveJob(job.copy(id = 0), typed("autre chose")) }.exceptionOrNull() is EncryptionPasswordNotSavedException)
        assertTrue(runCatching { edit(id, typed("autre chose")) { it.copy(name = "Autre") } }.exceptionOrNull() is EncryptionPasswordNotSavedException)
        assertTrue(runCatching { repo.duplicateJob(id, "copie") }.exceptionOrNull() is EncryptionPasswordNotSavedException)
        secrets.broken = false
        assertEquals(count, db.jobs().all().size)
        assertEquals("Coffre", db.jobs().get(id)!!.name)
        assertEquals("mot de passe", kept(id))
    }

    @Test
    fun `activer le chiffrement - autre dossier exige si le job a deja synchronise`() = runBlocking {
        val id = encryptedJob()
        edit(id) { it.encrypted(false).copy(remote = it.remote.copy(path = "/Clair")) }
        assertFalse(db.jobs().get(id)!!.encrypt)
        assertNull("le mot de passe part avec le chiffrement", kept(id))

        synced(id)
        for (path in listOf("/Clair", "/Clair/sous", "/", "/clair")) {
            val e = runCatching { edit(id, typed("mot de passe")) { it.encrypted().copy(remote = it.remote.copy(path = path)) } }
            assertTrue(path, e.exceptionOrNull() is EncryptedFolderChangeException)
        }
        assertFalse(db.jobs().get(id)!!.encrypt)
        assertNull(kept(id))
        assertEquals("rien n'est oublié", 1, db.fileStates().forJob(id).size)

        edit(id, typed("mot de passe")) { it.encrypted().copy(remote = it.remote.copy(path = "/Clair 2")) }
        assertTrue(db.jobs().get(id)!!.encrypt)
        assertEquals("mot de passe", kept(id))
        assertTrue(db.fileStates().forJob(id).isEmpty())
        assertNull(db.jobs().get(id)!!.lastSuccessAt)
    }

    @Test
    fun `desactiver le chiffrement - toujours un autre dossier`() = runBlocking {
        val id = encryptedJob()
        assertTrue(runCatching { edit(id) { it.encrypted(false) } }.exceptionOrNull() is EncryptedFolderChangeException)
        assertTrue(db.jobs().get(id)!!.encrypt)
        assertEquals("mot de passe", kept(id))
        // Ni avec le mot de passe perdu.
        secrets.deleteJobPassword(id)
        assertTrue(runCatching { edit(id) { it.encrypted(false) } }.exceptionOrNull() is EncryptedFolderChangeException)
    }

    @Test
    fun `changer de mot de passe - un autre endroit, sauf s'il est le meme ou s'il manquait`() = runBlocking {
        val id = encryptedJob()
        synced(id)
        val unfinished = db.runs().insert(RunEntity(jobId = id, trigger = "Manual", state = "Interrupted", startedAt = 1))
        // Le même, retapé : rien n'est oublié.
        edit(id, typed("mot de passe")) { it.copy(name = "Renommé") }
        assertEquals(1, db.fileStates().forJob(id).size)
        assertEquals("Interrupted", db.runs().get(unfinished)!!.state)

        assertTrue(runCatching { edit(id, typed("un nouveau")) }.exceptionOrNull() is EncryptedFolderChangeException)
        assertEquals("mot de passe", kept(id))
        edit(id, typed("un nouveau")) { it.copy(remote = it.remote.copy(path = "/Coffre 2")) }
        assertEquals("un nouveau", kept(id))
        assertTrue(db.fileStates().forJob(id).isEmpty())
        assertEquals("la synchro coupée ne se reprend pas", "Cancelled", db.runs().get(unfinished)!!.state)

        // Absent du coffre : il se retape sans changer de dossier, et la première synchro repart de zéro.
        synced(id)
        secrets.deleteJobPassword(id)
        edit(id) { it.copy(name = "Encore") }
        edit(id, typed("un nouveau"))
        assertEquals("un nouveau", kept(id))
        assertTrue(db.fileStates().forJob(id).isEmpty())
        // Mal retapé puis corrigé : pas de dossier à changer, rien n'a été copié avec le faux.
        put("le bon", "/Coffre 2")
        edit(id, typed("le bon"))
        assertEquals("le bon", kept(id))
    }

    /** Un fichier chiffré avec [password] dans le dossier distant [folder]. */
    private suspend fun put(password: String, folder: String = "/Coffre") {
        nasFiles.client().mkdirs(folder)
        CryptStorageClient(nasFiles.client(), folder, CryptKeys.derive(password.toCharArray())).upload("$folder/a.jpg", "photo".byteInputStream(), 5)
    }

    /** Changer de mot de passe est refusé, et l'ancien reste dans le coffre. */
    private suspend fun assertPasswordKept(id: Long, unverified: Boolean = false) {
        val e = runCatching { edit(id, typed("un nouveau")) }.exceptionOrNull()
        assertTrue("$e", e is EncryptedFolderChangeException)
        assertEquals(unverified, (e as EncryptedFolderChangeException).unverified)
        assertEquals("mot de passe", kept(id))
    }

    @Test
    fun `changer de mot de passe - jamais sur des fichiers chiffres, meme quand l'etat du job est oublie`() = runBlocking {
        val id = encryptedJob()
        put("mot de passe")
        // 1. L'adresse du NAS a changé.
        synced(id)
        val nas = db.storages().get(db.jobs().get(id)!!.remoteStorageId)!!.toModel()
        repo.saveStorage(nas.copy(host = "192.168.1.9"))
        assertNull(db.jobs().get(id)!!.lastSuccessAt)
        assertPasswordKept(id)
        // 2. Le dossier du téléphone a changé.
        synced(id)
        edit(id) { it.copy(local = it.local.copy(path = "/Autres photos")) }
        assertTrue(db.fileStates().forJob(id).isEmpty())
        assertPasswordKept(id)
        // 3. « Envoyer puis supprimer », coupé à sa première synchro : aucun état.
        edit(id) { it.copy(method = SyncMethod.SendThenDelete) }
        db.runs().insert(RunEntity(jobId = id, trigger = "Manual", state = "Interrupted", startedAt = 1, sent = 500))
        assertPasswordKept(id)
        // 4. La méthode supprime maintenant, ses suppressions sont à revoir.
        db.jobs().setLastSuccessAt(id, DELETIONS_TO_REVIEW)
        assertPasswordKept(id)
        // Un autre dossier : accepté.
        edit(id, typed("un nouveau")) { it.copy(remote = it.remote.copy(path = "/Coffre 2")) }
        assertEquals("un nouveau", kept(id))
    }

    @Test
    fun `changer de mot de passe - garde si le dossier ne peut pas etre relu`() = runBlocking {
        val id = encryptedJob()
        connectError = StorageError.Unreachable("nas")
        assertPasswordKept(id, unverified = true)
        connectError = null
        // Une synchro a pu écrire, et le dossier n'est plus là : disque débranché.
        val run = db.runs().insert(RunEntity(jobId = id, trigger = "Manual", state = "Failed", startedAt = 1, doneFiles = 3))
        assertPasswordKept(id, unverified = true)
        nasFiles.client().mkdirs("/Coffre")
        assertPasswordKept(id, unverified = true)
        // Échouée avant le premier fichier, elle n'a rien écrit : une faute de frappe se corrige.
        db.runs().upsert(db.runs().get(run)!!.copy(doneFiles = 0))
        edit(id, typed("un nouveau"))
        assertEquals("un nouveau", kept(id))
    }

    @Test
    fun `changer de mot de passe - refuse si une synchro commencee pendant la verification a rempli le dossier`() = runBlocking {
        val id = encryptedJob()
        waitUntil { db.storages().get(db.jobs().get(id)!!.remoteStorageId)!!.status == "Online" }
        put("ni l'un ni l'autre")
        runGate = CompletableDeferred()
        beforeRunEnds = { put("mot de passe") }
        connectGate = {
            if (!runStarted) {
                repo.startSync(id)
                waitUntil { runStarted }
            }
        }
        assertPasswordKept(id)
        assertTrue(runStarted)
    }

    @Test
    fun `mot de passe manquant - dit sur le job, jusqu'a ce qu'il soit saisi`() = runBlocking {
        val id = encryptedJob()
        waitUntil { repo.job(id)?.encryptionPasswordMissing == false }
        val copy = db.jobs().insert(db.jobs().get(id)!!.copy(id = 0, name = "Importé"))
        waitUntil { repo.job(copy)?.encryptionPasswordMissing == true }
        edit(copy, typed("mot de passe"))
        waitUntil { repo.job(copy)?.encryptionPasswordMissing == false }
        assertFalse(repo.job(id)!!.encryptionPasswordMissing)
    }
}
