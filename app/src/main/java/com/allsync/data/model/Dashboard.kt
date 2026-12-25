package com.allsync.data.model

import java.time.LocalDateTime

/**
 * Une chose à vérifier sur le tableau de bord (onglet Accueil, maquette `docs/design/A2/TableauDeBord-attention`).
 * Les alertes sont recalculées en continu à partir des données (voir `alerts/AlertRules`) : elles disparaissent seules
 * quand leur cause disparaît. Seule [StorageUnreachable] peut être ignorée (« Ignorer »), jusqu'au retour du stockage.
 *
 * @property key identifiant stable (« conflicts:4 », « storage-offline:5 »…), pour les clés de liste et « Ignorer ».
 */
sealed interface Alert {
    val key: String

    /** Plus petit = plus haut dans la liste « À vérifier » (à gravité égale). */
    val priority: Int

    /** Des conflits attendent une décision (« 2 conflits à trancher » · Trancher → Analyse). */
    data class Conflicts(val jobId: Long, val count: Int) : Alert {
        override val key get() = "conflicts:$jobId"
        override val priority get() = 10
    }

    /**
     * Un job venu de la v0.1 ne rentre plus dans le modèle (deux dossiers du téléphone, ou deux stockages réseau) : il
     * est désactivé et doit être recréé (« Recréer » → Nouveau job 1 pré-rempli).
     */
    data class JobInvalid(val jobId: Long, val reason: JobInvalidReason) : Alert {
        override val key get() = "invalid:$jobId"
        override val priority get() = 15
    }

    /** Tous les conflits sont tranchés, mais rien n'est encore fait (« 2 choix à appliquer » → Analyse, « Synchroniser »). */
    data class ChoicesToApply(val jobId: Long, val count: Int) : Alert {
        override val key get() = "choices:$jobId"
        override val priority get() = 11
    }

    /** La dernière synchro du job a échoué (→ Détail du job). */
    data class RunFailed(val jobId: Long, val runId: Long, val failure: RunFailure?, val at: LocalDateTime) : Alert {
        override val key get() = "failed:$jobId"
        override val priority get() = 20
    }

    /** La dernière synchro a laissé des fichiers non copiés (« 12 fichiers non copiés · accès refusé » → Détail). */
    data class FilesNotCopied(val jobId: Long, val runId: Long, val count: Int, val mainKind: FileErrorKind?) : Alert {
        override val key get() = "not-copied:$jobId"
        override val priority get() = 30
    }

    /**
     * Stockage injoignable depuis plus de 24 h, ou dont un job a besoin (« Vu il y a 3 jours · Sauvegardes en
     * attente »). [waitingJobIds] : jobs qui l'utilisent. Seule alerte qu'on peut ignorer.
     */
    data class StorageUnreachable(
        val storageId: Long,
        val lastSeenAt: LocalDateTime?,
        val waitingJobIds: List<Long>,
    ) : Alert {
        override val key get() = "storage-offline:$storageId"
        override val priority get() = 40
    }

    /** Identifiants refusés par un stockage (→ modifier le stockage). */
    data class StorageAuth(val storageId: Long) : Alert {
        override val key get() = "storage-auth:$storageId"
        override val priority get() = 41
    }

    /** Une autorisation dont des jobs ont besoin a été retirée (→ Réglages système). */
    data class PermissionRevoked(val permission: AppPermission, val jobIds: List<Long>) : Alert {
        override val key get() = "permission:${permission.name}"
        override val priority get() = 5
    }

    /** Moins de 5 % d'espace libre sur un stockage utilisé par un job. */
    data class LowSpace(val storageId: Long, val freeBytes: Long, val totalBytes: Long) : Alert {
        override val key get() = "low-space:$storageId"
        override val priority get() = 50
    }

    /** Au moins deux synchros planifiées n'ont pas eu lieu (batterie optimisée, contraintes jamais réunies…). */
    data class MissedSchedule(val jobId: Long, val missed: Int, val expectedAt: LocalDateTime) : Alert {
        override val key get() = "missed:$jobId"
        override val priority get() = 60
    }
}

/** Autorisations système suivies par le tableau de bord. */
enum class AppPermission {
    /** MANAGE_EXTERNAL_STORAGE (jobs qui utilisent le Téléphone). */
    AllFilesAccess,

    /** ACCESS_LOCAL_NETWORK, Android 17+ (jobs qui utilisent un stockage du réseau local). */
    LocalNetwork,

    /** POST_NOTIFICATIONS, quand un job demande « Notifier à la fin ». */
    Notifications,
}

/** État des autorisations, relu à chaque retour dans l'app (voir `system/SystemStatus`). */
data class PermissionState(
    val allFilesAccess: Boolean = true,
    val localNetwork: Boolean = true,
    val notifications: Boolean = true,
    /** Optimisation de batterie toujours active pour l'app (Réglages : « les synchros peuvent être retardées »). */
    val batteryOptimized: Boolean = false,
)

/** Gravité d'une alerte (`alerts/AlertRules.severity`, docs/spec/etape2.md §7). */
enum class AlertSeverity {
    /** Léger souci, en orange : conflits, fichiers non copiés, synchros manquées… */
    Warning,

    /** Problème, en rouge : synchro en échec, stockage injoignable ou qui refuse l'identification… */
    Problem,
}

/** L'état d'ensemble montré au centre du tableau de bord : coche verte, attention orange ou erreur rouge. */
enum class DashboardState { Ok, Warning, Problem }

/**
 * Le tableau de bord de l'onglet Accueil.
 *
 * @property alerts choses à vérifier, triées par [Alert.priority] (vide = « Tout est à jour »).
 * @property state rouge s'il y a au moins un problème, orange s'il n'y a que de légers soucis, vert sinon.
 * @property lastSyncAt fin de la dernière synchro réussie, tous jobs confondus (« Dernière synchro il y a 8 min »).
 */
data class DashboardSummary(
    val jobsTotal: Int = 0,
    val alerts: List<Alert> = emptyList(),
    val state: DashboardState = DashboardState.Ok,
    val lastSyncAt: LocalDateTime? = null,
)

/** Résultat de « Tester » dans Ajouter un stockage. */
sealed interface StorageTestResult {
    /** Joignable et identifiants acceptés ; espace libre et total si le serveur les donne. */
    data class Ok(val freeBytes: Long?, val totalBytes: Long?, val encrypted: Boolean? = null) : StorageTestResult

    /**
     * Premier contact (SFTP, FTPS, WebDAV HTTPS auto-signé) : l'empreinte doit être acceptée par l'utilisateur, puis
     * enregistrée dans [Storage.pinnedFingerprint] avant un nouveau test. [changed] : une autre empreinte était acceptée
     * (attaque possible) : avertir en rouge.
     */
    data class ConfirmFingerprint(val fingerprint: String, val changed: Boolean) : StorageTestResult

    /**
     * Rien n'a été envoyé : l'adresse ou le type a changé (ou la connexion n'est plus chiffrée) et aucun mot de passe
     * n'a été tapé. Celui du coffre n'est jamais donné à un autre serveur : il faut le retaper.
     */
    data object RetypeSecret : StorageTestResult

    /** Échec : [error] dit pourquoi (texte choisi par l'interface). */
    data class Failed(val error: com.allsync.storage.StorageError) : StorageTestResult
}
