package com.allsync.data.model

/**
 * Les types de stockage d'AllSync : le téléphone lui-même et les quatre protocoles réseau retenus.
 * Pas de cloud propriétaire, ni clé USB, ni carte SD.
 */
enum class StorageType(
    /** Port par défaut proposé dans le formulaire d'ajout, null pour le téléphone. */
    val defaultPort: Int?,
) {
    /** Stockage interne du téléphone. */
    PHONE(null),

    /** NAS en SMB (partage Windows / Samba). */
    SMB(445),

    /** Serveur en SFTP (SSH). */
    SFTP(22),

    /** Cloud perso en WebDAV, dont Nextcloud. */
    WEBDAV(443),

    /** Serveur FTP ou FTPS (port 990 en FTPS implicite). */
    FTP(21),
    ;

    val isRemote: Boolean get() = this != PHONE
}
