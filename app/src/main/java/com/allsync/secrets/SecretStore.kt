package com.allsync.secrets

import com.allsync.storage.StorageSecret

/**
 * Le coffre des mots de passe et clés SSH, un secret par stockage, et des mots de passe de chiffrement, un par job
 * (docs/spec/etape2.md §8). L'implémentation de l'app
 * (`TinkSecretStore`) chiffre avec une clé Tink AES-256-GCM protégée par l'Android Keystore ; rien n'est
 * jamais écrit en clair ni exporté.
 */
interface SecretStore {
    /** Remplace le secret du stockage [storageId]. */
    suspend fun put(storageId: Long, secret: StorageSecret)

    /** Le secret du stockage, ou null s'il n'y en a pas ou s'il ne se déchiffre plus (clé du Keystore perdue). */
    suspend fun get(storageId: Long): StorageSecret?

    /** Oublie le secret (stockage supprimé). */
    suspend fun delete(storageId: Long)

    /** Remplace le mot de passe de chiffrement du job [jobId] (« Chiffrer sur le stockage »). */
    suspend fun putJobPassword(jobId: Long, password: StorageSecret.Password)

    /** Le mot de passe de chiffrement du job, ou null comme [get] : le job ne tourne alors pas, jamais en clair. */
    suspend fun jobPassword(jobId: Long): StorageSecret.Password?

    /** Oublie le mot de passe de chiffrement (job supprimé, chiffrement désactivé). */
    suspend fun deleteJobPassword(jobId: Long)
}
