package com.allsync.data

import org.robolectric.RuntimeEnvironment
import android.app.Application
import com.allsync.data.config.ConfigTransfer
import com.allsync.data.config.ImportResult
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.FileStateEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.toEpochMs
import com.allsync.data.db.toModel
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Job
import com.allsync.data.model.JobStatus
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.discovery.DeviceDiscovery
import com.allsync.exec.InProcessSyncLauncher
import com.allsync.exec.RunRegistry
import com.allsync.exec.SyncNotifier
import com.allsync.exec.SyncRunner
import com.allsync.exec.SyncScheduler
import com.allsync.secrets.InMemorySecretStore
import com.allsync.storage.StorageSecret
import com.allsync.sync.DefaultSyncEngine
import com.allsync.system.SystemStatus
import com.allsync.testing.MemoryStorage
import com.allsync.testing.MemoryStorageClientFactory
import java.time.LocalDateTime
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
    private val now = LocalDateTime.of(2026, 12, 20, 21, 30)
    private lateinit var scope: CoroutineScope
    private lateinit var db: AllSyncDatabase
    private lateinit var repo: RealRepository
    private val secrets = InMemorySecretStore()
    private val nasFiles = MemoryStorage()

    @Before
    fun setUp() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        val clients = MemoryStorageClientFactory(mapOf(2L to nasFiles))
        val registry = RunRegistry()
        val engine = DefaultSyncEngine(db, clients)
        val runner = SyncRunner(engine, registry, SyncNotifier.None)
        repo = RealRepository(
            scope = scope, db = db, secrets = secrets, clients = clients, engine = engine, registry = registry,
            launcher = InProcessSyncLauncher(scope, runner, registry), scheduler = SyncScheduler.None,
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
        val job = await { repo.jobs.first { it.firstOrNull()?.lastRunId == runId } }.single()
        assertEquals(JobStatus.Ok, job.status)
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
    fun `tester une modification pas enregistree ne remet pas le stockage en ligne`() = runBlocking {
        await { repo.storages.first { it.isNotEmpty() } } // le téléphone d'abord : le NAS doit avoir l'id 2
        val nasId = repo.saveStorage(Storage(0, StorageType.SMB, "NAS", host = "nas"))
        db.storages().markFailed(nasId, 1, "Offline", "Unreachable")
        val saved = db.storages().get(nasId)!!.toModel()
        repo.testStorage(saved.copy(host = "autre-nas"), null)
        assertEquals("Offline", db.storages().get(nasId)!!.status)
        repo.testStorage(saved, null) // le stockage enregistré lui-même : oui
        assertEquals("Online", db.storages().get(nasId)!!.status)
    }
}
