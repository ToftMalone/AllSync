package com.allsync.storage.sftp

import com.allsync.data.model.Storage
import com.allsync.storage.StorageSecret
import com.allsync.storage.UnimplementedStorageClient

/**
 * Client SFTP (lot A (SMB + SFTP), docs/spec/etape2.md §4 et §11). Signature du constructeur figée : c'est celle
 * qu'appelle [com.allsync.storage.DefaultStorageClientFactory].
 *
 * @param storage stockage à joindre (hôte, port, utilisateur, partage/chemin de base, options, empreinte épinglée).
 * @param secret mot de passe ou clé, null si [Storage.auth] vaut None (invité/anonyme).
 */
class SftpStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : UnimplementedStorageClient("SFTP")
