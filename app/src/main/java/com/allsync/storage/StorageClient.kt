package com.allsync.storage

import java.io.Closeable
import java.io.InputStream

/**
 * Accès à un stockage (téléphone, SMB, SFTP, WebDAV, FTP/FTPS) par des primitives simples. Contrat commun à tous les
 * protocoles (docs/spec/etape2.md §4) :
 *
 * - **Chemins** absolus dans le stockage, séparés par `/`, commençant par `/` ; `/` = racine (racine du partage SMB, de
 *   l'URL de base WebDAV, du dossier de connexion FTP/SFTP, de `/storage/emulated/0` pour le téléphone). Jamais de `/`
 *   final sauf pour la racine. Utiliser [StoragePaths] pour les construire.
 * - **Dates** en millisecondes epoch UTC ; null quand le protocole ne la donne pas.
 * - **Erreurs** : toute erreur est une [StorageException] portant un [StorageError] ; jamais d'IOException brute. Les
 *   annulations de coroutine (`CancellationException`) passent telles quelles.
 * - **Fils** : chaque fonction `suspend` bascule elle-même sur `Dispatchers.IO` ; les flux renvoyés sont bloquants et
 *   doivent être lus ou fermés sur `Dispatchers.IO`.
 * - **Connexion** paresseuse : la première opération connecte ; une connexion perdue est rétablie une fois, puis
 *   [StorageError.Unreachable]. Un client n'est pas partagé entre deux coroutines qui transfèrent en même temps (FTP n'a
 *   qu'un canal) : le moteur ouvre un client par côté, et une autre paire pour chaque copie simultanée.
 * - **Sécurité des données** : [upload] écrit exactement le chemin donné (le moteur lui donne un nom temporaire puis
 *   appelle [rename]) ; [delete] refuse un dossier non vide ; [rename] n'écrase jamais une cible existante sauf si
 *   `replace = true` ET [StorageCapabilities.atomicReplace].
 */
interface StorageClient : Closeable {
    /** Ce que le protocole sait faire ; constant pour une instance. */
    val capabilities: StorageCapabilities

    /**
     * Se connecte et s'identifie, puis lit l'espace libre si possible. Utilisé par « Tester » et par le test de
     * joignabilité de l'onglet Stockages. Lance [StorageError.FingerprintUnknown] au premier contact SFTP/TLS non épinglé.
     */
    suspend fun testConnection(): ConnectionInfo

    /** L'entrée à [path], ou null si elle n'existe pas. */
    suspend fun stat(path: String): RemoteEntry?

    /**
     * Les enfants directs du dossier [path] (sans `.` ni `..`), dans un ordre quelconque. Les liens symboliques sont
     * suivis pour les fichiers, jamais pour les dossiers (pas de boucle). Lance [StorageError.NotFound] si le dossier
     * n'existe pas et [StorageError.NotADirectory] si c'est un fichier.
     *
     * Une liste n'est **jamais incomplète en silence** : un élément qui existe mais que le client ne sait pas suivre ou
     * nommer (lien vers un dossier, lien cassé ou refusé, nom illisible) est rendu avec [RemoteEntry.skipped] non nul,
     * pour que personne ne le prenne pour un fichier supprimé. Qui lit une liste doit traiter ces entrées à part : ni
     * copie, ni suppression, ni affichage.
     */
    suspend fun list(path: String): List<RemoteEntry>

    /**
     * Ouvre le fichier [path] en lecture à partir de [offset] octets (reprise). Le flux doit être fermé ; sa fermeture
     * termine proprement le transfert côté protocole (FTP : `completePendingCommand`). Si [offset] > 0 et que le
     * protocole ne sait pas reprendre ([StorageCapabilities.resumeRead] faux), lance [StorageError.Unsupported].
     */
    suspend fun openRead(path: String, offset: Long = 0): InputStream

    /**
     * Écrit [source] (lu jusqu'à la fin, non fermé) dans le fichier [path], qui est créé ou remplacé. Avec [append] vrai,
     * ajoute à la fin d'un fichier existant (reprise d'un envoi partiel ; seulement si [StorageCapabilities.resumeWrite]).
     * [length] : taille attendue si connue (−1 sinon), utile à WebDAV (Content-Length). [onProgress] reçoit le nombre
     * total d'octets écrits par cet appel, au moins toutes les 256 Kio. Le dossier parent doit exister.
     *
     * Le moteur n'appelle jamais [upload] directement sur le nom final d'un fichier existant : il écrit `…allsync-part`
     * puis appelle [rename] (docs/spec/etape2.md §5.7).
     */
    suspend fun upload(
        path: String,
        source: InputStream,
        length: Long = -1,
        append: Boolean = false,
        onProgress: (Long) -> Unit = {},
    )

    /** Crée le dossier [path] et ses parents manquants ; sans effet s'il existe déjà. */
    suspend fun mkdirs(path: String)

    /**
     * Supprime le fichier ou le dossier **vide** [path]. Sans effet s'il n'existe déjà plus. Un dossier non vide lance
     * [StorageError.DirectoryNotEmpty] : la récursivité est l'affaire du moteur, qui décide fichier par fichier.
     */
    suspend fun delete(path: String)

    /**
     * Renomme ou déplace [from] vers [to] dans le même stockage (le parent de [to] doit exister). Si [to] existe : avec
     * `replace = false`, lance [StorageError.AlreadyExists] ; avec `replace = true`, le remplace de façon atomique si
     * [StorageCapabilities.atomicReplace], sinon lance [StorageError.Unsupported] (le moteur fait alors l'échange en trois
     * renommages).
     */
    suspend fun rename(from: String, to: String, replace: Boolean = false)

    /**
     * Fixe la date de modification de [path]. Renvoie faux si le protocole ou le serveur ne le permet pas (le moteur
     * mémorise alors la date réelle relue avec [stat]).
     */
    suspend fun setModified(path: String, modifiedAt: Long): Boolean

    /** Espace libre et total du volume qui contient [path], ou null si le protocole ne le donne pas. */
    suspend fun space(path: String = "/"): SpaceInfo?

    /** Ferme la connexion ; idempotent, ne lance rien. */
    override fun close()
}

/**
 * Une entrée d'un dossier.
 *
 * @property path chemin complet dans le stockage (voir [StorageClient]).
 * @property size taille en octets (0 pour un dossier).
 * @property modifiedAt date de modification en ms epoch UTC, null si inconnue.
 * @property etag ETag WebDAV (ou équivalent), null ailleurs.
 * @property skipped non nul : l'élément existe mais n'est pas utilisable, et tout ce qui est à ce chemin ou dessous est
 *   **inconnu** (pas absent). Seul [path] a alors un sens. Uniquement dans le résultat de [StorageClient.list].
 * @property alias le nom sous lequel le serveur montre cet élément quand ce n'est pas le vrai (Samba : « CSHOFG~F » pour
 *   « Vol. 2. ») ; [path] porte le vrai nom. Uniquement dans le résultat de [StorageClient.list].
 */
data class RemoteEntry(
    val path: String,
    val isDirectory: Boolean,
    val size: Long = 0,
    val modifiedAt: Long? = null,
    val etag: String? = null,
    val skipped: SkippedEntry? = null,
    val alias: String? = null,
) {
    val name: String get() = StoragePaths.name(path)
}

/** Pourquoi [StorageClient.list] rend un élément sans pouvoir s'en servir ([RemoteEntry.skipped]). */
enum class SkippedEntry {
    /**
     * Lien symbolique non suivi (vers un dossier, cassé, en boucle, cible refusée) ou élément spécial (tube, prise…).
     * Situation normale, à ne pas signaler comme une erreur à chaque passage.
     */
    NotFollowed,

    /**
     * Nom que le client n'a pas su décoder (pas de l'UTF-8) : le chemin ne peut pas être renvoyé au serveur. À signaler
     * ([StorageError.NameNotAllowed]). Plusieurs entrées d'un dossier peuvent alors porter le même chemin.
     */
    UndecodableName,
}

/** Espace d'un volume, en octets. */
data class SpaceInfo(val freeBytes: Long, val totalBytes: Long?)

/**
 * Résultat de [StorageClient.testConnection].
 *
 * @property fingerprint empreinte présentée par le serveur (SSH ou TLS), pour l'afficher dans le formulaire.
 * @property serverInfo bannière ou nom du serveur, pour le détail (« OpenSSH_9.6 », « Samba 4.19 »…).
 */
data class ConnectionInfo(
    val space: SpaceInfo? = null,
    val fingerprint: String? = null,
    val serverInfo: String? = null,
    /** SMB : faux si la connexion a dû se faire sans chiffrement (signalé dans le détail du stockage) ; null ailleurs. */
    val encrypted: Boolean? = null,
)

/**
 * Capacités d'un protocole, que le moteur consulte au lieu de tester le type de stockage.
 *
 * @property mtimeToleranceMs écart de dates jugé « identique » (FTP sans MFMT/MLSD : 60 s ; SMB et FAT : 2 s ;
 *   WebDAV : 1 s ; SFTP et téléphone : 1 s).
 * @property setModified [StorageClient.setModified] fonctionne (sinon le moteur garde la date relue après envoi).
 * @property atomicReplace [StorageClient.rename] avec `replace = true` remplace en une opération.
 * @property resumeRead lecture à partir d'un décalage.
 * @property resumeWrite écriture en ajout (reprise d'un envoi interrompu).
 * @property caseInsensitive noms insensibles à la casse (SMB, et souvent le téléphone) : « A.jpg » et « a.jpg » sont le
 *   même fichier.
 * @property maxNameBytes longueur maximale d'un nom de fichier, en octets UTF-8.
 * @property forbiddenNameChars caractères refusés dans un nom (SMB : `\ : * ? " < > |`).
 * @property mangledNames le serveur montre certains noms sous un autre ([isMangled]) : ne pas en créer.
 */
data class StorageCapabilities(
    val mtimeToleranceMs: Long = 1_000,
    val setModified: Boolean = true,
    val atomicReplace: Boolean = false,
    val resumeRead: Boolean = true,
    val resumeWrite: Boolean = false,
    val caseInsensitive: Boolean = false,
    val maxNameBytes: Int = 255,
    val forbiddenNameChars: String = "",
    val mangledNames: Boolean = false,
) {
    /**
     * SMB : [name] serait accepté puis montré sous un autre nom (vérifié sur Samba 4.19) : il finit par un point ou une
     * espace, ou c'est un nom d'appareil DOS, avec ou sans extension.
     */
    fun isMangled(name: String): Boolean =
        mangledNames && (name.endsWith('.') || name.endsWith(' ') || DOS_NAME.matches(name))

    private companion object {
        val DOS_NAME = Regex("""(?:AUX|CON|NUL|PRN|COM[1-4]|LPT[1-4])(?:\..*)?""", RegexOption.IGNORE_CASE)
    }
}
