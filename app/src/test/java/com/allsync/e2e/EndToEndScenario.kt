package com.allsync.e2e

import android.app.Application
import com.allsync.data.RealRepository
import com.allsync.data.config.ConfigTransfer
import com.allsync.data.config.ImportResult
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.runState
import com.allsync.data.db.toModel
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictPolicy
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Job
import com.allsync.data.model.JobOptions
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.Side
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.Triggers
import com.allsync.discovery.DeviceDiscovery
import com.allsync.exec.InProcessSyncLauncher
import com.allsync.exec.RunRegistry
import com.allsync.exec.SyncNotifier
import com.allsync.exec.SyncRunner
import com.allsync.exec.SyncScheduler
import com.allsync.secrets.InMemorySecretStore
import com.allsync.storage.DefaultStorageClientFactory
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageSecret
import com.allsync.storage.crypt.CryptKeys
import com.allsync.storage.crypt.CryptStorageClient
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.RunControl
import com.allsync.sync.RunState
import com.allsync.sync.StopReason
import com.allsync.sync.SyncRequest
import com.allsync.system.SystemStatus
import com.allsync.data.model.RunTrigger
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Bout en bout : un vrai job, du dossier « Téléphone » (un dossier temporaire servi par le vrai client local) vers un
 * vrai serveur, à travers RealRepository + Room + DefaultSyncEngine + le vrai client du protocole. Chaque sous-classe
 * fournit le serveur ([remoteStorage]) ; les scénarios sont les mêmes pour tous les protocoles.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
abstract class EndToEndScenario {
    /** Le stockage distant à enregistrer (sans id) et son secret. */
    protected abstract fun remoteStorage(): Pair<Storage, StorageSecret?>

    /** Dossier du job sur le serveur (vide ou absent). */
    protected open val remoteFolder: String = "/AllSync"

    /** Le job est chiffré sur le stockage : tout ce qui est lu ou écrit ici côté serveur passe par le même chiffrement. */
    protected open val encrypted: Boolean = false

    /** Appelé à la fin de chaque scénario chiffré, avec le mot de passe, avant que le serveur soit vidé. */
    protected open fun checkEncryptedServer(password: String) {}

    protected open fun stopServer() {}

    private lateinit var scope: CoroutineScope
    private lateinit var db: AllSyncDatabase
    private lateinit var repo: RealRepository
    private lateinit var registry: RunRegistry
    private lateinit var engine: DefaultSyncEngine
    private lateinit var clients: DefaultStorageClientFactory
    private lateinit var phoneRoot: File
    private val secrets = InMemorySecretStore()
    private var remoteId = 0L
    private var phoneId = 0L

    @Before
    fun setUp() {
        phoneRoot = Files.createTempDirectory("allsync-phone").toFile()
        File(phoneRoot, "DCIM").mkdirs()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        clients = DefaultStorageClientFactory(secrets, phoneRoot = { phoneRoot }, hasAllFilesAccess = { true })
        registry = RunRegistry()
        engine = DefaultSyncEngine(db, clients, retryDelaysMs = listOf(50, 100), encryptionPassword = { secrets.jobPassword(it)?.value })
        val runner = SyncRunner(engine, registry, SyncNotifier.None)
        repo = RealRepository(
            scope = scope, db = db, secrets = secrets, clients = clients, engine = engine, registry = registry,
            launcher = InProcessSyncLauncher(scope, runner, registry), scheduler = SyncScheduler.None,
            discovery = DeviceDiscovery.None, system = SystemStatus.Fixed(), config = NoConfig,
            phoneStorageName = "Téléphone",
        )
        runBlocking {
            phoneId = withTimeout(10_000) { repo.storages.first { it.isNotEmpty() } }.single().id
            val (storage, secret) = remoteStorage()
            // Comme dans « Ajouter un stockage » : Tester, accepter l'empreinte si le serveur en montre une, enregistrer.
            var s = storage
            when (val r = repo.testStorage(s, secret)) {
                is StorageTestResult.ConfirmFingerprint -> {
                    assertFalse(r.changed)
                    s = s.copy(pinnedFingerprint = r.fingerprint)
                    val again = repo.testStorage(s, secret)
                    assertTrue("deuxième test : $again", again is StorageTestResult.Ok)
                }
                is StorageTestResult.Ok -> Unit
                is StorageTestResult.Failed -> throw AssertionError("test du stockage : ${r.error}")
                StorageTestResult.RetypeSecret -> throw AssertionError("test du stockage : secret redemandé")
            }
            remoteId = repo.saveStorage(s, secret)
        }
    }

    @After
    fun tearDown() {
        val checked = runCatching { if (encrypted) checkEncryptedServer(ENCRYPTION) }
        runCatching { runBlocking { rawRemote { c -> rmTree(c, remoteFolder) } } }
        scope.cancel()
        db.close()
        phoneRoot.deleteRecursively()
        stopServer()
        checked.getOrThrow()
    }

    // ---- Outils -----------------------------------------------------------------------------------------------------

    private fun phone(rel: String) = File(phoneRoot, "DCIM/$rel")

    private fun writePhone(rel: String, content: String, ageSeconds: Long = 0) {
        val f = phone(rel)
        f.parentFile!!.mkdirs()
        f.writeText(content)
        f.setLastModified(System.currentTimeMillis() - ageSeconds * 1000)
    }

    private suspend fun <T> remote(block: suspend (StorageClient) -> T): T = rawRemote { c ->
        block(if (encrypted) CryptStorageClient(c, remoteFolder, KEYS) else c)
    }

    /** Rien en clair sur le serveur : ni nom (temporaires, `.allsync` et versions compris), ni contenu. */
    private suspend fun assertNothingClear() = rawRemote { c ->
        val files = listTree(c, remoteFolder).filter { it != remoteFolder }
        assertTrue(files.isNotEmpty() || !encrypted)
        for (path in files) {
            assertTrue(path, path.removePrefix("$remoteFolder/").split('/').all { Regex("[0-9a-v]{26,}").matches(it) })
            assertEquals(path, "RCLONE", c.openRead(path).use { it.readBytes() }.copyOf(6).decodeToString())
        }
    }

    private suspend fun <T> rawRemote(block: suspend (StorageClient) -> T): T {
        val s = db.storages().get(remoteId)!!.toModel()
        return clients.create(s).use { block(it) }
    }

    private suspend fun readRemote(rel: String): String? = remote { c ->
        val p = "$remoteFolder/$rel"
        if (c.stat(p) == null) null else c.openRead(p).use { it.readBytes().decodeToString() }
    }

    private suspend fun writeRemote(rel: String, content: String) = remote { c ->
        val bytes = content.toByteArray()
        c.upload("$remoteFolder/$rel", ByteArrayInputStream(bytes), bytes.size.toLong())
        c.setModified("$remoteFolder/$rel", System.currentTimeMillis() + 5_000)
    }

    private suspend fun deleteRemote(rel: String) = remote { c -> c.delete("$remoteFolder/$rel") }

    private suspend fun rmTree(c: StorageClient, path: String) {
        val e = c.stat(path) ?: return
        if (e.isDirectory) c.list(path).forEach { rmTree(c, it.path) }
        c.delete(path)
    }

    private suspend fun newJob(method: SyncMethod, policy: ConflictPolicy = ConflictPolicy.Ask): Long = repo.saveJob(
        Job(
            id = 0, name = "Photos", remote = Endpoint(remoteId, remoteFolder), local = Endpoint(phoneId, "/DCIM"),
            method = method, triggers = Triggers(scheduled = false), options = JobOptions(conflictPolicy = policy, encrypt = encrypted),
        ),
        if (encrypted) StorageSecret.Password(ENCRYPTION.toCharArray()) else null,
    )

    private suspend fun remoteExists(rel: String): Boolean = remote { c -> c.stat(if (rel.isEmpty()) remoteFolder else "$remoteFolder/$rel") != null }

    /** « Synchroniser » sur l'écran du job, puis attend la fin ; renvoie l'état final et l'id de l'exécution. */
    private suspend fun sync(jobId: Long): Pair<RunState, Long> {
        val before = db.jobs().get(jobId)?.lastRunId
        repo.startSync(jobId)
        return withTimeout(120_000) {
            while (true) {
                val job = db.jobs().get(jobId)!!
                if (job.lastRunId != null && job.lastRunId != before && !registry.isRunning(jobId)) {
                    if (encrypted && db.jobs().get(jobId)!!.method != SyncMethod.ReceiveThenDelete.name) assertNothingClear()
                    val run = db.runs().get(job.lastRunId)!!
                    return@withTimeout run.runState() to run.id
                }
                delay(50)
            }
            @Suppress("UNREACHABLE_CODE")
            error("jamais")
        }
    }

    private suspend fun pendingConflicts(jobId: Long) = db.conflicts().forJob(jobId).filter { it.choice == null }

    // ---- Scénarios --------------------------------------------------------------------------------------------------

    @Test
    fun aDoubleSensPremiereSynchroPuisChangementsDesDeuxCotesPuisConflit() = runBlocking {
        writePhone("a.jpg", "photo A", ageSeconds = 3600)
        writePhone("2026/b.jpg", "photo B", ageSeconds = 3600)
        val jobId = newJob(SyncMethod.TwoWay)

        // Première synchro : tout part vers le serveur.
        val (s1, _) = sync(jobId)
        assertEquals(RunState.Success, s1)
        assertEquals("photo A", readRemote("a.jpg"))
        assertEquals("photo B", readRemote("2026/b.jpg"))
        assertNull("rien d'interne visible", readRemote("a.jpg.allsync-part"))

        // Changements des deux côtés, sur des fichiers différents.
        writePhone("a.jpg", "photo A modifiée sur le téléphone")
        writeRemote("2026/b.jpg", "photo B modifiée sur le serveur")
        writeRemote("c.txt", "nouveau sur le serveur")
        val (s2, _) = sync(jobId)
        assertEquals(RunState.Success, s2)
        assertEquals("photo A modifiée sur le téléphone", readRemote("a.jpg"))
        assertEquals("photo B modifiée sur le serveur", phone("2026/b.jpg").readText())
        assertEquals("nouveau sur le serveur", phone("c.txt").readText())

        // Rien n'a changé : une synchro de plus ne copie rien.
        val (s3, r3) = sync(jobId)
        assertEquals(RunState.Success, s3)
        val run3 = db.runs().get(r3)!!
        assertEquals(0, run3.sent + run3.received)

        // Le même fichier modifié des deux côtés : conflit « À trancher », aucun des deux n'est écrasé.
        writePhone("a.jpg", "version téléphone, plus longue")
        writeRemote("a.jpg", "version serveur")
        val (s4, _) = sync(jobId)
        assertEquals(RunState.Conflicts, s4)
        val conflicts = pendingConflicts(jobId)
        assertEquals(listOf("/a.jpg"), conflicts.map { it.path.let { p -> if (p.startsWith("/")) p else "/$p" } })
        assertEquals("version téléphone, plus longue", phone("a.jpg").readText())
        assertEquals("version serveur", readRemote("a.jpg"))

        // Trancher « Les deux » : la version du serveur est gardée sous un autre nom, des deux côtés.
        repo.resolveConflict(jobId, conflicts.single().id, ConflictChoice.Both)
        withTimeout(5_000) { while (db.conflicts().forJob(jobId).any { it.choice == null }) delay(20) }
        val (s5, _) = sync(jobId)
        assertEquals(RunState.Success, s5)
        assertEquals("version téléphone, plus longue", readRemote("a.jpg"))
        assertEquals("version téléphone, plus longue", phone("a.jpg").readText())
        val kept = phone("").listFiles()!!.map { it.name }.filter { it.startsWith("a (conflit ") }
        assertEquals("copie du conflit côté téléphone : ${phone("").list()?.toList()}", 1, kept.size)
        assertEquals("version serveur", phone(kept.single()).readText())
        assertEquals("version serveur", readRemote(kept.single()))
        assertTrue(pendingConflicts(jobId).isEmpty())
    }

    @Test
    fun aDoubleSensRenommeAuLieuDeRecopier() = runBlocking {
        writePhone("a.jpg", "photo A", ageSeconds = 3600)
        writePhone("Été/b.jpg", "photo B, plus longue", ageSeconds = 7200)
        writePhone("Été/sous/c.jpg", "photo C, encore plus longue", ageSeconds = 10_800)
        val jobId = newJob(SyncMethod.TwoWay)
        assertEquals(RunState.Success, sync(jobId).first)

        // Sur le téléphone : un fichier déplacé dans un nouveau dossier, et un dossier renommé.
        phone("Nouveau").mkdirs()
        assertTrue(phone("a.jpg").renameTo(phone("Nouveau/été n° 1.jpg")))
        assertTrue(phone("Été").renameTo(phone("Vacances")))
        val (s1, r1) = sync(jobId)
        assertEquals(RunState.Success, s1)
        with(db.runs().get(r1)!!) { assertEquals(listOf(3, 0, 0, 0), listOf(renamed, sent, received, deleted)) }
        assertEquals("photo A", readRemote("Nouveau/été n° 1.jpg"))
        assertEquals("photo C, encore plus longue", readRemote("Vacances/sous/c.jpg"))
        assertFalse(remoteExists("a.jpg"))
        assertFalse(remoteExists("Été"))

        // Sur le serveur.
        remote { c -> c.rename("$remoteFolder/Vacances/b.jpg", "$remoteFolder/b2.jpg") }
        val (s2, r2) = sync(jobId)
        assertEquals(RunState.Success, s2)
        with(db.runs().get(r2)!!) { assertEquals(listOf(1, 0, 0, 0), listOf(renamed, sent, received, deleted)) }
        assertEquals("photo B, plus longue", phone("b2.jpg").readText())
        assertFalse(phone("Vacances/b.jpg").exists())

        // Plus rien à faire ensuite.
        val (s3, r3) = sync(jobId)
        assertEquals(RunState.Success, s3)
        with(db.runs().get(r3)!!) { assertEquals(listOf(0, 0, 0, 0), listOf(renamed, sent, received, deleted)) }
    }

    /** Plus de fichiers que de copies simultanées, dans des dossiers communs : envoi, remplacement avec versions, réception. */
    @Test
    fun plusieursFichiersALaFois() = runBlocking {
        val names = List(30) { "d${it % 4}/s${it % 3}/f%02d.bin".format(it) }
        fun content(i: Int, v: Int) = "v$v fichier $i ".repeat(500 + 200 * i)
        names.forEachIndexed { i, n -> writePhone(n, content(i, 1), ageSeconds = 7200) }
        val jobId = newJob(SyncMethod.TwoWay)
        val (s1, r1) = sync(jobId)
        assertEquals(RunState.Success, s1)
        with(db.runs().get(r1)!!) { assertEquals(listOf(30, 0), listOf(sent, errors)); assertEquals(totalBytes, doneBytes) }
        names.forEachIndexed { i, n -> assertEquals(n, content(i, 1), readRemote(n)) }

        names.forEachIndexed { i, n -> if (i % 2 == 0) writePhone(n, content(i, 2)) else writeRemote(n, content(i, 3)) }
        val (s2, r2) = sync(jobId)
        assertEquals(RunState.Success, s2)
        with(db.runs().get(r2)!!) { assertEquals(listOf(15, 15, 0), listOf(sent, received, errors)) }
        names.forEachIndexed { i, n ->
            val expected = content(i, if (i % 2 == 0) 2 else 3)
            assertEquals(n, expected, readRemote(n))
            assertEquals(n, expected, phone(n).readText())
        }
        val all = remote { c -> listTree(c, remoteFolder) }
        assertEquals("anciennes versions : $all", 15, all.count { "/.allsync/versions/" in it })
        assertTrue(all.none { it.endsWith("allsync-part") || "allsync-swap" in it })
        with(db.runs().get(sync(jobId).second)!!) { assertEquals(listOf(0, 0, 0, 0), listOf(sent, received, deleted, errors)) }
    }

    @Test
    fun envoiMiroirSupprimeEtGardeLAncienneVersion() = runBlocking {
        writePhone("a.jpg", "A", ageSeconds = 3600)
        writePhone("b.jpg", "B", ageSeconds = 3600)
        writePhone("sous/c.jpg", "C", ageSeconds = 3600)
        val jobId = newJob(SyncMethod.SendMirror)
        assertEquals(RunState.Success, sync(jobId).first)
        assertEquals("B", readRemote("b.jpg"))

        assertTrue(phone("b.jpg").delete())
        // En Envoi miroir, une modification côté serveur est remplacée (ancienne version gardée).
        writeRemote("a.jpg", "modifié sur le serveur")
        assertEquals(RunState.Success, sync(jobId).first)
        assertNull("b.jpg supprimé de la destination", readRemote("b.jpg"))
        assertEquals("A", readRemote("a.jpg"))
        assertEquals("C", readRemote("sous/c.jpg"))
        // Le téléphone n'est jamais touché par un Envoi miroir.
        assertEquals("A", phone("a.jpg").readText())
        assertFalse(phone("b.jpg").exists())
        // Les versions écartées sont dans .allsync/versions.
        val versions = remote { c -> listTree(c, "$remoteFolder/.allsync/versions") }
        assertTrue("versions : $versions", versions.any { it.contains("/b.") })
        assertTrue("versions : $versions", versions.any { it.contains("/a.") })
    }

    @Test
    fun envoyerUniquementNeSupprimeJamais() = runBlocking {
        writePhone("a.jpg", "A", ageSeconds = 3600)
        writePhone("b.jpg", "B", ageSeconds = 3600)
        val jobId = newJob(SyncMethod.SendOnly)
        assertEquals(RunState.Success, sync(jobId).first)

        assertTrue(phone("a.jpg").delete())
        writeRemote("serveur.txt", "ajouté sur le serveur")
        writeRemote("b.jpg", "B modifié seulement sur le serveur")
        writePhone("d.jpg", "D")
        assertEquals(RunState.Success, sync(jobId).first)
        assertEquals("A reste sur la destination", "A", readRemote("a.jpg"))
        assertEquals("ajouté sur le serveur", readRemote("serveur.txt"))
        assertEquals("modif destination non écrasée", "B modifié seulement sur le serveur", readRemote("b.jpg"))
        assertEquals("D", readRemote("d.jpg"))
        // Rien ne revient vers la source.
        assertFalse(phone("serveur.txt").exists())
        assertEquals("B", phone("b.jpg").readText())
    }

    @Test
    fun envoyerPuisSupprimerVideLeTelephoneApresCopieVerifiee() = runBlocking {
        writePhone("a.jpg", "A", ageSeconds = 3600)
        writePhone("sous/b.jpg", "B", ageSeconds = 3600)
        val jobId = newJob(SyncMethod.SendThenDelete)
        val (s1, r1) = sync(jobId)
        assertEquals(RunState.Success, s1)
        assertEquals("A", readRemote("a.jpg"))
        assertEquals("B", readRemote("sous/b.jpg"))
        assertFalse("envoyé puis supprimé du téléphone", phone("a.jpg").exists())
        assertFalse(phone("sous/b.jpg").exists())
        assertFalse("le sous-dossier vidé est retiré", phone("sous").exists())
        assertTrue("la racine du job reste", phone("").isDirectory)
        assertEquals(2, db.runs().get(r1)!!.sent)

        // Le serveur a déjà une autre version : conflit, le fichier du téléphone n'est pas supprimé.
        writeRemote("c.jpg", "C du serveur")
        writePhone("c.jpg", "C du téléphone, différent")
        assertEquals(RunState.Conflicts, sync(jobId).first)
        assertEquals("C du téléphone, différent", phone("c.jpg").readText())
        assertEquals("C du serveur", readRemote("c.jpg"))
        // Les fichiers déjà envoyés restent sur le serveur, rien ne revient sur le téléphone.
        assertEquals("A", readRemote("a.jpg"))
        assertFalse(phone("a.jpg").exists())
    }

    @Test
    fun receptionPuisSuppressionVideLeServeurApresCopieVerifiee() = runBlocking {
        remote { c -> c.mkdirs("$remoteFolder/sous") }
        writeRemote("a.jpg", "A")
        writeRemote("sous/b.jpg", "B")
        val jobId = newJob(SyncMethod.ReceiveThenDelete)
        val (s1, r1) = sync(jobId)
        assertEquals(RunState.Success, s1)
        assertEquals("A", phone("a.jpg").readText())
        assertEquals("B", phone("sous/b.jpg").readText())
        assertFalse("reçu puis supprimé du serveur", remoteExists("a.jpg"))
        assertFalse(remoteExists("sous/b.jpg"))
        assertFalse("le sous-dossier vidé est retiré", remoteExists("sous"))
        assertTrue("la racine du job reste", remoteExists(""))
        assertEquals(2, db.runs().get(r1)!!.received)

        // Une synchro de plus ne fait rien et ne touche pas au téléphone.
        val (s2, r2) = sync(jobId)
        assertEquals(RunState.Success, s2)
        assertEquals(0, db.runs().get(r2)!!.received)
        assertEquals("A", phone("a.jpg").readText())
    }

    @Test
    fun receptionMiroirRendLeTelephoneIdentiqueAuServeur() = runBlocking {
        remote { c -> c.mkdirs(remoteFolder) }
        writeRemote("a.jpg", "A")
        writeRemote("b.jpg", "B")
        writeRemote("c.jpg", "C")
        writeRemote("d.jpg", "D")
        val jobId = newJob(SyncMethod.ReceiveMirror)
        assertEquals(RunState.Success, sync(jobId).first)
        assertEquals("A", phone("a.jpg").readText())
        assertEquals("D", phone("d.jpg").readText())

        deleteRemote("b.jpg")
        writePhone("a.jpg", "modifié sur le téléphone")
        writePhone("x.jpg", "ajouté sur le téléphone")
        val (s2, r2) = sync(jobId)
        val run2 = db.runs().get(r2)!!
        assertEquals("${run2.failureKind} ${run2.failureDetail}", RunState.Success, s2)
        assertEquals("A", phone("a.jpg").readText())
        assertFalse("b.jpg supprimé du téléphone", phone("b.jpg").exists())
        assertFalse("x.jpg supprimé du téléphone", phone("x.jpg").exists())
        assertEquals("C", phone("c.jpg").readText())
        // Le serveur n'est jamais touché par une Réception miroir.
        assertNull(readRemote("b.jpg"))
        assertNull(readRemote("x.jpg"))
        assertEquals("A", readRemote("a.jpg"))
        // Les versions écartées sont gardées sur le téléphone.
        val versions = File(phoneRoot, "DCIM/.allsync/versions").walkTopDown().filter { it.isFile }.map { it.path }.toList()
        assertTrue("versions : $versions", versions.any { it.contains("/b.") })
        assertTrue("versions : $versions", versions.any { it.contains("/a.") })
        assertTrue("versions : $versions", versions.any { it.contains("/x.") })
    }

    @Test
    fun repriseApresInterruption() = runBlocking {
        val count = 24
        repeat(count) { i -> writePhone("lot/f%02d.bin".format(i), "x".repeat(20_000 + i), ageSeconds = 3600) }
        val jobId = newJob(SyncMethod.SendOnly)

        // Une exécution arrêtée par le système (comme onStopJob) après quelques fichiers.
        val control = RunControl()
        var runId = 0L
        val job = scope.launch {
            val self = coroutineContext[kotlinx.coroutines.Job]!!
            engine.run(SyncRequest(jobId, RunTrigger.Manual, null), control) { p ->
                runId = p.runId
                if (p.doneFiles >= 3 && control.stopReason == null) {
                    control.requestStop(StopReason.System)
                    self.cancel(CancellationException("arrêt système"))
                }
            }
        }
        job.join()
        assertTrue(runId != 0L)
        val interrupted = db.runs().get(runId)!!
        assertEquals(RunState.Interrupted, interrupted.runState())
        val copiedBefore = remote { c -> c.list("$remoteFolder/lot").count { !it.name.endsWith(".allsync-part") && !it.isDirectory } }
        assertTrue("arrêtée en cours de route : $copiedBefore", copiedBefore in 1 until count)

        // La synchro suivante reprend la même exécution et finit le travail.
        val (state, resumedId) = sync(jobId)
        assertEquals(RunState.Success, state)
        assertEquals(runId, resumedId)
        repeat(count) { i -> assertEquals("x".repeat(20_000 + i), readRemote("lot/f%02d.bin".format(i))) }
        val leftovers = remote { c -> c.list("$remoteFolder/lot").map { it.name }.filter { it.contains("allsync") } }
        assertEquals(emptyList<String>(), leftovers)
    }

    private suspend fun listTree(c: StorageClient, path: String): List<String> {
        val e = c.stat(path) ?: return emptyList()
        if (!e.isDirectory) return listOf(path)
        return c.list(path).flatMap { listTree(c, it.path) }
    }

    @Test
    fun analyseNEcritRienPuisSynchroniserLePlan() = runBlocking {
        writePhone("a.jpg", "A", ageSeconds = 3600)
        val jobId = newJob(SyncMethod.SendMirror)
        repo.analyze(jobId)
        val analysis = withTimeout(60_000) { repo.analyses.first { jobId in it } }[jobId]!!
        assertEquals(listOf("a.jpg"), analysis.transfers(Side.Remote).map { it.path })
        assertNull("l'analyse n'écrit rien", readRemote("a.jpg"))
        val (state, runId) = sync(jobId)
        val run = db.runs().get(runId)!!
        assertEquals("${run.failureKind} ${run.failureDetail}", RunState.Success, state)
        assertNotNull(readRemote("a.jpg"))
    }

    private companion object {
        const val ENCRYPTION = "un mot de passe à moi"
        val KEYS = CryptKeys.derive(ENCRYPTION.toCharArray())
    }

    private object NoConfig : ConfigTransfer {
        override suspend fun export() = "{}"
        override suspend fun import(json: String) = ImportResult(0, 0, emptyList())
    }
}
