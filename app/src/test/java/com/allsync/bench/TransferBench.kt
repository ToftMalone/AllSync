package com.allsync.bench

import android.app.Application
import com.allsync.data.db.AllSyncDatabase
import com.allsync.data.db.JobEntity
import com.allsync.data.db.toEntity
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.secrets.InMemorySecretStore
import com.allsync.storage.DefaultStorageClientFactory
import com.allsync.storage.StorageSecret
import com.allsync.storage.webdav.WsgiDavServer
import com.allsync.sync.DefaultSyncEngine
import com.allsync.sync.RunControl
import com.allsync.sync.RunState
import com.allsync.sync.SyncRequest
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertEquals
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Mesure « 1 ou 3 fichiers à la fois » : beaucoup de petits fichiers vers de vrais serveurs locaux, à travers un relais qui
 * ajoute 20 ms d'aller-retour (un Wi-Fi ordinaire). Seulement avec la variable d'environnement `ALLSYNC_BENCH=1` ;
 * résultats sur la sortie du test.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class TransferBench {
    @Before
    fun onlyWhenAsked() = assumeTrue(System.getenv("ALLSYNC_BENCH") == "1")

    private fun measure(name: String, storage: Storage, password: String, folder: String) {
        for (method in listOf(SyncMethod.SendOnly, SyncMethod.ReceiveOnly)) {
            val seconds = listOf(1, 3).map { n -> run(storage, password, "$folder-$method-$n", method, n) }
            println("BENCH $name $method : 1 à la fois %.1f s, 3 à la fois %.1f s, ×%.2f".format(seconds[0], seconds[1], seconds[0] / seconds[1]))
        }
    }

    /** Durée de la synchro de [FILES] fichiers, connexion et analyse comprises. */
    private fun run(storage: Storage, password: String, folder: String, method: SyncMethod, transfers: Int): Double = runBlocking {
        val phone = Files.createTempDirectory("allsync-bench").toFile()
        val db = AllSyncDatabase.inMemory(RuntimeEnvironment.getApplication())
        try {
            val secrets = InMemorySecretStore()
            secrets.put(2, StorageSecret.Password(password.toCharArray()))
            val clients = DefaultStorageClientFactory(secrets, { phone }, { true })
            db.storages().insert(Storage(1, StorageType.PHONE, "Téléphone").toEntity(null, 0, 0))
            db.storages().insert(storage.toEntity(null, 1, 0))
            clients.create(storage).use { c ->
                c.mkdirs(folder)
                if (method == SyncMethod.ReceiveOnly) repeat(FILES) { i ->
                    c.upload("$folder/f$i.jpg", ByteArray(SIZE) { it.toByte() }.inputStream(), SIZE.toLong())
                }
            }
            File(phone, "DCIM").mkdirs()
            if (method == SyncMethod.SendOnly) repeat(FILES) { File(phone, "DCIM/f$it.jpg").writeBytes(ByteArray(SIZE) { i -> i.toByte() }) }
            val id = db.jobs().insert(JobEntity(name = "Job", localStorageId = 1, localPath = "/DCIM", remoteStorageId = 2,
                remotePath = folder, method = method.name))
            val start = System.nanoTime()
            val out = DefaultSyncEngine(db, clients, maxTransfers = transfers).run(SyncRequest(id, RunTrigger.Manual), RunControl())
            assertEquals(RunState.Success, out.state)
            (System.nanoTime() - start) / 1e9
        } finally {
            clean(storage, password, folder)
            db.close()
            phone.deleteRecursively()
        }
    }

    private suspend fun clean(storage: Storage, password: String, folder: String) {
        val secrets = InMemorySecretStore().also { it.put(2, StorageSecret.Password(password.toCharArray())) }
        DefaultStorageClientFactory(secrets, { File("/") }, { true }).create(storage).use { c ->
            c.list(folder).forEach { c.delete(it.path) }
            c.delete(folder)
        }
    }

    @Test
    fun sftp() {
        val dir = Files.createTempDirectory("allsync-bench-sftp")
        val server = SshServer.setUpDefaultServer().apply {
            port = 0
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider(dir.resolve(".hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "u" && p == "p" }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(Files.createDirectories(dir.resolve("root")))
            start()
        }
        val pin = KeyUtils.getFingerPrint(BuiltinDigests.sha256, server.keyPairProvider.loadKeys(null).first().public)
        LatencyProxy(server.port, ONE_WAY_MS).use { proxy ->
            measure("SFTP", Storage(2, StorageType.SFTP, "s", host = "127.0.0.1", port = proxy.port, username = "u",
                auth = StorageAuth.Password, pinnedFingerprint = pin), "p", "/lot")
        }
        server.stop(true)
        dir.toFile().deleteRecursively()
    }

    @Test
    fun webdav() {
        WsgiDavServer.assumeInstalled()
        WsgiDavServer("/dav", digest = false).use { server ->
            LatencyProxy(server.port, ONE_WAY_MS).use { proxy ->
                measure("WebDAV", Storage(2, StorageType.WEBDAV, "s", host = "127.0.0.1", port = proxy.port, share = "/dav",
                    username = WsgiDavServer.USER, secure = false, auth = StorageAuth.Password), WsgiDavServer.PASSWORD, "/lot")
            }
        }
    }

    @Test
    fun smb() {
        val host = System.getenv("ALLSYNC_SMB_HOST")
        assumeTrue(host == "127.0.0.1")
        LatencyProxy(System.getenv("ALLSYNC_SMB_PORT").toInt(), ONE_WAY_MS).use { proxy ->
            measure("SMB", Storage(2, StorageType.SMB, "s", host = "127.0.0.1", port = proxy.port, share = "Photos",
                username = System.getenv("ALLSYNC_SMB_USER"), auth = StorageAuth.Password),
                System.getenv("ALLSYNC_SMB_PASSWORD"), "/allsync-bench-" + System.nanoTime())
        }
    }

    private companion object {
        const val FILES = 100
        const val SIZE = 50_000
        const val ONE_WAY_MS = 10L
    }
}
