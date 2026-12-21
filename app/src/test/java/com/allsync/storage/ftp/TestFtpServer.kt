package com.allsync.storage.ftp

import com.allsync.storage.tls.TestCertificates
import org.apache.ftpserver.FtpServer
import org.apache.ftpserver.FtpServerFactory
import org.apache.ftpserver.filesystem.nativefs.NativeFileSystemFactory
import org.apache.ftpserver.ftplet.Authority
import org.apache.ftpserver.ftplet.DefaultFtplet
import org.apache.ftpserver.ftplet.FtpRequest
import org.apache.ftpserver.ftplet.FtpSession
import org.apache.ftpserver.ftplet.FtpletResult
import org.apache.ftpserver.DataConnectionConfigurationFactory
import org.apache.ftpserver.listener.ListenerFactory
import org.apache.ftpserver.ssl.SslConfigurationFactory
import org.apache.ftpserver.usermanager.ClearTextPasswordEncryptor
import org.apache.ftpserver.usermanager.PropertiesUserManagerFactory
import org.apache.ftpserver.usermanager.impl.BaseUser
import org.apache.ftpserver.usermanager.impl.WritePermission
import java.io.File
import java.net.ServerSocket
import java.nio.file.Files

/** Apache FtpServer embarqué sur un dossier temporaire : FTP, FTPS explicite ou implicite. */
class TestFtpServer(
    val tls: Tls = Tls.None,
    keystore: File = TestCertificates.keystore,
    /** Certificat des connexions de données, s'il diffère de celui du canal de commande. */
    dataKeystore: File? = null,
) : AutoCloseable {
    enum class Tls { None, Explicit, Implicit }

    val root: File = Files.createTempDirectory("allsync-ftp").toFile()
    val port: Int = ServerSocket(0).use { it.localPort }
    private val server: FtpServer

    /** Commandes reçues (verbe seul : `STOR`, `MLST`…), pour compter les allers-retours. */
    val commands: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())

    /** Couper la connexion après avoir reçu un fichier en entier, sans envoyer la réponse finale. */
    @Volatile var dropAfterUpload = false

    init {
        val factory = FtpServerFactory()
        val listener = ListenerFactory().apply {
            port = this@TestFtpServer.port
            serverAddress = "127.0.0.1"
            if (tls != Tls.None) {
                sslConfiguration = SslConfigurationFactory().apply {
                    keystoreFile = keystore
                    keystorePassword = TestCertificates.PASSWORD
                    keyPassword = TestCertificates.PASSWORD
                    keystoreType = "PKCS12"
                }.createSslConfiguration()
                if (dataKeystore != null) {
                    dataConnectionConfiguration = DataConnectionConfigurationFactory().apply {
                        sslConfiguration = SslConfigurationFactory().apply {
                            keystoreFile = dataKeystore
                            keystorePassword = TestCertificates.PASSWORD
                            keyPassword = TestCertificates.PASSWORD
                            keystoreType = "PKCS12"
                        }.createSslConfiguration()
                    }.createDataConnectionConfiguration()
                }
                isImplicitSsl = tls == Tls.Implicit
            }
        }
        factory.addListener("default", listener.createListener())
        val users = PropertiesUserManagerFactory().apply {
            passwordEncryptor = ClearTextPasswordEncryptor()
            file = File(root.parentFile, "${root.name}.users").apply { createNewFile(); deleteOnExit() }
        }.createUserManager()
        users.save(
            BaseUser().apply {
                name = USER
                password = PASSWORD
                homeDirectory = root.path
                authorities = listOf<Authority>(WritePermission())
            },
        )
        factory.userManager = users
        factory.ftplets = linkedMapOf(
            "compte" to object : DefaultFtplet() {
                override fun beforeCommand(session: FtpSession?, request: FtpRequest): FtpletResult? {
                    commands += request.command.uppercase()
                    return super.beforeCommand(session, request)
                }
                override fun onUploadEnd(session: FtpSession?, request: FtpRequest?): FtpletResult =
                    if (dropAfterUpload) FtpletResult.DISCONNECT else FtpletResult.DEFAULT
            },
        )
        factory.fileSystem = NativeFileSystemFactory().apply { isCreateHome = true }
        server = factory.createServer()
        server.start()
    }

    override fun close() {
        server.stop()
        root.deleteRecursively()
    }

    companion object {
        const val USER = "thomas"
        const val PASSWORD = "mot de passe é"
    }
}
