package com.allsync.sync

import com.allsync.data.model.ActivityItem
import com.allsync.data.model.Conflict
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunTrigger
import com.allsync.data.model.Side
import com.allsync.storage.RemoteEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/**
 * Le moteur de synchro (docs/spec/etape2.md §5). Il lit le job et l'état de la dernière synchro dans Room,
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

    /**
     * « Arrêter » pour une synchro déjà coupée (mise en pause, puis arrêtée par le système) : même effet que sur une synchro
     * qui tourne. L'appelant garantit qu'aucune synchro du job ne tourne.
     */
    suspend fun abandon(jobId: Long) {}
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

/**
 * Ce qu'une ligne du plan fait. Les chemins sont relatifs à la racine du job.
 *
 * Dans le moteur, « source » = le dossier LOCAL du job (téléphone) et « destination » = le dossier DISTANT, quelle que
 * soit la méthode (v2) : `CopyToDestination` envoie, `CopyToSource` reçoit. Le sens vient de la méthode.
 */
enum class ActionType {
    /** Copier (créer ou remplacer) le fichier du téléphone vers le distant (envoi). */
    CopyToDestination,

    /** Copier du distant vers le téléphone (réception). */
    CopyToSource,

    /** Créer le dossier sur le distant. */
    MkdirOnDestination,

    /** Créer le dossier sur le téléphone. */
    MkdirOnSource,

    /** Supprimer sur le distant (Envoi miroir, À double sens). Dossiers : après leur contenu. */
    DeleteOnDestination,

    /** Supprimer sur le téléphone (Réception miroir, À double sens). */
    DeleteOnSource,

    /**
     * « Envoyer puis supprimer » : copier du téléphone vers le distant, vérifier la copie (taille, + SHA-256 avec
     * l'option), puis supprimer le fichier du téléphone. Si le distant a déjà le même fichier, seule la suppression
     * reste (après vérification) ; s'il en a une autre version, c'est un conflit et rien n'est supprimé.
     */
    MoveToDestination,

    /** « Réception puis suppression » : comme [MoveToDestination], du distant vers le téléphone. */
    MoveToSource,

    /**
     * Fichier renommé ou déplacé sur le téléphone : l'ancien ([PlannedAction.old]) prend le même nouveau nom sur le distant
     * (À double sens, Envoi miroir). Si ça ne se peut pas, le nouveau est copié puis l'ancien supprimé.
     */
    RenameOnDestination,

    /** Comme [RenameOnDestination], pour un fichier renommé sur le distant (À double sens, Réception miroir). */
    RenameOnSource,

    /**
     * « Les deux » : la version du côté qui reçoit est renommée « nom (conflit AAAA-MM-JJ HHmm).ext », puis copie sous
     * le nom d'origine ; à double sens, la copie renommée va aussi de l'autre côté.
     */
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
 * @property source état actuel côté local (téléphone, null = absent) ; [destination] idem côté distant.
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
    /**
     * Déplacement (« … puis supprimer ») dont la copie est déjà faite : le côté qui reçoit a le même fichier à
     * l'analyse (situation « identique »). Il ne reste qu'à vérifier puis supprimer. Jamais déduit de [size], qui vaut
     * aussi 0 pour un fichier vide.
     */
    val alreadyCopied: Boolean = false,
    /** Renommage : le fichier qui change de nom, là où il l'a encore ; [key] et [path] sont le nouveau nom. */
    val old: OldFile? = null,
)

/** Un fichier à renommer : sa clé de comparaison et son entrée du côté où on le renomme. */
data class OldFile(val key: String, val entry: RemoteEntry)

/** Un élément laissé de côté par le parcours et signalé (dossier illisible, doublon de casse, nom illisible…). */
data class ScanNote(val path: String, val kind: FileErrorKind, val message: String)

/**
 * Le résultat d'une analyse.
 *
 * @property actions tout ce qui change, dans l'ordre d'exécution (dossiers créés avant leur contenu, suppressions de
 *   dossiers après leur contenu) ; sans les fichiers identiques non modifiés.
 * @property identical fichiers pareils des deux côtés (« déjà identiques », « inchangés ») ; pas ceux que la méthode laisse
 *   de côté parce qu'ils ne sont, ou n'ont changé, que du côté qui reçoit.
 * @property conflicts conflits trouvés (avec les choix déjà enregistrés), pour l'écran Analyse.
 * @property jobSignature empreinte des réglages du job qui changent le plan (chemins, méthode, filtres, politique).
 * @property sourceFiles fichiers vus côté local (téléphone) ; [sourceBytes] leur taille ; [destinationBytes] côté distant.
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
    /** Fichiers vus côté distant, et premier passage du job : pour le garde-fou quand le plan est réutilisé. */
    val destinationFiles: Int = -1,
    val firstSync: Boolean = false,
    /** Ce que le parcours n'a pas pu prendre : écrit comme erreurs de fichier quand le plan est exécuté. */
    val notes: List<ScanNote> = emptyList(),
    /**
     * Dossiers vus de chaque côté, clé de comparaison → chemin relatif réel : un nouveau fichier va dans le dossier qui
     * existe déjà, même écrit avec une autre casse ou une autre forme Unicode (« photos » pour « Photos »).
     */
    val sourceFolders: Map<String, String> = emptyMap(),
    val destinationFolders: Map<String, String> = emptyMap(),
    /**
     * Côtés vidés : leur dossier se lit, mais n'a plus aucun fichier alors que la dernière synchro en avait vu. Le plan ne
     * s'exécute que confirmé depuis l'Analyse ([deletionsConfirmed]) ; sinon [RunFailure.FolderEmptied].
     */
    val emptiedSides: Set<Side> = emptySet(),
    /** Un dossier n'a pas pu être lu, ou un côté ne sait rien d'éléments connus par ailleurs : il peut manquer des suppressions. */
    val incomplete: Boolean = false,
    /** Clés des [conflicts] : tranchés, ils ont aussi leur action, mais ne sont comptés que comme conflits. */
    val conflictKeys: Set<String> = emptySet(),
) {
    /** Fichiers à transférer (« À copier »), déplacements compris. */
    val toCopy: Int
        get() = actions.count {
            !it.isDirectory && it.key !in conflictKeys && (it.type == ActionType.CopyToDestination || it.type == ActionType.CopyToSource ||
                it.type == ActionType.MoveToDestination || it.type == ActionType.MoveToSource)
        }

    /** Parmi [toCopy], fichiers déplacés (copiés, vérifiés, puis supprimés du côté qui envoie). */
    val toMove: Int
        get() = actions.count {
            it.key !in conflictKeys && (it.type == ActionType.MoveToDestination || it.type == ActionType.MoveToSource)
        }

    /** Fichiers à supprimer sur le distant (miroir, double sens) ; [toDeleteOnLocal] sur le téléphone. */
    val toDeleteOnRemote: Int get() = actions.count { it.deletesFile(ActionType.DeleteOnDestination) }
    val toDeleteOnLocal: Int get() = actions.count { it.deletesFile(ActionType.DeleteOnSource) }

    /** Les lignes comptées par [toDeleteOnRemote] et [toDeleteOnLocal], pour les montrer une par une. */
    val deletedOnRemote: List<PlannedAction> get() = actions.filter { it.deletesFile(ActionType.DeleteOnDestination) }
    val deletedOnLocal: List<PlannedAction> get() = actions.filter { it.deletesFile(ActionType.DeleteOnSource) }

    /** Fichiers à renommer sur le distant, et sur le téléphone, au lieu de les recopier. */
    val toRenameOnRemote: Int get() = actions.count { it.type == ActionType.RenameOnDestination }
    val toRenameOnLocal: Int get() = actions.count { it.type == ActionType.RenameOnSource }

    private fun PlannedAction.deletesFile(on: ActionType) = type == on && !isDirectory && key !in conflictKeys

    /** Fichiers et dossiers à supprimer (sans les suppressions qui suivent un déplacement). */
    val toDelete: Int
        get() = actions.count {
            it.key !in conflictKeys && (it.type == ActionType.DeleteOnDestination || it.type == ActionType.DeleteOnSource)
        }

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

    /**
     * Note la raison ; l'appelant annule ensuite la coroutine du moteur. « Arrêter » l'emporte sur un arrêt du système qui
     * n'a pas fini : sinon la synchro serait reprise plus tard malgré l'utilisateur.
     */
    fun requestStop(reason: StopReason) {
        if (stopReason == null || reason == StopReason.User) stopReason = reason
        _paused.value = false
    }

    /** Attend la fin de la pause (et lève l'annulation si la coroutine est annulée pendant l'attente). */
    suspend fun checkpoint() {
        if (_paused.value) _paused.first { !it }
    }
}
