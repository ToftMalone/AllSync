package com.allsync.sync

import com.allsync.data.model.ActivityItem
import com.allsync.data.model.Conflict
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.storage.RemoteEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Le moteur de synchro (lot C, docs/spec/etape2.md §5). Il lit le job et l'état de la dernière synchro dans Room,
 * parcourt les deux côtés, classe chaque chemin, puis applique le plan en écrivant l'historique, les conflits et le
 * nouvel état au fil de l'eau. Il ne connaît ni Android (services, notifications) ni l'interface.
 */
interface SyncEngine {
    /**
     * Analyse (comparaison à blanc, écran Analyse) : rien n'est écrit sur les stockages. Les conflits trouvés sont
     * enregistrés dans la table `conflicts` (les choix déjà faits sont gardés) ; le plan peut être repassé à [run].
     * Lance [com.allsync.storage.StorageException] si un côté est injoignable.
     */
    suspend fun analyze(jobId: Long, listener: SyncListener = SyncListener.None): SyncPlan

    /**
     * Exécute une synchro et renvoie son bilan, écrit dans `runs`. Reprend d'elle-même l'exécution interrompue du job
     * s'il y en a une (`runs.state` Running/Paused/Interrupted). Respecte [control] : pause entre deux blocs, arrêt par
     * annulation de la coroutine (état Cancelled si [RunControl.stopReason] = User, Interrupted sinon). Ne lance pas
     * d'exception pour un échec de stockage : il est dans [SyncOutcome.failure].
     */
    suspend fun run(request: SyncRequest, control: RunControl, listener: SyncListener = SyncListener.None): SyncOutcome
}

/**
 * Une synchro à faire.
 *
 * @property plan plan d'une analyse récente, réutilisé s'il a moins de [SyncPlan.MAX_AGE_MS] et que le job n'a pas
 *   changé ([SyncPlan.jobSignature]) ; sinon le moteur refait l'analyse.
 */
data class SyncRequest(
    val jobId: Long,
    val trigger: RunTrigger,
    val plan: SyncPlan? = null,
)

/** Étape d'une exécution (affichée en tête de Synchro en cours). */
enum class SyncPhase { Connecting, Scanning, Comparing, Transferring, Finalizing }

/** État d'une exécution dans `runs.state`. */
enum class RunState {
    Running,
    Paused,

    /** Arrêtée par le système (limite de durée, contraintes, processus tué) : reprise à la prochaine exécution. */
    Interrupted,

    /** Arrêtée par l'utilisateur (« Arrêter la synchro ») : pas dans l'historique, pas de reprise. */
    Cancelled,

    /** Tout est fait. */
    Success,

    /** Finie, mais des fichiers n'ont pas pu être traités (`errors` > 0) — « Synchro terminée avec des erreurs ». */
    Partial,

    /** Finie, des conflits attendent une décision. */
    Conflicts,

    /** Pas finie : erreur de connexion ou autre arrêt fatal ([SyncOutcome.failure]). */
    Failed,
    ;

    val finished: Boolean get() = this == Success || this == Partial || this == Conflicts || this == Failed
}

/** Ce qu'une ligne du plan fait. Les chemins sont relatifs à la racine du job. */
enum class ActionType {
    /** Copier (créer ou remplacer) le fichier de la source vers la destination. */
    CopyToDestination,

    /** Copier de la destination vers la source (Bidirectionnel seulement). */
    CopyToSource,

    /** Créer le dossier côté destination. */
    MkdirOnDestination,

    /** Créer le dossier côté source (Bidirectionnel). */
    MkdirOnSource,

    /** Supprimer côté destination (Miroir, Bidirectionnel ; jamais en Sauvegarde). Dossiers : après leur contenu. */
    DeleteOnDestination,

    /** Supprimer côté source (Bidirectionnel seulement). */
    DeleteOnSource,

    /** « Les deux » : la version destination est renommée « nom (conflit AAAA-MM-JJ HHmm).ext », puis copies. */
    KeepBoth,

    /** Conflit non tranché : rien n'est touché, il reste « À trancher ». */
    Conflict,

    /** Déjà identiques des deux côtés : seul l'état est mis à jour (pas de transfert). */
    RecordState,

    /** Disparu des deux côtés : l'état est oublié. */
    ForgetState,
}

/** Avancement d'une action dans `run_items.status`. */
enum class ItemStatus { Pending, Done, Failed, Skipped }

/**
 * Une ligne du plan.
 *
 * @property key clé de comparaison ([com.allsync.storage.StoragePaths.matchKey]).
 * @property path chemin relatif (casse du côté qui fait foi pour l'action).
 * @property source état actuel côté source (null = absent) ; [destination] idem.
 * @property size octets à transférer (0 pour les actions sans transfert).
 */
data class PlannedAction(
    val key: String,
    val path: String,
    val type: ActionType,
    val isDirectory: Boolean,
    val source: RemoteEntry?,
    val destination: RemoteEntry?,
    val size: Long = 0,
)

/**
 * Le résultat d'une analyse.
 *
 * @property actions tout ce qui change, dans l'ordre d'exécution (dossiers créés avant leur contenu, suppressions de
 *   dossiers après leur contenu) ; sans les fichiers identiques non modifiés (comptés dans [identical]).
 * @property conflicts conflits trouvés (avec les choix déjà enregistrés), pour l'écran Analyse.
 * @property jobSignature empreinte des réglages du job qui changent le plan (chemins, mode, filtres, politique).
 */
data class SyncPlan(
    val jobId: Long,
    val createdAt: Long,
    val durationMs: Long,
    val actions: List<PlannedAction>,
    val conflicts: List<Conflict>,
    val compared: Int,
    val identical: Int,
    val ignored: Int,
    val sourceFiles: Int,
    val sourceBytes: Long,
    val destinationBytes: Long,
    val jobSignature: String,
    /**
     * Un remplacement coupé (`.allsync-swap-*`) attend d'être remis en place : le plan le compte comme s'il l'était,
     * mais il ne doit pas être réutilisé tel quel par [SyncEngine.run], qui refait l'analyse après la remise en place.
     */
    val pendingRecovery: Boolean = false,
    /**
     * Vrai seulement quand l'utilisateur a lancé la synchro depuis l'écran Analyse, qui montre le nombre de
     * suppressions : c'est la seule confirmation qui lève le garde-fou de suppression massive (§5.3).
     */
    val deletionsConfirmed: Boolean = false,
    /** Fichiers vus côté destination, et premier passage du job : pour le garde-fou quand le plan est réutilisé. */
    val destinationFiles: Int = -1,
    val firstSync: Boolean = false,
) {
    /** Fichiers à transférer (« À copier »). */
    val toCopy: Int
        get() = actions.count {
            !it.isDirectory && (it.type == ActionType.CopyToDestination || it.type == ActionType.CopyToSource)
        }

    /** Fichiers à supprimer côté destination ; [toDeleteOnSource] côté source. */
    val toDeleteOnDestination: Int
        get() = actions.count { it.type == ActionType.DeleteOnDestination && !it.isDirectory }
    val toDeleteOnSource: Int
        get() = actions.count { it.type == ActionType.DeleteOnSource && !it.isDirectory }

    /** Fichiers et dossiers à supprimer. */
    val toDelete: Int
        get() = actions.count { it.type == ActionType.DeleteOnDestination || it.type == ActionType.DeleteOnSource }

    val bytesToTransfer: Long get() = actions.sumOf { it.size }

    companion object {
        /** Au-delà, un plan d'analyse n'est plus réutilisé par [SyncEngine.run]. */
        const val MAX_AGE_MS = 10 * 60_000L
    }
}

/**
 * Avancement en direct d'une exécution (Synchro en cours, notification, hero du tableau de bord). Émis au plus toutes
 * les 250 ms et à chaque fichier terminé.
 *
 * @property recent derniers fichiers traités, le plus récent en premier (20 au plus).
 */
data class SyncProgress(
    val runId: Long,
    val jobId: Long,
    val startedAt: Long,
    val phase: SyncPhase,
    val totalFiles: Int = 0,
    val doneFiles: Int = 0,
    val sentFiles: Int = 0,
    val receivedFiles: Int = 0,
    val deletedFiles: Int = 0,
    val conflicts: Int = 0,
    val errors: Int = 0,
    val totalBytes: Long = 0,
    val doneBytes: Long = 0,
    val bytesPerSecond: Long = 0,
    val sourceFiles: Int = 0,
    val sourceBytes: Long = 0,
    val destinationBytes: Long = 0,
    val currentPath: String? = null,
    val recent: List<ActivityItem> = emptyList(),
)

/** Bilan d'une exécution (déjà écrit dans Room). [state] est toujours terminal ou Cancelled/Interrupted. */
data class SyncOutcome(
    val runId: Long,
    val jobId: Long,
    val state: RunState,
    val failure: RunFailure? = null,
)

/** Reçoit l'avancement. Appelé depuis le fil du moteur : ne pas bloquer. */
fun interface SyncListener {
    fun onProgress(progress: SyncProgress)

    companion object {
        val None = SyncListener { }
    }
}

/** Pourquoi une exécution est arrêtée. */
enum class StopReason {
    /** « Arrêter la synchro » : pas de reprise. */
    User,

    /** Système : `onStopJob`, `onTimeout` (6 h dataSync), contraintes perdues… : reprise plus tard. */
    System,
}

/**
 * Commandes d'une exécution en cours : pause, reprise, arrêt. Créé par [com.allsync.exec.RunRegistry] ; le moteur
 * appelle [checkpoint] entre deux fichiers et tous les 1 Mio dans une copie.
 */
class RunControl {
    private val _paused = MutableStateFlow(false)
    val paused: StateFlow<Boolean> = _paused.asStateFlow()

    /** Raison de l'arrêt demandé, lue par le moteur quand sa coroutine est annulée. */
    @Volatile
    var stopReason: StopReason? = null
        private set

    fun pause() {
        _paused.value = true
    }

    fun resume() {
        _paused.value = false
    }

    /** Note la raison ; l'appelant annule ensuite la coroutine du moteur. */
    fun requestStop(reason: StopReason) {
        if (stopReason == null) stopReason = reason
        _paused.value = false
    }

    /** Attend la fin de la pause (et lève l'annulation si la coroutine est annulée pendant l'attente). */
    suspend fun checkpoint() {
        if (_paused.value) _paused.first { !it }
    }
}
