package com.allsync.storage.smb

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageSecret
import com.allsync.storage.contract.StorageClientContract
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.BeforeClass

/**
 * Le contrat commun des clients ([StorageClientContract]) sur SMB, contre un vrai serveur. Mêmes réglages que
 * [SmbStorageClientIT] (`ALLSYNC_SMB_HOST`…) ; sauté sans eux. Chaque essai a son sous-dossier, supprimé ensuite.
 */
class SmbContractIT : StorageClientContract() {
    private fun setting(name: String): String? =
        System.getProperty("allsync.smb.$name") ?: System.getenv("ALLSYNC_SMB_${name.uppercase()}")

    private val share = setting("share") ?: "Photos"
    private val base = "allsync-contract-" + System.nanoTime()

    private fun storage(share: String) = Storage(
        id = 1, type = StorageType.SMB, name = "t", host = setting("host"),
        port = setting("port")?.toIntOrNull() ?: 445, username = setting("user"), share = share,
    )

    private fun secret() = StorageSecret.Password(setting("password").orEmpty().toCharArray())

    override fun newClient(): StorageClient {
        SmbStorageClient(storage(share), secret()).use { runBlocking { it.mkdirs("/$base") } }
        return anotherClient()
    }

    override fun anotherClient(): StorageClient = SmbStorageClient(storage("$share/$base"), secret())

    override fun cleanup() {
        SmbStorageClient(storage(share), secret()).use { root ->
            runBlocking {
                suspend fun rm(path: String) {
                    val e = root.stat(path) ?: return
                    if (e.isDirectory) root.list(path).forEach { rm(it.path) }
                    root.delete(path)
                }
                runCatching { rm("/$base") }
            }
        }
    }

    companion object {
        /** Au niveau de la classe : sans serveur, ni @Before ni @After ne tournent. */
        @JvmStatic
        @BeforeClass
        fun needsServer() {
            val host = System.getProperty("allsync.smb.host") ?: System.getenv("ALLSYNC_SMB_HOST")
            assumeTrue("Pas de serveur SMB configuré (ALLSYNC_SMB_HOST)", host != null)
        }
    }
}
