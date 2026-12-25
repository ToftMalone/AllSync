package com.allsync.secrets

import com.allsync.storage.StorageSecret
import java.security.GeneralSecurityException
import java.util.concurrent.ConcurrentHashMap

/** Coffre en mémoire, pour les tests et le banc de captures. */
class InMemorySecretStore : SecretStore {
    private val map = ConcurrentHashMap<Long, StorageSecret>()

    /** Coffre en panne : plus rien ne s'y enregistre. */
    @Volatile var broken = false

    override suspend fun put(storageId: Long, secret: StorageSecret) {
        if (broken) throw GeneralSecurityException("Keystore indisponible")
        map[storageId] = secret
    }
    override suspend fun get(storageId: Long): StorageSecret? = map[storageId]
    override suspend fun delete(storageId: Long) { map.remove(storageId) }
}
