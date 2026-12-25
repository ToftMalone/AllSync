package com.allsync.storage.ftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.storage.contract.StorageClientContract
import com.allsync.storage.tls.TestCertificates
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.apache.commons.net.ftp.FTPClientConfig
import org.apache.commons.net.ftp.parseUnixListing
import org.junit.Test
import java.io.File

private fun ftpStorage(server: TestFtpServer, pinned: String? = null, user: String = TestFtpServer.USER) = Storage(
    id = 1,
    type = StorageType.FTP,
    name = "FTP de test",
    host = "127.0.0.1",
    port = server.port,
    username = user,
    secure = server.tls != TestFtpServer.Tls.None,
    implicitTls = server.tls == TestFtpServer.Tls.Implicit,
    auth = StorageAuth.Password,
    pinnedFingerprint = pinned,
)

private fun password(p: String = TestFtpServer.PASSWORD) = StorageSecret.Password(p.toCharArray())

/** FTP en clair, avec MLSD/MLST/MFMT (annoncés par Apache FtpServer). */
open class FtpStorageClientTest : StorageClientContract() {
    protected lateinit var server: TestFtpServer
    protected open val tls = TestFtpServer.Tls.None

    protected open fun configure(c: FtpStorageClient) {}

    override fun newClient(): StorageClient {
        server = TestFtpServer(tls)
        val pin = if (tls == TestFtpServer.Tls.None) null else TestCertificates.fingerprint()
        return FtpStorageClient(ftpStorage(server, pin), password()).also(::configure)
    }

    override fun cleanup() = server.close()

    @Test
    open fun capabilitiesFollowTheServerFeatures(): Unit = runBlocking {
        client.testConnection()
        val c = client.capabilities
        assertTrue(c.resumeRead && c.resumeWrite && !c.atomicReplace)
        assertEquals(2_000L, c.mtimeToleranceMs)
        assertTrue(c.setModified)
    }

    @Test
    fun wrongPasswordIsAuthFailed() {
        client.close()
        client = FtpStorageClient(ftpStorage(server, if (tls == TestFtpServer.Tls.None) null else TestCertificates.fingerprint()), password("faux"))
        expect<StorageError.AuthFailed> { runBlocking { client.testConnection() } }
    }

    @Test
    fun missingSecretIsReported() {
        client.close()
        client = FtpStorageClient(ftpStorage(server), null)
        expect<StorageError.SecretMissing> { runBlocking { client.stat("/") } }
    }

    @Test
    fun unreachableServer() {
        val dead = ftpStorage(server).copy(port = java.net.ServerSocket(0).use { it.localPort })
        expect<StorageError.Unreachable> { runBlocking { FtpStorageClient(dead, password()).use { it.testConnection() } } }
    }

    @Test
    fun filesAreWrittenOnDisk(): Unit = runBlocking {
        put("/vu.txt", "sur le disque")
        assertEquals("sur le disque", File(server.root, "vu.txt").readText())
    }

    @Test
    fun activeModeTransfers(): Unit = runBlocking {
        val pin = if (tls == TestFtpServer.Tls.None) null else TestCertificates.fingerprint()
        FtpStorageClient(ftpStorage(server, pin).copy(passiveMode = false), password()).use { c ->
            c.upload("/actif.txt", "photo".byteInputStream())
            assertEquals(listOf("/actif.txt"), c.list("/").map { it.path })
            assertEquals("photo", c.openRead("/actif.txt").use { it.readBytes().decodeToString() })
        }
    }

    @Test
    fun serverInfoIsTheBanner(): Unit = runBlocking {
        assertNotNull(client.testConnection().serverInfo)
    }

    @Test
    fun lineBreaksInANameAreRefusedBeforeAnythingIsSent(): Unit = runBlocking {
        put("/important.txt", "précieux")
        expect<StorageError.NameNotAllowed> {
            runBlocking { client.upload("/x\r\nDELE important.txt", java.io.ByteArrayInputStream(byteArrayOf(1))) }
        }
        expect<StorageError.NameNotAllowed> { runBlocking { client.stat("/Icon\r") } }
        assertEquals("précieux", File(server.root, "important.txt").readText())
        assertEquals(listOf("/important.txt"), client.list("/").map { it.path }) // canal de contrôle toujours en phase
        assertTrue('\r' in client.capabilities.forbiddenNameChars && '\n' in client.capabilities.forbiddenNameChars)
    }
}

/** Règles du client FTP sans serveur. */
class FtpRulesTest {
    @Test
    fun anUnreadableListingLineFailsTheListingInsteadOfVanishing() {
        val config = FTPClientConfig("").apply { unparseableEntries = true }
        val lines = listOf(
            "total 12",
            "-rw-r--r--   1 u g   12 Dec 01 10:30 good.txt",
            "drwxr-xr-x   2 u g 4096 déc. 01 10:30 Photos",
            "-rw-r--r--   1 u g    3 Nov 30 09:00 iso.txt",
        )
        val e = runCatching { FtpStorageClient.checkedEntries(parseUnixListing(lines, config), "LIST", "/") }.exceptionOrNull()
        assertTrue(e is StorageException && e.error is StorageError.Protocol)
        val readable = parseUnixListing(lines.filter { "Photos" !in it }, config)
        assertEquals(listOf("good.txt", "iso.txt"), FtpStorageClient.checkedEntries(readable, "LIST", "/").map { it.name })
    }

    @Test
    fun tlsSessionReuseIsRecognised() {
        assertTrue(FtpStorageClient.isTlsReuseRequired(522, "522 SSL connection failed: session reuse required"))
        assertTrue(FtpStorageClient.isTlsReuseRequired(425, "425 Unable to build data connection: TLS session of data connection not resumed."))
        assertTrue(!FtpStorageClient.isTlsReuseRequired(550, "550 No such file"))
        assertEquals(
            com.allsync.data.model.RunFailure.Unexpected(com.allsync.data.model.RunFailure.TLS_SESSION_REUSE),
            com.allsync.sync.DefaultSyncEngine.failureOf(StorageError.TlsError(StorageError.TlsError.SESSION_REUSE), 1, null),
        )
    }
}

/** Même serveur, mais en ignorant MLSD/MLST : listage par LIST (dates à la minute). */
class FtpListFallbackTest : FtpStorageClientTest() {
    override fun configure(c: FtpStorageClient) {
        c.forceList = true
    }

    @Test
    override fun capabilitiesFollowTheServerFeatures(): Unit = runBlocking {
        client.testConnection()
        assertEquals(2_000L, client.capabilities.mtimeToleranceMs) // MDTM annoncé : dates à la seconde malgré LIST
    }
}

/** FTPS explicite (AUTH TLS), certificat auto-signé épinglé. */
open class FtpsExplicitTest : FtpStorageClientTest() {
    override val tls = TestFtpServer.Tls.Explicit

    @Test
    fun firstContactAsksToConfirmTheFingerprint() {
        val e = expect<StorageError.FingerprintUnknown> {
            runBlocking { FtpStorageClient(ftpStorage(server, pinned = null), password()).use { it.testConnection() } }
        }
        assertEquals(TestCertificates.fingerprint(), e.fingerprint)
    }

    @Test
    fun changedCertificateIsRefused() {
        val other = TestCertificates.fingerprint(TestCertificates.otherKeystore)
        val e = expect<StorageError.FingerprintChanged> {
            runBlocking { FtpStorageClient(ftpStorage(server, pinned = other), password()).use { it.testConnection() } }
        }
        assertEquals(TestCertificates.fingerprint(), e.actual)
    }

    @Test
    fun pinnedFingerprintIsReturned(): Unit = runBlocking {
        assertEquals(TestCertificates.fingerprint(), client.testConnection().fingerprint)
    }
}

/** FTPS implicite (TLS dès la connexion). */
class FtpsImplicitTest : FtpsExplicitTest() {
    override val tls = TestFtpServer.Tls.Implicit
}
