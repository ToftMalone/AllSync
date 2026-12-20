package com.allsync.storage

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.secrets.SecretStore
import com.allsync.storage.ftp.FtpStorageClient
import com.allsync.storage.local.LocalStorageClient
import com.allsync.storage.sftp.SftpStorageClient
import com.allsync.storage.smb.SmbStorageClient
import com.allsync.storage.webdav.WebDavStorageClient
import java.io.File

/**
 * La fabrique de l'app : choisit le client selon le type et lit le secret dans [secrets] quand on ne lui en donne pas.
 *
 * @param phoneRoot racine du stockage partagé du téléphone.
 * @param hasAllFilesAccess état de MANAGE_EXTERNAL_STORAGE, relu à chaque opération locale.
 */
class DefaultStorageClientFactory(
    private val secrets: SecretStore,
    private val phoneRoot: () -> File,
    private val hasAllFilesAccess: () -> Boolean,
) : StorageClientFactory {
    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient {
        val s = when {
            secret != null -> secret
            storage.type == StorageType.PHONE || storage.auth == StorageAuth.None -> null
            else -> secrets.get(storage.id)
        }
        return when (storage.type) {
            StorageType.PHONE -> LocalStorageClient(phoneRoot(), hasAllFilesAccess)
            StorageType.SMB -> SmbStorageClient(storage, s)
            StorageType.SFTP -> SftpStorageClient(storage, s)
            StorageType.WEBDAV -> WebDavStorageClient(storage, s)
            StorageType.FTP -> FtpStorageClient(storage, s)
        }
    }
}
