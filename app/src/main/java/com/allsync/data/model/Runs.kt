package com.allsync.data.model

import java.time.Duration
import java.time.LocalDateTime

/** Ce qui est arrivé à un fichier pendant une synchro (liste « Activité »). */
enum class ActivityDirection { Sent, Received, Unchanged, Conflict }

data class ActivityItem(
    val id: Long,
    val fileName: String,
    val direction: ActivityDirection,
    val sizeBytes: Long,
) {
    val kind: FileKind get() = FileKind.of(fileName)
}

/**
 * Une synchro en cours (Synchro en cours, hero de l'Accueil).
 *
 * @property sourceFiles nombre de fichiers de la source (« 1 248 fichiers ») et [sourceBytes] leur taille ;
 *   [destinationBytes] taille côté destination.
 * @property activity derniers fichiers traités, le plus récent en premier.
 */
data class SyncRun(
    val runId: Long,
    val jobId: Long,
    val startedAt: LocalDateTime,
    val totalFiles: Int,
    val doneFiles: Int,
    val sentFiles: Int,
    val receivedFiles: Int,
    val conflicts: Int,
    val bytesPerSecond: Long,
    val sourceFiles: Int,
    val sourceBytes: Long,
    val destinationBytes: Long,
    val paused: Boolean = false,
    val activity: List<ActivityItem> = emptyList(),
    /** Étape en cours (« Connexion… », « Comparaison… ») ; Transferring une fois le plan fait. */
    val phase: com.allsync.sync.SyncPhase = com.allsync.sync.SyncPhase.Transferring,
    val deletedFiles: Int = 0,
    val errors: Int = 0,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    /** Rien ne tourne : en pause mais arrêtée par Android, ou reprise demandée et pas encore repartie. */
    val atRest: Boolean = false,
) {
    /** Avancement 0..1 (barres), sur la même base que [percent]. */
    val fraction: Float
        get() {
            val total = progressWeight(totalBytes, totalFiles)
            return if (total <= 0) 1f
            else (progressWeight(doneBytes, doneFiles).toDouble() / total).toFloat().coerceIn(0f, 1f)
        }

    /** Mise en pause par l'utilisateur, puis arrêtée par Android : elle attend « Reprendre » sans rien occuper. */
    val pausedAtRest: Boolean get() = atRest && paused

    /** Avancement en pour cent (« 62 % »), le même que dans la notification. */
    val percent: Int get() = progressPercent(doneBytes, totalBytes, doneFiles, totalFiles) ?: 100
}

/**
 * Ce que pèse chaque action dans l'avancement, en plus des octets qu'elle copie : supprimer, renommer ou créer un dossier
 * ne copie rien mais prend du temps. Assez petit pour que les gros fichiers gardent leur poids.
 */
private const val ACTION_WEIGHT_BYTES = 512L * 1024

private fun progressWeight(bytes: Long, actions: Int): Long = bytes + actions * ACTION_WEIGHT_BYTES

/**
 * Le pourcentage d'une synchro, arrondi vers le bas : en volume copié, pour qu'un gros fichier ne le bloque pas près de
 * la fin, plus un petit poids par action ([ACTION_WEIGHT_BYTES]), pour que 100 % attende aussi les suppressions. Sans
 * rien à copier, il revient donc à compter les actions. Null quand il n'y a rien à faire.
 */
fun progressPercent(doneBytes: Long, totalBytes: Long, doneFiles: Int, totalFiles: Int): Int? {
    val total = progressWeight(totalBytes, totalFiles)
    if (total <= 0) return null
    return (progressWeight(doneBytes, doneFiles) * 100 / total).toInt().coerceIn(0, 100)
}

/** Issue d'une synchro passée. */
enum class RunOutcome { Success, Conflicts, Failed }

/** Pourquoi une synchro a échoué (le texte vient des ressources, pas des données). */
sealed interface RunFailure {
    /** Stockage injoignable (« NAS injoignable, nouvel essai à 09:12 »). */
    data class StorageUnreachable(val storageId: Long) : RunFailure

    /** Identifiants refusés. */
    data class AuthRejected(val storageId: Long) : RunFailure

    /** Clé d'hôte SSH ou certificat TLS différent de celui accepté : rien n'est transféré (sécurité). */
    data class IdentityChanged(val storageId: Long) : RunFailure

    /**
     * Clé d'hôte SSH ou certificat TLS jamais accepté (stockage importé, ou enregistré sans « Tester ») : rien n'est
     * transféré tant que l'utilisateur ne l'a pas vérifié avec « Tester ». Ce n'est pas un changement d'identité.
     */
    data class IdentityUnknown(val storageId: Long) : RunFailure

    /**
     * Le certificat TLS du serveur est fait pour d'autres adresses ([names]) que celle du stockage : rien n'est transféré.
     * Ni un changement d'identité, ni une panne : c'est l'adresse enregistrée qui est à corriger.
     */
    data class CertificateMismatch(val storageId: Long, val names: List<String>) : RunFailure

    /** Dossier du job introuvable d'un côté (supprimé, partage renommé, clé débranchée…). */
    data class FolderMissing(val storageId: Long, val path: String) : RunFailure

    /**
     * Le dossier du job est là et se lit, mais n'a plus aucun fichier alors que la dernière synchro en avait vu : rien
     * n'a été touché. L'Analyse montre ce qui serait fait et permet de confirmer ([needsDeletionReview]).
     */
    data class FolderEmptied(val storageId: Long, val path: String) : RunFailure

    /** Plus de place sur le stockage. */
    data class NoSpace(val storageId: Long) : RunFailure

    /** Accès à tous les fichiers retiré au téléphone (MANAGE_EXTERNAL_STORAGE). */
    data object AllFilesAccessMissing : RunFailure

    /** Autorisation « Appareils à proximité / réseau local » refusée (Android 17). */
    data object LocalNetworkDenied : RunFailure

    /** Arrêtée par le système (limite de durée, contraintes perdues) sans pouvoir reprendre. */
    data object Interrupted : RunFailure

    /** Autre erreur ; [message] technique, montré seulement dans le détail. */
    data class Unexpected(val message: String) : RunFailure {
        /** Le garde-fou qui a arrêté la synchro avant toute action, null pour une autre erreur. */
        val guard: Guard?
            get() = when {
                message.startsWith(GUARD_MASS_DELETION) -> Guard.MassDeletion(
                    count = Regex("\\((\\d+) ").find(message)?.groupValues?.get(1)?.toIntOrNull(),
                    onPhone = "sur le téléphone" in message,
                )
                message.startsWith(GUARD_NESTED) -> Guard.NestedFolders
                else -> null
            }
    }

    /** Une protection du moteur, pas une panne : rien n'a été touché. */
    sealed interface Guard {
        /** Trop de suppressions pour les faire sans que l'Analyse les ait montrées ; [count] null si inconnu. */
        data class MassDeletion(val count: Int?, val onPhone: Boolean) : Guard

        /** Les deux dossiers du job sont l'un dans l'autre. */
        data object NestedFolders : Guard
    }

    companion object {
        /** Début du [Unexpected.message] des garde-fous du moteur (aussi dans les exécutions déjà enregistrées). */
        const val GUARD_MASS_DELETION = "garde-fou : suppression massive"
        const val GUARD_NESTED = "garde-fou : dossiers imbriqués"

        /** [Unexpected.message] d'un serveur FTPS qui exige la réutilisation de session TLS (texte dédié). */
        const val TLS_SESSION_REUSE = "ftps-session-reuse"

        /** [Unexpected.message] d'un serveur FTP qui ne sait pas chiffrer alors que le stockage le demande. */
        const val TLS_UNSUPPORTED = "ftps-unsupported"

        /**
         * [Unexpected.message] d'un job à recréer ([com.allsync.data.model.Job.invalidReason] : job v0.1 avec deux
         * dossiers du téléphone ou deux stockages distants) : le moteur refuse de le lancer, rien n'est touché.
         */
        const val JOB_INVALID = "job-invalid"

        /** [Unexpected.message] d'un job chiffré dont le mot de passe manque : rien n'est lu ni écrit. */
        const val ENCRYPTION_PASSWORD_MISSING = "encryption-password-missing"

        /** [Unexpected.message] d'un job chiffré dont rien, dans le dossier distant, ne se déchiffre : rien n'est touché. */
        const val ENCRYPTED_FOLDER_UNREADABLE = "encrypted-folder-unreadable"

        /** [Unexpected.message] d'un job non chiffré dont le dossier distant l'est : rien n'est touché. */
        const val FOLDER_ENCRYPTED = "folder-encrypted"
    }
}

/** Suppression massive ou dossier vidé : l'Analyse montre ce qui serait fait et permet de le confirmer. */
val RunFailure?.needsDeletionReview: Boolean
    get() = this is RunFailure.FolderEmptied ||
        (this as? RunFailure.Unexpected)?.guard is RunFailure.Guard.MassDeletion

/** Job chiffré sans mot de passe, dossier illisible avec lui, ou dossier chiffré sans l'option : l'étape « Options » du job permet de le saisir. */
val RunFailure?.needsEncryptionPassword: Boolean
    get() = this is RunFailure.Unexpected &&
        (message == RunFailure.ENCRYPTION_PASSWORD_MISSING || message == RunFailure.ENCRYPTED_FOLDER_UNREADABLE ||
            message == RunFailure.FOLDER_ENCRYPTED)

/** Ce qui a lancé une synchro (« automatique » dans l'Historique = tout sauf [Manual]). */
enum class RunTrigger {
    /** « Synchroniser », « Tout lancer », « Synchroniser N fichiers ». */
    Manual,

    /** Planification périodique (WorkManager). */
    Scheduled,

    /** « À chaque nouveau fichier » (déclencheur de contenu). */
    NewFile,

    /** Nouvel essai automatique après un échec passager. */
    Retry,

    /** Reprise d'une synchro interrompue. */
    Resume,
    ;

    val automatic: Boolean get() = this != Manual
}

/** Un fichier qu'une synchro n'a pas pu traiter (« 12 fichiers non copiés · accès refusé »). */
data class FileError(
    val path: String,
    val kind: FileErrorKind,
    /** Message technique (exception), montré seulement en détail. */
    val message: String? = null,
)

/** Pourquoi un fichier n'a pas été copié. */
enum class FileErrorKind { AccessDenied, NotFound, NoSpace, NameNotAllowed, TooLarge, Changed, Network, Undecryptable, Other }

/**
 * Une ligne d'historique, et le résultat d'une synchro (Synchro terminée).
 *
 * @property at fin de la synchro.
 * @property automatic lancée par une planification ou un déclencheur, pas à la main.
 * @property retryAt nouvel essai prévu après un échec.
 */
data class HistoryEntry(
    val runId: Long,
    val jobId: Long,
    val at: LocalDateTime,
    val duration: Duration,
    val outcome: RunOutcome,
    val automatic: Boolean = false,
    val sent: Int = 0,
    val sentBytes: Long = 0,
    val received: Int = 0,
    val receivedBytes: Long = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val unchanged: Int = 0,
    val failure: RunFailure? = null,
    val retryAt: LocalDateTime? = null,
    val nextRunAt: LocalDateTime? = null,
    /** Fichiers supprimés (Miroir : côté destination ; Bidirectionnel : des deux côtés). */
    val deleted: Int = 0,
    /** Fichiers déplacés (« … puis supprimer ») : supprimés du côté qui envoie après une copie vérifiée. */
    val moved: Int = 0,
    /** Fichiers renommés ou déplacés sur place au lieu d'être recopiés. */
    val renamed: Int = 0,
    /** Erreurs de fichier les plus fréquentes, pour « accès refusé » (vide si [errors] = 0). */
    val mainErrorKind: FileErrorKind? = null,
) {
    /** Fichiers transférés (« 296 fichiers »). */
    val files: Int get() = sent + received

    /**
     * Éléments supprimés sans qu'une copie de cette synchro le dise déjà (« envoyés puis supprimés ») : les suppressions,
     * et les déplacements dont la copie était faite avant.
     */
    val removed: Int get() = deleted + (moved - files).coerceAtLeast(0)

    /** Finie, mais des fichiers n'ont pas été copiés : « Incomplète ». */
    val incomplete: Boolean get() = outcome == RunOutcome.Success && errors > 0

    /** Volume transféré (« 408 Mo »). */
    val bytes: Long get() = sentBytes + receivedBytes
}

/** Une synchro vient de se terminer ([runId] = sa ligne d'historique). */
data class FinishedRun(val jobId: Long, val runId: Long)
