package com.allsync.data.model

import com.allsync.storage.StorageSecret
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZonedDateTime

/** Un bout d'un job : un dossier d'un stockage. */
data class Endpoint(val storageId: Long, val path: String)

/** Le sens dans lequel une méthode fait passer les fichiers. */
enum class SyncDirection {
    /** Du téléphone vers le stockage distant et inversement. */
    TwoWay,

    /** Du téléphone (dossier local) vers le stockage distant. */
    Send,

    /** Du stockage distant vers le téléphone (dossier local). */
    Receive,
}

/**
 * Les 7 méthodes de synchronisation d'un job (docs/spec/etape2.md §5.3). Un job a toujours un dossier distant (un
 * stockage réseau) et un dossier local (sur le téléphone) ; la méthode décide du sens et des suppressions.
 *
 * Libellés (strings.xml) : « À double sens », « Envoyer uniquement », « Envoyer puis supprimer », « Envoi miroir »,
 * « Réception uniquement », « Réception puis suppression », « Réception miroir ».
 */
enum class SyncMethod(
    val direction: SyncDirection,
    /** Le côté qui envoie perd le fichier une fois la copie vérifiée (« … puis supprimer / suppression »). */
    val deletesAfterTransfer: Boolean = false,
    /** Le côté qui reçoit devient une copie exacte de l'autre, suppressions comprises. */
    val isMirror: Boolean = false,
) {
    /** Les changements vont dans les deux sens (ancien « Bidirectionnel »). */
    TwoWay(SyncDirection.TwoWay),

    /** Copie du téléphone vers le distant ; rien n'est jamais supprimé (ancienne « Sauvegarde »). */
    SendOnly(SyncDirection.Send),

    /** Envoi, puis suppression sur le téléphone une fois la copie vérifiée. */
    SendThenDelete(SyncDirection.Send, deletesAfterTransfer = true),

    /** Le distant devient une copie exacte du téléphone (ancien « Miroir » téléphone → distant). */
    SendMirror(SyncDirection.Send, isMirror = true),

    /** Copie du distant vers le téléphone ; rien n'est jamais supprimé. */
    ReceiveOnly(SyncDirection.Receive),

    /** Réception, puis suppression sur le distant une fois la copie vérifiée. */
    ReceiveThenDelete(SyncDirection.Receive, deletesAfterTransfer = true),

    /** Le téléphone devient une copie exacte du distant. */
    ReceiveMirror(SyncDirection.Receive, isMirror = true),
    ;

    /** Des fichiers partent du téléphone (« À chaque nouvelle photo » n'est proposé que dans ce cas). */
    val sendsFromPhone: Boolean get() = direction != SyncDirection.Receive

    /** Des fichiers arrivent sur le téléphone. */
    val receivesOnPhone: Boolean get() = direction != SyncDirection.Send

    /** Vrai si la méthode peut supprimer quelque chose (miroir, double sens, ou après un transfert vérifié). */
    val canDelete: Boolean get() = isMirror || deletesAfterTransfer || direction == SyncDirection.TwoWay

    companion object {
        /** Méthode d'un nouveau job. */
        val Default = SendOnly

        /** Les méthodes d'un groupe du sélecteur (« Double sens », « Envoi », « Réception »), dans l'ordre affiché. */
        fun of(direction: SyncDirection): List<SyncMethod> = entries.filter { it.direction == direction }
    }
}

/**
 * Pourquoi un job venu de la v0.1 (ou d'un ancien export) ne peut plus tourner : l'ancien modèle « source /
 * destination » permettait deux dossiers du téléphone ou deux stockages distants, plus maintenant. Le job est gardé,
 * désactivé, et l'interface demande de le recréer.
 */
enum class JobInvalidReason {
    /** Les deux dossiers étaient sur le téléphone. */
    BothOnPhone,

    /** Les deux dossiers étaient sur des stockages distants. */
    BothRemote,
}

/**
 * Intervalle d'une synchro planifiée, en minutes : un des quatre choix rapides ([presets]) ou une valeur
 * personnalisée, de [MIN_MINUTES] (limite de WorkManager) à [MAX_MINUTES] (30 jours).
 */
@JvmInline
value class SyncInterval(val minutes: Long) {
    /** Un des quatre choix rapides de la feuille « Planifier ». */
    val isPreset: Boolean get() = this in presets

    companion object {
        /** Minimum d'Android pour une tâche périodique (WorkManager). */
        const val MIN_MINUTES = 15L

        /** 30 jours. */
        const val MAX_MINUTES = 30L * 24 * 60

        val Every15Minutes = SyncInterval(15)
        val Hourly = SyncInterval(60)
        val Every6Hours = SyncInterval(360)
        val Daily = SyncInterval(1440)

        /** Les choix rapides, dans l'ordre de la feuille. */
        val presets: List<SyncInterval> = listOf(Every15Minutes, Hourly, Every6Hours, Daily)

        /** [minutes] ramené entre [MIN_MINUTES] et [MAX_MINUTES] (base ou fichier d'une autre version). */
        fun of(minutes: Long): SyncInterval = SyncInterval(minutes.coerceIn(MIN_MINUTES, MAX_MINUTES))

        /** [minutes] s'il est permis, null sinon. */
        fun orNull(minutes: Long): SyncInterval? = if (minutes in MIN_MINUTES..MAX_MINUTES) SyncInterval(minutes) else null
    }
}

/** Unité de saisie d'un intervalle personnalisé. */
enum class IntervalUnit(val minutes: Long) {
    Minutes(1),
    Hours(60),
    Days(24 * 60),
    ;

    companion object {
        /** La plus grande unité qui tombe juste (« 2 h » plutôt que « 120 min »). */
        fun bestFor(interval: SyncInterval): IntervalUnit =
            entries.last { interval.minutes % it.minutes == 0L }
    }
}

/** Ce que donne la saisie d'un intervalle personnalisé (nombre entier et unité). */
sealed interface IntervalInput {
    data class Valid(val interval: SyncInterval) : IntervalInput

    /** Champ vide. */
    data object Empty : IntervalInput

    /** Pas un nombre entier positif. */
    data object NotInteger : IntervalInput

    /** Moins de 15 minutes : Android ne planifie pas plus souvent. */
    data object TooShort : IntervalInput

    /** Plus de 30 jours. */
    data object TooLong : IntervalInput

    companion object {
        fun parse(text: String, unit: IntervalUnit): IntervalInput {
            val t = text.trim()
            if (t.isEmpty()) return Empty
            if (!t.all { it in '0'..'9' }) return NotInteger
            // Au-delà de 9 chiffres, c'est de toute façon trop long (et ça évite tout débordement).
            if (t.trimStart('0').length > 9) return TooLong
            val minutes = t.toLong() * unit.minutes
            return when {
                minutes < SyncInterval.MIN_MINUTES -> TooShort
                minutes > SyncInterval.MAX_MINUTES -> TooLong
                else -> Valid(SyncInterval(minutes))
            }
        }
    }
}

/**
 * La forme d'un intervalle à dire (« Toutes les 15 min », « Toutes les heures », « Toutes les 1 h 30 », « Chaque
 * jour », « Tous les 3 jours ») : jours entiers, sinon heures entières, sinon minutes sous une heure, sinon heures
 * et minutes.
 */
sealed interface IntervalWording {
    data class Minutes(val minutes: Int) : IntervalWording
    data class Hours(val hours: Int) : IntervalWording
    data class HoursMinutes(val hours: Int, val minutes: Int) : IntervalWording
    data class Days(val days: Int) : IntervalWording

    companion object {
        fun of(interval: SyncInterval): IntervalWording {
            val m = interval.minutes
            return when {
                m % (24 * 60) == 0L -> Days((m / (24 * 60)).toInt())
                m % 60 == 0L -> Hours((m / 60).toInt())
                m < 60 -> Minutes(m.toInt())
                else -> HoursMinutes((m / 60).toInt(), (m % 60).toInt())
            }
        }
    }
}

/** Quand synchroniser (Nouveau job, étape 2). */
data class Triggers(
    /** Planifier, à l'intervalle [interval]. */
    val scheduled: Boolean = true,
    val interval: SyncInterval = SyncInterval.Hourly,
    /** À heure fixe chaque jour, en minutes depuis minuit (heure du téléphone) ; null = tous les [interval]. */
    val dailyAt: Int? = null,
    /** Jamais en données mobiles. */
    val wifiOnly: Boolean = true,
    val chargingOnly: Boolean = false,
    /**
     * À chaque nouveau fichier dans le dossier local (« À chaque nouvelle photo » pour DCIM) ; seulement pour une
     * méthode qui envoie depuis le téléphone ([SyncMethod.sendsFromPhone]).
     */
    val onNewFile: Boolean = false,
) {
    companion object {
        /** Les minutes d'une journée, de minuit à 23 h 59. */
        val DAY_MINUTES = 0 until 24 * 60

        /**
         * Le premier passage à [minutes] depuis minuit après [after], un seul par date. Changements d'heure : une heure
         * sautée donne l'heure qui suit le saut (02:30 → 03:30), une heure doublée la première des deux.
         */
        fun nextDaily(minutes: Int, after: ZonedDateTime): ZonedDateTime {
            val time = LocalTime.of(minutes / 60, minutes % 60)
            return generateSequence(after.toLocalDate()) { it.plusDays(1) }
                .map { it.atTime(time).atZone(after.zone) }
                .first { it.isAfter(after) }
        }
    }
}

/** Filtres glob : `/` final = dossier ; liste d'inclusion vide = tout. */
data class Filters(
    val include: List<String> = emptyList(),
    val exclude: List<String> = emptyList(),
)

/** « En cas de conflit » (Nouveau job, étape 3). */
enum class ConflictPolicy {
    Ask,
    NewestWins,

    /** La version du téléphone (dossier local) gagne. */
    LocalWins,

    /** La version du stockage distant gagne. */
    RemoteWins,
    KeepBoth,
}

/** « Notifier à la fin ». */
enum class NotifyWhen { Never, OnError, Always }

/** Options du job (Nouveau job, étape 3). */
data class JobOptions(
    val conflictPolicy: ConflictPolicy = ConflictPolicy.Ask,
    /** Anciennes versions gardées dans `.allsync/` du côté écrit (0 = aucune). */
    val keepVersions: Int = 5,
    /** Comparer par empreinte SHA-256 (plus lent mais exact). */
    val compareByHash: Boolean = false,
    /** Contenu et noms chiffrés sur le stockage distant (format rclone), avec le mot de passe gardé dans le coffre. */
    val encrypt: Boolean = false,
    val notify: NotifyWhen = NotifyWhen.OnError,
)

/** État d'un job, qui décide de sa puce sur l'Accueil et de l'écran ouvert en le touchant. */
enum class JobStatus {
    /** Jamais lancé. */
    Idle,

    /** Dernière synchro réussie. */
    Ok,

    /** Synchro en cours (voir `AllSyncRepository.runs`). */
    Running,

    /** Des conflits attendent une décision. */
    Conflicts,

    /** Dernière synchro en échec. */
    Failed,
}

/**
 * Un job de synchronisation : un dossier distant ([remote], sur un stockage réseau, jamais le téléphone) et un dossier
 * local ([local], toujours sur le téléphone), synchronisés selon [method].
 *
 * @property lastRunId exécution affichée dans « Dernière synchro » (id de la ligne d'historique).
 * @property nextRunAt prochaine synchro planifiée.
 * @property invalidReason non nul pour un job de la v0.1 qui ne rentre pas dans ce modèle (deux dossiers du téléphone,
 *   ou deux stockages distants) : désactivé, il ne tourne plus et doit être recréé.
 */
data class Job(
    val id: Long,
    val name: String,
    val remote: Endpoint,
    val local: Endpoint,
    val method: SyncMethod,
    val triggers: Triggers = Triggers(),
    val filters: Filters = Filters(),
    val options: JobOptions = JobOptions(),
    val status: JobStatus = JobStatus.Idle,
    val lastRunAt: LocalDateTime? = null,
    val lastRunId: Long? = null,
    val pendingConflicts: Int = 0,
    /** Conflits tranchés que la prochaine synchro appliquera : le job n'est pas à jour d'ici là. */
    val choicesToApply: Int = 0,
    val nextRunAt: LocalDateTime? = null,
    /** Faux après « Désactiver » (menu ⋮ du Détail) : plus de planification ni de déclencheur, le bouton reste. */
    val enabled: Boolean = true,
    val invalidReason: JobInvalidReason? = null,
    /** Job chiffré dont le mot de passe n'est pas dans le coffre (import, coffre perdu) : à saisir dans ses options. */
    val encryptionPasswordMissing: Boolean = false,
) {
    fun endpoint(side: Side): Endpoint = if (side == Side.Local) local else remote

    fun uses(storageId: Long): Boolean = remote.storageId == storageId || local.storageId == storageId

    /** Le job peut tourner (pas un job v0.1 à recréer). */
    val isValid: Boolean get() = invalidReason == null

    /** Le côté qui envoie, pour un affichage « de → vers » (le téléphone à double sens). */
    val sender: Endpoint get() = if (method.direction == SyncDirection.Receive) remote else local

    /** Le côté qui reçoit (le distant à double sens). */
    val receiver: Endpoint get() = if (method.direction == SyncDirection.Receive) local else remote

    /** Le côté qui donne sa couleur, sa forme et son icône au job (SPEC 10.A, Q4) : le dossier distant. */
    val accentEndpoint: Endpoint get() = remote
}

/**
 * Le job en cours de préparation dans l'assistant « Nouveau job » (ou en modification). Les écrans 1 à 3 et Dossier
 * le lisent et le modifient dans `MainViewModel.draft`.
 */
data class JobDraft(
    /** Job modifié, null pour un nouveau job. */
    val editJobId: Long? = null,
    val name: String = "",
    val remote: Endpoint? = null,
    val local: Endpoint? = null,
    val method: SyncMethod = SyncMethod.Default,
    val triggers: Triggers = Triggers(),
    val filters: Filters = Filters(),
    val options: JobOptions = JobOptions(),
    /** Mot de passe de chiffrement tapé, pas encore enregistré ; null = celui du coffre. Jamais sauvegardé par Android. */
    val encryptionPassword: StorageSecret.Password? = null,
) {
    fun endpoint(side: Side): Endpoint? = if (side == Side.Local) local else remote

    fun withEndpoint(side: Side, endpoint: Endpoint?): JobDraft =
        if (side == Side.Local) copy(local = endpoint) else copy(remote = endpoint)

    /**
     * Change de méthode ; « À chaque nouveau fichier » est retiré si la nouvelle méthode n'envoie rien depuis le
     * téléphone.
     */
    fun withMethod(method: SyncMethod): JobDraft = copy(
        method = method,
        triggers = if (method.sendsFromPhone) triggers else triggers.copy(onNewFile = false),
    )

    /** Le côté qui envoie, pour un affichage « de → vers » (le téléphone à double sens). */
    val sender: Endpoint? get() = if (method.direction == SyncDirection.Receive) remote else local

    /** Le côté qui reçoit (le distant à double sens). */
    val receiver: Endpoint? get() = if (method.direction == SyncDirection.Receive) local else remote

    /** Assez rempli pour être enregistré : un nom, un dossier distant et un dossier local. */
    val isComplete: Boolean get() = name.isNotBlank() && remote != null && local != null

    companion object {
        fun from(job: Job) = JobDraft(
            editJobId = job.id, name = job.name, remote = job.remote, local = job.local,
            method = job.method, triggers = job.triggers, filters = job.filters, options = job.options,
        )
    }
}
