package com.allsync.storage.webdav

import com.allsync.data.model.Storage
import com.allsync.storage.StorageSecret
import com.allsync.storage.UnimplementedStorageClient

/**
 * Client WebDAV (lot B (WebDAV + FTP/FTPS + téléphone), docs/spec/etape2.md §4 et §11). Signature du constructeur figée : c'est celle
 * qu'appelle [com.allsync.storage.DefaultStorageClientFactory].
 *
 * @param storage stockage à joindre (hôte, port, utilisateur, partage/chemin de base, options, empreinte épinglée).
 * @param secret mot de passe ou clé, null si [Storage.auth] vaut None (invité/anonyme).
 */
class WebDavStorageClient(
    private val storage: Storage,
    private val secret: StorageSecret?,
) : UnimplementedStorageClient("WebDAV")
