package com.allsync.e2e

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageSecret
import com.allsync.storage.crypt.Rclone
import com.allsync.storage.ftp.TestFtpServer
import com.allsync.storage.webdav.WsgiDavServer
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass

/*
 * Tous les scénarios de bout en bout avec un job chiffré, sur chaque protocole. À chaque synchro, rien n'est en clair sur
 * le serveur ; à la fin de ceux sur FTP, le vrai rclone (s'il est installé) relit tout.
 */

class EndToEndEncryptedSftpTest : EndToEndSftpTest() {
    override val encrypted = true
}

class EndToEndEncryptedFtpTest : EndToEndScenario() {
    private val server by lazy { TestFtpServer() }
    override val encrypted = true

    override fun remoteStorage() = Storage(
        id = 0, type = StorageType.FTP, name = "Serveur FTP", host = "127.0.0.1", port = server.port,
        username = TestFtpServer.USER, auth = StorageAuth.Password,
    ) to StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray())

    override fun checkEncryptedServer(password: String) {
        if (!Rclone.installed) return
        Rclone(File(server.root, remoteFolder.trim('/')), password).use { rclone ->
            // Les dossiers restants et chaque fichier se déchiffrent : rclone échoue sinon.
            assertTrue(rclone.hashes().keys.none { "allsync-part" in it })
        }
    }

    override fun stopServer() = server.close()
}

class EndToEndEncryptedWebDavTest : EndToEndWebDavTest() {
    override val encrypted = true

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsServer() = WsgiDavServer.assumeInstalled()
    }
}

class EndToEndEncryptedSmbTest : EndToEndSmbTest() {
    override val encrypted = true

    companion object {
        @JvmStatic
        @BeforeClass
        fun needsServer() = assumeTrue("Pas de serveur SMB configuré (ALLSYNC_SMB_HOST)", setting("host") != null)
    }
}
