package com.allsync.storage

import com.allsync.data.model.Storage

/**
 * Ce qu'il faut pour s'identifier auprès d'un stockage. Vit seulement en mémoire, le temps d'une connexion : jamais en
 * clair sur disque, jamais dans un export, jamais dans un journal (`toString` masqué).
 */
sealed interface StorageSecret {
    class Password(val value: CharArray) : StorageSecret {
        override fun toString() = "Password(***)"
    }

    /** Clé privée SSH (OpenSSH, PEM ou PuTTY) et sa phrase secrète éventuelle. */
    class SshKey(val privateKey: ByteArray, val passphrase: CharArray? = null) : StorageSecret {
        override fun toString() = "SshKey(***)"
    }
}

/**
 * Fabrique les clients de stockage. L'implémentation de l'app ([DefaultStorageClientFactory]) lit le secret dans le
 * coffre ; les tests passent un secret directement.
 */
interface StorageClientFactory {
    /**
     * Un client pour [storage], non encore connecté. [secret] : celui à utiliser (formulaire « Tester » avant
     * enregistrement) ; null = celui du coffre pour `storage.id` ([StorageError.SecretMissing] à la connexion s'il
     * manque alors que `storage.auth` en demande un).
     */
    suspend fun create(storage: Storage, secret: StorageSecret? = null): StorageClient
}
