package com.allsync.sync

import android.app.Application
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.RunEntity
import com.allsync.data.db.StorageEntity
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.SyncMethod
import com.allsync.storage.RemoteEntry
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageSecret
import com.allsync.testing.MemoryStorage
import java.io.InputStream
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Banc du moteur : Room en mémoire (Robolectric), deux [MemoryStorage] (1 = dossier local « téléphone », rangé en
 * source par le moteur ; 2 = dossier distant « NAS », rangé en destination), horloge figée, nouveaux essais sans attente. Les clients passent par [Hooks] pour simuler pannes et coupures.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
abstract class EngineTestBase {
    protected var now = 1_766_250_000_000L
    protected lateinit var db: AllSyncDatabase
    protected lateinit var src: MemoryStorage
    protected lateinit var dst: MemoryStorage
    protected lateinit var engine: DefaultSyncEngine
    protected val hooks = Hooks()

    /** Mot de passe de chiffrement que donne le coffre, pour un job avec `encrypt`. */
    @Volatile protected var encryptionPassword: String? = null

    protected open fun sourceCaps() = StorageCapabilities(atomicReplace = true, resumeWrite = true)
    protected open fun destinationCaps() = StorageCapabilities(atomicReplace = true, resumeWrite = true)

    @Before
    fun setUpBase() {
        db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        src = MemoryStorage(sourceCaps())
        dst = MemoryStorage(destinationCaps())
        rebuildEngine()
        runBlocking {
            db.storages().insert(StorageEntity(id = 1, type = "PHONE", name = "Téléphone", auth = "None"))
            db.storages().insert(StorageEntity(id = 2, type = "SMB", name = "NAS", host = "nas", auth = "Password"))
        }
        mkdir(src, "/Photos")
        mkdir(dst, "/Backup")
    }

    /** [transfers] : 1 pour un test où l'ordre des fichiers compte. */
    protected fun rebuildEngine(transfers: Int = 3) {
        engine = DefaultSyncEngine(db, HookedFactory(mapOf(1L to src, 2L to dst), hooks), { now }, listOf(0L, 0L), maxTransfers = transfers, encryptionPassword = { encryptionPassword?.toCharArray() })
    }

    @After
    fun tearDownBase() {
        db.close()
    }

    protected fun mkdir(storage: MemoryStorage, path: String) = runBlocking { storage.client().mkdirs(path) }

    protected fun job(
        method: SyncMethod,
        policy: ConflictPolicy = ConflictPolicy.Ask,
        include: String = "",
        exclude: String = "",
        keepVersions: Int = 5,
        compareByHash: Boolean = false,
        sourcePath: String = "/Photos",
        destinationPath: String = "/Backup",
        encrypt: Boolean = false,
    ): Long = runBlocking {
        db.jobs().insert(
            JobEntity(
                name = "Job", localStorageId = 1, localPath = sourcePath, remoteStorageId = 2,
                remotePath = destinationPath, method = method.name, includeGlobs = include, excludeGlobs = exclude,
                conflictPolicy = policy.name, keepVersions = keepVersions, compareByHash = compareByHash,
                encrypt = encrypt,
            ),
        )
    }

    protected fun sync(
        jobId: Long,
        trigger: RunTrigger = RunTrigger.Manual,
        plan: SyncPlan? = null,
        control: RunControl = RunControl(),
        listener: SyncListener = SyncListener.None,
    ): SyncOutcome = runBlocking { withTimeout(20_000) { engine.run(SyncRequest(jobId, trigger, plan), control, listener) } }

    protected fun analyze(jobId: Long): SyncPlan = runBlocking { withTimeout(20_000) { engine.analyze(jobId) } }

    protected fun run(id: Long): RunEntity = runBlocking { db.runs().get(id)!! }

    protected fun conflicts(jobId: Long) = runBlocking { db.conflicts().forJob(jobId) }

    protected fun states(jobId: Long) = runBlocking { db.fileStates().forJob(jobId) }

    /** Contenu des fichiers d'un stockage sous [root] (hors `.allsync`), chemin relatif → texte. */
    protected fun tree(storage: MemoryStorage, root: String): Map<String, String> {
        val prefix = (if (storage.capabilities.caseInsensitive) root.lowercase() else root) + "/"
        return storage.files.filterKeys { it.startsWith(prefix) && !it.contains("/.allsync/") }
            .map { (k, v) -> k.removePrefix(prefix) to v.bytes.decodeToString() }.toMap()
    }

    protected fun versions(storage: MemoryStorage, root: String): List<String> {
        val prefix = "$root/.allsync/versions/"
        return storage.files.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }.sorted()
    }

    protected fun mtime(storage: MemoryStorage, path: String): Long = storage.files[path]!!.modifiedAt
}

/** Points d'accroche des clients de test. */
class Hooks {
    /** Appelé à la place de `upload` ; null = comportement normal. */
    @Volatile var upload: (suspend (StorageClient, String, InputStream, Long, Boolean) -> Unit)? = null

    /** Appelé avant `delete` ; peut lever une erreur pour simuler une panne ou une coupure. */
    @Volatile var delete: (suspend (String) -> Unit)? = null

    /** Appelé avant `list` ; peut lever une erreur ou changer le stockage pendant le parcours. */
    @Volatile var list: ((String) -> Unit)? = null

    /** Décalages demandés à `openRead`, par chemin. */
    val reads = CopyOnWriteArrayList<Pair<String, Long>>()
}

class HookedFactory(private val storages: Map<Long, MemoryStorage>, private val hooks: Hooks) : StorageClientFactory {
    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient =
        Hooked(storages.getValue(storage.id).client(), hooks)
}

private class Hooked(private val d: StorageClient, private val hooks: Hooks) : StorageClient by d {
    override suspend fun openRead(path: String, offset: Long): InputStream {
        hooks.reads += path to offset
        return d.openRead(path, offset)
    }

    override suspend fun list(path: String): List<RemoteEntry> {
        hooks.list?.invoke(path)
        return d.list(path)
    }

    override suspend fun delete(path: String) {
        hooks.delete?.invoke(path)
        d.delete(path)
    }

    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) {
        val h = hooks.upload
        // Comme les vrais clients : la lecture de la source est bloquante.
        withContext(Dispatchers.IO) {
            if (h != null) h(d, path, source, length, append) else d.upload(path, source, length, append, onProgress)
        }
    }
}
