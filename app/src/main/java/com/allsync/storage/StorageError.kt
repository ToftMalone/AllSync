package com.allsync.storage

import java.io.IOException

/**
 * Pourquoi une opération de stockage a échoué. Chaque protocole traduit ses exceptions vers ces cas (table de
 * correspondance dans docs/spec/etape2.md §4.3) ; l'interface choisit le texte, le moteur décide de la suite :
 *
 * - [connectionLevel] vrai : toute la synchro s'arrête (rien ne sert d'essayer le fichier suivant) ;
 * - [transient] vrai : un nouvel essai plus tard peut réussir (réseau, serveur occupé).
 */
sealed interface StorageError {
    val connectionLevel: Boolean get() = false
    val transient: Boolean get() = false

    /** Hôte introuvable, refus de connexion, délai dépassé, Wi-Fi absent, connexion coupée en route. */
    data class Unreachable(val detail: String? = null) : StorageError {
        override val connectionLevel get() = true
        override val transient get() = true
    }

    /** Android 17 : autorisation « réseau local » refusée (EPERM sur une adresse locale). */
    data object LocalNetworkDenied : StorageError {
        override val connectionLevel get() = true
    }

    /** Identifiants refusés (mot de passe, clé, utilisateur). */
    data object AuthFailed : StorageError {
        override val connectionLevel get() = true
    }

    /** Mot de passe ou clé introuvable dans le coffre (supprimé, coffre réinitialisé) : il faut le ressaisir. */
    data object SecretMissing : StorageError {
        override val connectionLevel get() = true
    }

    /** Premier contact : empreinte SSH/TLS non encore acceptée. */
    data class FingerprintUnknown(val fingerprint: String) : StorageError {
        override val connectionLevel get() = true
    }

    /** L'empreinte du serveur n'est plus celle acceptée : on refuse de continuer. */
    data class FingerprintChanged(val expected: String, val actual: String) : StorageError {
        override val connectionLevel get() = true
    }

    /** Certificat TLS invalide pour une autre raison (expiré, mauvais nom) et non épinglé. */
    data class TlsError(val detail: String? = null) : StorageError {
        override val connectionLevel get() = true

        companion object {
            /** [detail] d'un serveur FTPS qui exige la réutilisation de session TLS (pas encore gérée, §12 Q14). */
            const val SESSION_REUSE = "session-reuse"
        }
    }

    /** Partage SMB introuvable ou URL de base WebDAV inexistante. */
    data class ShareNotFound(val share: String?) : StorageError {
        override val connectionLevel get() = true
    }

    /** Accès à tous les fichiers (MANAGE_EXTERNAL_STORAGE) retiré : le téléphone n'est plus lisible. */
    data object AllFilesAccessMissing : StorageError {
        override val connectionLevel get() = true
    }

    /** Fichier ou dossier inexistant. */
    data class NotFound(val path: String) : StorageError

    /** La cible d'un renommage existe déjà. */
    data class AlreadyExists(val path: String) : StorageError

    /** Lecture ou écriture refusée sur ce chemin (droits du serveur, dossier en lecture seule). */
    data class AccessDenied(val path: String) : StorageError

    /** Plus de place (ou quota dépassé). */
    data object NoSpace : StorageError

    /** Un dossier était attendu. */
    data class NotADirectory(val path: String) : StorageError

    /** Un fichier était attendu. */
    data class IsADirectory(val path: String) : StorageError

    /** [StorageClient.delete] sur un dossier non vide. */
    data class DirectoryNotEmpty(val path: String) : StorageError

    /** Nom refusé par le stockage (caractère interdit, trop long). */
    data class NameNotAllowed(val path: String) : StorageError

    /** Fichier ouvert / verrouillé par un autre programme (SMB sharing violation, 423 Locked WebDAV). */
    data class Busy(val path: String) : StorageError {
        override val transient get() = true
    }

    /** Opération que ce protocole ou ce serveur ne sait pas faire. */
    data class Unsupported(val operation: String) : StorageError

    /**
     * Réponse inattendue du serveur (code FTP, statut HTTP, statut SMB) : [detail] pour le journal. [redirect] : adresse
     * vers laquelle un serveur WebDAV renvoie, que l'utilisateur doit enregistrer à la place de la sienne.
     */
    data class Protocol(val detail: String, val redirect: String? = null) : StorageError {
        override val transient get() = true
    }

    /** Autre erreur d'entrée/sortie. */
    data class Io(val detail: String? = null) : StorageError {
        override val transient get() = true
    }
}

/** L'exception unique des clients de stockage. */
class StorageException(val error: StorageError, cause: Throwable? = null) :
    IOException(error.toString(), cause)

/** Raccourci : `throw storageError(StorageError.NoSpace, e)`. */
fun storageError(error: StorageError, cause: Throwable? = null) = StorageException(error, cause)
