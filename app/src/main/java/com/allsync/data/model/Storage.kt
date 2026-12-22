package com.allsync.data.model

import java.time.LocalDateTime

/** Joignabilité d'un stockage, testée à l'ouverture de l'onglet Stockages. */
enum class StorageStatus {
    Online,
    Offline,
    Unknown,

    /** Joignable, mais identifiants refusés (« Erreur d'identification »). */
    AuthError,

    /**
     * Joignable, mais son identité (clé SSH, certificat) n'a jamais été acceptée, a changé, ou est celle d'une autre
     * adresse : « Tester » dit quoi et la fait vérifier.
     */
    IdentityUnknown,
}

/** Comment AllSync s'identifie auprès d'un stockage distant. */
enum class StorageAuth { None, Password, SshKey }

/**
 * Un stockage : le téléphone ou un serveur du réseau. Les mots de passe et clés ne sont jamais dans ce modèle (ils
 * iront dans le Keystore).
 *
 * @property share partage SMB ou chemin de base WebDAV (« /remote.php/dav/files/… »), null sinon.
 * @property secure FTPS pour FTP, HTTPS pour WebDAV.
 * @property lastSeenAt dernière fois que le stockage a répondu (« vu il y a 3 jours »).
 * @property domain domaine Windows (SMB), facultatif.
 * @property implicitTls FTPS implicite (port 990) plutôt qu'explicite (AUTH TLS) ; sans effet si [secure] est faux.
 * @property passiveMode FTP passif (par défaut) ou actif.
 * @property pinnedFingerprint empreinte SHA-256 de la clé d'hôte SSH ou du certificat TLS acceptée au premier contact
 *   (« SHA256:… » pour SSH, hex séparé par « : » pour TLS) ; null tant que rien n'a été accepté.
 * @property offlineSince début de l'indisponibilité en cours (null si joignable ou jamais testé).
 * @property alertIgnoredAt « Ignorer » touché sur l'alerte « injoignable » du tableau de bord ; remis à null dès que le
 *   stockage répond de nouveau.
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
    val domain: String? = null,
    val implicitTls: Boolean = false,
    val passiveMode: Boolean = true,
    val pinnedFingerprint: String? = null,
    val offlineSince: LocalDateTime? = null,
    val alertIgnoredAt: LocalDateTime? = null,
    /** SMB : la dernière connexion a dû se faire sans chiffrement (serveur qui le refuse, ou négociation ramenée en 2.1). */
    val connectedUnencrypted: Boolean = false,
) {
    /**
     * Mot de passe et fichiers circulent en clair sur le réseau : FTP sans TLS, WebDAV en http, SMB sans chiffrement
     * (session invitée, ou repli). Signalé dans le détail du stockage, sans bloquer (§12).
     */
    val unencrypted: Boolean
        get() = when (type) {
            StorageType.FTP, StorageType.WEBDAV -> !secure
            StorageType.SMB -> connectedUnencrypted || auth == StorageAuth.None
            else -> false
        }

    /** Part occupée (0..1) quand le stockage donne sa capacité. */
    val usedFraction: Float?
        get() {
            val total = totalBytes ?: return null
            val free = freeBytes ?: return null
            return if (total <= 0) null else ((total - free).toFloat() / total).coerceIn(0f, 1f)
        }

    val isPhone: Boolean get() = type == StorageType.PHONE
}

/**
 * Vrai si le mot de passe ou la clé gardé pour [saved] ne doit pas servir au stockage modifié [this] sans être retapé :
 * autre type, autre hôte, ou connexion chiffrée devenue claire. Le coffre n'est alors jamais lu, ni pour « Tester », ni
 * pour « Enregistrer ». Le port, le partage, le compte ou le nom ne comptent pas : c'est toujours le même serveur.
 */
fun Storage.needsSecretAgain(saved: Storage): Boolean =
    auth != StorageAuth.None && (
        type != saved.type || !host.orEmpty().trim().equals(saved.host.orEmpty().trim(), ignoreCase = true) ||
            saved.secure && !secure
        )

/**
 * SFTP : le stockage modifié sans empreinte garde celle de [saved], même si l'hôte a changé. C'est le même NAS à une
 * nouvelle adresse, ou un autre serveur : « Tester » le dit alors (identité changée), au lieu d'un premier contact.
 */
fun Storage.keepingPin(saved: Storage?): Storage =
    if (pinnedFingerprint == null && saved?.pinnedFingerprint != null && type == StorageType.SFTP && saved.type == type) {
        copy(pinnedFingerprint = saved.pinnedFingerprint)
    } else {
        this
    }
