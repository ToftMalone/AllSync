package com.allsync.secrets

import com.allsync.storage.StorageSecret
import java.util.concurrent.ConcurrentHashMap

/**
 * Le coffre des mots de passe et clés SSH, un secret par stockage (docs/spec/etape2.md §8). L'implémentation de l'app
 * (lot D, `TinkSecretStore`) chiffre avec une clé Tink AES-256-GCM protégée par l'Android Keystore ; rien n'est
 * jamais écrit en clair ni exporté.
 */
interface SecretStore {
    /** Remplace le secret du stockage [storageId]. */
    suspend fun put(storageId: Long, secret: StorageSecret)

    /** Le secret du stockage, ou null s'il n'y en a pas ou s'il ne se déchiffre plus (clé du Keystore perdue). */
    suspend fun get(storageId: Long): StorageSecret?

    /** Oublie le secret (stockage supprimé). */
    suspend fun delete(storageId: Long)
}

/** Coffre en mémoire, pour les tests et le banc de captures. */
class InMemorySecretStore : SecretStore {
    private val map = ConcurrentHashMap<Long, StorageSecret>()
    override suspend fun put(storageId: Long, secret: StorageSecret) { map[storageId] = secret }
    override suspend fun get(storageId: Long): StorageSecret? = map[storageId]
    override suspend fun delete(storageId: Long) { map.remove(storageId) }
}
