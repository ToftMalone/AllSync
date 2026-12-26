package com.allsync.e2e

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageSecret
import com.allsync.storage.ftp.TestFtpServer
import com.allsync.storage.webdav.WsgiDavServer
import java.nio.file.Files
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass

/** SFTP contre Apache MINA SSHD embarqué ; l'empreinte de la clé d'hôte est acceptée au premier test. */
open class EndToEndSftpTest : EndToEndScenario() {
    private val dir = Files.createTempDirectory("allsync-e2e-sftp")
    private val server: SshServer = SshServer.setUpDefaultServer().apply {
        port = 0
        host = "127.0.0.1"
        keyPairProvider = SimpleGeneratorHostKeyProvider(dir.resolve(".hostkey.ser"))
        passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "thomas" && p == "secret" }
        subsystemFactories = listOf(SftpSubsystemFactory())
        fileSystemFactory = VirtualFileSystemFactory(Files.createDirectories(dir.resolve("root")))
        start()
    }

    override fun remoteStorage() = Storage(
        id = 0, type = StorageType.SFTP, name = "Serveur SFTP", host = "127.0.0.1", port = server.port,
        username = "thomas", auth = StorageAuth.Password,
    ) to StorageSecret.Password("secret".toCharArray())

    override fun stopServer() {
        server.stop(true)
        dir.toFile().deleteRecursively()
    }
}

/** FTP en clair contre Apache FtpServer embarqué. */
open class EndToEndFtpTest : EndToEndScenario() {
    protected open val tls = TestFtpServer.Tls.None
    private val server by lazy { TestFtpServer(tls) }

    override fun remoteStorage() = Storage(
        id = 0, type = StorageType.FTP, name = "Serveur FTP", host = "127.0.0.1", port = server.port,
        username = TestFtpServer.USER, secure = tls != TestFtpServer.Tls.None,
        implicitTls = tls == TestFtpServer.Tls.Implicit, auth = StorageAuth.Password,
    ) to StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray())

    override fun stopServer() = server.close()
}

/** FTPS explicite (AUTH TLS), certificat auto-signé accepté par empreinte au premier test. */
class EndToEndFtpsExplicitTest : EndToEndFtpTest() {
    override val tls = TestFtpServer.Tls.Explicit
}

/** FTPS implicite. */
class EndToEndFtpsImplicitTest : EndToEndFtpTest() {
    override val tls = TestFtpServer.Tls.Implicit
}

/** WebDAV contre un vrai wsgidav, chemin de base à la Nextcloud, Digest ; ignoré si wsgidav n'est pas installé. */
open class EndToEndWebDavTest : EndToEndScenario() {
    private val server by lazy { WsgiDavServer("/remote.php/dav/files/thomas", digest = true) }

    override fun remoteStorage() = Storage(
        id = 0, type = StorageType.WEBDAV, name = "Nextcloud", host = "127.0.0.1", port = server.port,
        username = WsgiDavServer.USER, share = "/remote.php/dav/files/thomas", secure = false,
        auth = StorageAuth.Password,
    ) to StorageSecret.Password(WsgiDavServer.PASSWORD.toCharArray())

    override fun stopServer() = server.close()

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsServer() = WsgiDavServer.assumeInstalled()
    }
}

/**
 * SMB contre un vrai serveur (Samba), avec les mêmes réglages que les tests du client (`ALLSYNC_SMB_HOST`,
 * `_PORT`, `_USER`, `_PASSWORD`, `_SHARE`) ; ignoré sans eux.
 */
open class EndToEndSmbTest : EndToEndScenario() {
    override val remoteFolder = "/allsync-e2e-" + System.nanoTime()

    override fun remoteStorage() = Storage(
        id = 0, type = StorageType.SMB, name = "NAS", host = setting("host"),
        port = setting("port")?.toIntOrNull() ?: 445, username = setting("user"), share = setting("share") ?: "Photos",
        auth = StorageAuth.Password,
    ) to StorageSecret.Password(setting("password").orEmpty().toCharArray())

    companion object {
        fun setting(name: String): String? =
            System.getProperty("allsync.smb.$name") ?: System.getenv("ALLSYNC_SMB_${name.uppercase()}")

        @JvmStatic
        @BeforeClass
        fun needsServer() = assumeTrue("Pas de serveur SMB configuré (ALLSYNC_SMB_HOST)", setting("host") != null)
    }
}
