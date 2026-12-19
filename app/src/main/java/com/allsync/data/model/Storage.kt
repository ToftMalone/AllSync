package com.allsync.data.model

import java.time.LocalDateTime

/** Joignabilité d'un stockage, testée à l'ouverture de l'onglet Stockages. */
enum class StorageStatus { Online, Offline, Unknown }

/** Comment AllSync s'identifie auprès d'un stockage distant. */
enum class StorageAuth { None, Password, SshKey }

/**
 * Un stockage : le téléphone ou un serveur du réseau. Les mots de passe et clés ne sont jamais dans ce modèle (ils
 * iront dans le Keystore).
 *
 * @property share partage SMB ou chemin de base WebDAV (« /remote.php/dav/files/… »), null sinon.
 * @property secure FTPS pour FTP, HTTPS pour WebDAV.
 * @property lastSeenAt dernière fois que le stockage a répondu (« vu il y a 3 jours »).
 */
data class Storage(
    val id: Long,
    val type: StorageType,
    val name: String,
    val host: String? = null,
    val port: Int? = type.defaultPort,
    val username: String? = null,
    val share: String? = null,
    val secure: Boolean = false,
    val auth: StorageAuth = if (type == StorageType.PHONE) StorageAuth.None else StorageAuth.Password,
    val freeBytes: Long? = null,
    val totalBytes: Long? = null,
    val status: StorageStatus = StorageStatus.Unknown,
    val lastSeenAt: LocalDateTime? = null,
) {
    /** Part occupée (0..1) quand le stockage donne sa capacité. */
    val usedFraction: Float?
        get() {
            val total = totalBytes ?: return null
            val free = freeBytes ?: return null
            return if (total <= 0) null else ((total - free).toFloat() / total).coerceIn(0f, 1f)
        }

    val isPhone: Boolean get() = type == StorageType.PHONE
}
