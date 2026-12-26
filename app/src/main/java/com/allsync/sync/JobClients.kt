package com.allsync.sync

import com.allsync.data.db.JobEntity
import com.allsync.data.model.Storage
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.crypt.CryptKeys
import com.allsync.storage.crypt.CryptStorageClient
import java.util.concurrent.ConcurrentHashMap

/**
 * Les clients de stockage du moteur. Pour un job chiffré (« Chiffrer sur le stockage »), celui du côté distant est toujours
 * un [CryptStorageClient] : sans mot de passe, il n'y a pas de client du tout ([StorageError.EncryptionPasswordMissing]).
 * Le moteur ne doit jamais ouvrir un client autrement, même pour un transfert de plus en parallèle.
 */
internal class JobClients(
    private val clients: StorageClientFactory,
    private val password: suspend (jobId: Long) -> CharArray?,
) {
    /** Clés déjà calculées, par job : scrypt est lent. */
    private val derived = ConcurrentHashMap<Long, CryptKeys>()

    /** Un client pour [storage], l'un des deux stockages de [job], pas encore connecté. */
    suspend fun open(job: JobEntity, storage: Storage): StorageClient {
        if (!job.encrypt || storage.id != job.remoteStorageId) return clients.create(storage)
        val keys = keysOf(job.id)
        return CryptStorageClient(clients.create(storage), job.remotePath, keys)
    }

    private suspend fun keysOf(jobId: Long): CryptKeys {
        val secret = password(jobId)?.takeIf { it.isNotEmpty() }
            ?: throw StorageException(StorageError.EncryptionPasswordMissing)
        return derived[jobId]?.takeIf { it.isFrom(secret) } ?: CryptKeys.derive(secret).also { derived[jobId] = it }
    }

    /** Faux si le mot de passe de [job] n'est plus celui avec lequel [client], son client distant, a été ouvert. */
    suspend fun samePassword(job: JobEntity, client: StorageClient): Boolean {
        if (client !is CryptStorageClient) return true
        return password(job.id)?.let { client.keys.isFrom(it) } == true
    }
}
