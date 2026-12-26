package com.allsync.storage.sftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageSecret
import com.allsync.storage.contract.StorageClientContract
import org.apache.sshd.common.config.keys.KeyUtils
import org.apache.sshd.common.digest.BuiltinDigests
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.nio.file.Files

/** Le contrat commun des clients ([StorageClientContract]) sur SFTP, contre MINA SSHD embarqué. */
class SftpContractTest : StorageClientContract() {
    private lateinit var server: SshServer
    private lateinit var dir: java.nio.file.Path

    override fun newClient(): StorageClient {
        dir = Files.createTempDirectory("allsync-sftp")
        server = SshServer.setUpDefaultServer().apply {
            port = 0
            host = "127.0.0.1"
            keyPairProvider = SimpleGeneratorHostKeyProvider(dir.resolve(".hostkey.ser"))
            passwordAuthenticator = PasswordAuthenticator { u, p, _ -> u == "u" && p == "p" }
            subsystemFactories = listOf(SftpSubsystemFactory())
            fileSystemFactory = VirtualFileSystemFactory(Files.createDirectories(dir.resolve("root")))
        }
        server.start()
        return anotherClient()
    }

    override fun anotherClient(): StorageClient {
        val fp = KeyUtils.getFingerPrint(BuiltinDigests.sha256, server.keyPairProvider.loadKeys(null).first().public)
        val storage = Storage(
            id = 1, type = StorageType.SFTP, name = "t", host = "127.0.0.1", port = server.port, username = "u",
            pinnedFingerprint = fp,
        )
        return SftpStorageClient(storage, StorageSecret.Password("p".toCharArray()))
    }

    override fun cleanup() {
        server.stop(true)
        dir.toFile().deleteRecursively()
    }
}
