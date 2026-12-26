package com.allsync.data

import com.allsync.data.config.ImportResult
import com.allsync.data.model.Alert
import com.allsync.data.model.Analysis
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.DashboardSummary
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.FileError
import com.allsync.data.model.FinishedRun
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.PermissionState
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.SyncRun
import com.allsync.storage.StorageSecret
import com.allsync.sync.RunState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Les données d'AllSync telles que l'interface les voit : stockages, jobs, historique, synchros en cours, tableau de
 * bord. Deux implémentations : [RealRepository] (Room + moteur + exécution en arrière-plan, l'app) et
 * `FakeRepository`, côté tests (valeurs des maquettes : banc de captures, aperçus, tests d'écran).
 *
 * Règles : les `StateFlow` sont lisibles depuis le fil principal ; les fonctions `suspend` font leurs entrées/sorties
 * elles-mêmes hors du fil principal ; les fonctions non suspendues ne bloquent jamais (elles lancent le travail dans la
 * portée de l'application). Les lectures par id ([storage], [job], [historyEntry]) lisent la dernière valeur des flux.
 */
interface AllSyncRepository {
    val storages: StateFlow<List<Storage>>
    val jobs: StateFlow<List<Job>>

    /** Historique (synchros terminées), le plus récent en premier, 90 jours. */
    val history: StateFlow<List<HistoryEntry>>

    /** Nombre de synchros du mois en cours (« 126 synchros en décembre »). */
    val runsThisMonth: StateFlow<Int>

    /** Synchros en cours, par id de job. */
    val runs: StateFlow<Map<Long, SyncRun>>

    /** Émis quand une synchro se termine (la navigation remplace alors Synchro en cours par Synchro terminée). */
    val finishedRuns: SharedFlow<FinishedRun>

    /** Dernière analyse de chaque job, par id de job (voir [analyze]). */
    val analyses: StateFlow<Map<Long, Analysis>>

    /** Choses à vérifier (onglet Accueil, section « À vérifier »), triées. */
    val alerts: StateFlow<List<Alert>>

    /** Le tableau de bord de l'onglet Accueil. */
    val dashboard: StateFlow<DashboardSummary>

    /** Autorisations système (tableau de bord, Réglages, Autorisations). */
    val permissions: StateFlow<PermissionState>

    /** Analyses qui ont échoué (stockage injoignable…), par id de job ; effacé au prochain [analyze]. */
    val analysisErrors: StateFlow<Map<Long, StorageTestResult.Failed>>

    fun storage(id: Long): Storage?
    fun job(id: Long): Job?
    fun historyEntry(runId: Long): HistoryEntry?

    // ---- Stockages ----

    /**
     * Ajoute (id 0) ou remplace un stockage ; renvoie son id. [secret] non nul remplace le mot de passe ou la clé dans
     * le coffre ; null garde celui déjà enregistré. Lève [SecretNotSavedException] si le stockage est enregistré mais que
     * le coffre a refusé le secret : réessayer avec l'id donné, sinon le stockage serait ajouté deux fois.
     */
    suspend fun saveStorage(storage: Storage, secret: StorageSecret? = null): Long

    /** Supprime un stockage et son secret. Faux (rien n'est supprimé) s'il sert encore à un job (Q57). */
    suspend fun deleteStorage(id: Long): Boolean

    /** « Tester » : connexion avec ces réglages et ce secret (null = celui du coffre), sans rien enregistrer. */
    suspend fun testStorage(storage: Storage, secret: StorageSecret? = null): StorageTestResult

    /** Teste la joignabilité de tous les stockages réseau (ouverture de l'onglet Stockages) et met à jour leur état. */
    fun refreshStorages()

    /** « Ignorer » sur l'alerte « stockage injoignable » (jusqu'à ce qu'il réponde de nouveau). */
    fun ignoreAlert(alert: Alert)

    // ---- Jobs ----

    /** Ajoute (id 0) ou remplace un job, le reprogramme ; renvoie son id. Changer le dossier distant ou local oublie l'état ;
     * changer un réglage que la synchro lit (dossiers, méthode, filtres, conflits) arrête celle qui tourne, sans relance ;
     * un job dont le dossier distant est sur le téléphone ou le dossier local ailleurs est enregistré invalide (désactivé).
     *
     * [encryptionPassword] : mot de passe tapé pour un job chiffré ([com.allsync.data.model.JobOptions.encrypt]), null pour
     * garder celui du coffre. Le même que l'ancien ne change rien ; un autre oublie l'état, comme un autre dossier. Lève
     * [EncryptionPasswordNotSavedException] si le coffre le refuse et [EncryptedFolderChangeException] s'il faut d'abord
     * choisir un autre dossier distant : dans les deux cas, rien n'est enregistré. */
    suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password? = null): Long

    /** Copie le job [id] sous le nom [name], désactivée, mot de passe de chiffrement compris ; renvoie son id. */
    suspend fun duplicateJob(id: Long, name: String): Long

    /** Supprime un job, son historique, ses conflits et sa planification (arrête sa synchro si elle tourne). */
    suspend fun deleteJob(id: Long)

    /** « Désactiver » / « Activer » (menu ⋮ du Détail) : plus de synchro automatique, le bouton reste. */
    suspend fun setJobEnabled(id: Long, enabled: Boolean)

    /** Lance l'analyse du job ; le résultat arrive dans [analyses] (ou [analysisErrors]). */
    fun analyze(jobId: Long)

    /** Tranche un conflit de l'analyse du job (null = « À trancher » à nouveau). */
    fun resolveConflict(jobId: Long, conflictId: Long, choice: ConflictChoice?)

    /** Applique la même décision à tous les conflits encore à trancher du job (« Règle pour tous les conflits »). */
    fun resolveAllConflicts(jobId: Long, choice: ConflictChoice)

    /**
     * Lance une synchro (sans effet si elle tourne déjà) ; renvoie l'id de l'exécution, ou 0 si pas encore connu.
     * [fromAnalysis] : lancée par « Synchroniser N fichiers » de l'Analyse, qui a montré les suppressions ; seule
     * celle-là reprend le plan de l'Analyse (les autres relisent les deux dossiers) et passe les garde-fous
     * « suppression massive » et « dossier vidé ». Si cette analyse n'est plus valable
     * (plus de 10 min, réglages changés), rien n'est lancé : elle est refaite et [ANALYSIS_EXPIRED] est renvoyé.
     */
    fun startSync(jobId: Long, fromAnalysis: Boolean = false): Long
    fun pauseSync(jobId: Long)
    fun resumeSync(jobId: Long)

    /** Arrête la synchro sans l'enregistrer comme terminée. */
    fun stopSync(jobId: Long)

    /** « Tout lancer » : lance tous les jobs actifs qui ne tournent pas, l'un après l'autre. */
    fun startAll()

    /** Fichiers non copiés d'une exécution (détail de « 12 fichiers non copiés · accès refusé »). */
    suspend fun fileErrors(runId: Long): List<FileError>

    /** Où en est une exécution, même arrêtée ou interrompue (hors de l'historique) ; null si elle n'existe plus. */
    suspend fun runState(runId: Long): RunState?

    // ---- Parcourir ----

    /** Contenu d'un dossier d'un stockage, dossiers d'abord, par ordre alphabétique. Lance StorageException. */
    suspend fun listFolder(storageId: Long, path: String): List<FolderEntry>

    /** « Nouveau dossier ici » : crée [name] dans [parent] ; renvoie le chemin créé. Lance StorageException. */
    suspend fun createFolder(storageId: Long, parent: String, name: String): String

    /** Appareils trouvés sur le réseau local, au fil de la recherche. */
    fun discoverDevices(): Flow<List<DiscoveredDevice>>

    // ---- Configuration ----

    /** Export JSON sans secret (Réglages). */
    suspend fun exportConfig(): String

    /** Import d'un export (Bienvenue, Réglages). Lance ConfigFormatException si le fichier n'est pas valide. */
    suspend fun importConfig(json: String): ImportResult

    /** CSV de l'historique (filtre en cours : [entries]), `;`, UTF-8 avec BOM (Q51). */
    fun historyCsv(entries: List<HistoryEntry>): String

    companion object {
        /** [startSync] n'a rien lancé : l'analyse n'était plus valable, elle est en train d'être refaite. */
        const val ANALYSIS_EXPIRED = -1L
    }
}

/** Le stockage [storageId] est enregistré, mais pas son mot de passe ni sa clé : le coffre chiffré ne répond pas. */
class SecretNotSavedException(val storageId: Long, cause: Throwable) : Exception("secret non enregistré", cause)

/** Le coffre chiffré a refusé le mot de passe de chiffrement d'un job : le job n'est pas enregistré. */
class EncryptionPasswordNotSavedException(cause: Throwable) : Exception("mot de passe de chiffrement non enregistré", cause)

/**
 * Le chiffrement du job change alors que son dossier distant contient déjà des fichiers faits autrement : il faut un autre
 * dossier distant, qui ne contienne pas l'ancien et n'y soit pas. Rien n'est enregistré. [unverified] : on n'a pas pu
 * voir si le dossier a des fichiers de l'ancien mot de passe ; il suffit peut-être de réessayer quand le stockage répond.
 */
class EncryptedFolderChangeException(val unverified: Boolean = false) : Exception("chiffrement changé dans le même dossier distant")
