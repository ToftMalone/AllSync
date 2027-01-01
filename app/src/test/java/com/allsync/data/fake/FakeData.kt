package com.allsync.data.fake

import com.allsync.data.model.DeletionCause
import com.allsync.data.model.IgnoredFile
import com.allsync.data.model.SyncDirection
import com.allsync.data.model.SyncEffects
import com.allsync.data.model.TransferFile
import com.allsync.data.model.TransferKind
import com.allsync.data.model.ActivityDirection
import com.allsync.data.model.ActivityItem
import com.allsync.data.model.Analysis
import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.DeletedFile
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Endpoint
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.FileVersion
import com.allsync.data.model.Filters
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.Job
import com.allsync.data.model.JobInvalidReason
import com.allsync.data.model.JobStatus
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.Side
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncRun
import com.allsync.data.model.Triggers
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime

/** Ids des données fictives, pour s'y référer depuis les écrans provisoires et les tests. */
object FakeIds {
    const val PHONE = 1L
    const val NAS = 2L
    const val SERVEUR = 3L
    const val NEXTCLOUD = 4L
    const val FTP = 5L

    const val JOB_PHOTOS = 1L
    const val JOB_DOCUMENTS = 2L
    const val JOB_MUSIQUE = 3L
    const val JOB_SAUVEGARDES = 4L

    /** Job venu de la v0.1 entre deux stockages réseau, à recréer (scénario [FakeScenario.Migrated]). */
    const val JOB_ARCHIVES = 5L

    const val RUN_DOCUMENTS = 101L
    const val RUN_PHOTOS = 102L
    const val RUN_SAUVEGARDES = 103L
    const val RUN_MUSIQUE_HIER = 104L
    const val RUN_PHOTOS_ECHEC = 105L

    /** Synchro de Documents en cours au lancement de l'app (62 %). */
    const val RUN_DOCUMENTS_EN_COURS = 200L
}

/**
 * Les valeurs des 17 maquettes (SPEC §7), la clé USB et la carte SD remplacées comme le dit la SPEC 10.A (Q2) : un
 * stockage FTP et le job « Sauvegardes · Documents → FTP · Chaque nuit ». Les heures « 21:24 », « 18:40 »… sont
 * celles des maquettes, aujourd'hui et hier.
 */
internal object FakeData {
    private const val GO = 1_000_000_000L
    private const val MO = 1_000_000L
    private const val KO = 1_000L

    fun storages(now: LocalDateTime) = listOf(
        Storage(
            FakeIds.PHONE, StorageType.PHONE, "Téléphone",
            freeBytes = 41 * GO, totalBytes = 256 * GO, status = StorageStatus.Online, lastSeenAt = now,
        ),
        Storage(
            FakeIds.NAS, StorageType.SMB, "NAS", host = "192.168.1.20", username = "pixel",
            freeBytes = 2_100 * GO, totalBytes = 5_000 * GO, status = StorageStatus.Online, lastSeenAt = now,
        ),
        Storage(
            FakeIds.SERVEUR, StorageType.SFTP, "Serveur", host = "raspberrypi.local", username = "pi",
            auth = StorageAuth.SshKey, status = StorageStatus.Online, lastSeenAt = now,
        ),
        Storage(
            FakeIds.NEXTCLOUD, StorageType.WEBDAV, "Nextcloud", host = "cloud.maison.lan", secure = true,
            share = "/remote.php/dav/files/pixel", username = "pixel", status = StorageStatus.Online, lastSeenAt = now,
        ),
        Storage(
            FakeIds.FTP, StorageType.FTP, "Serveur FTP", host = "192.168.1.30", secure = true, username = "sauvegarde",
            status = StorageStatus.Offline, lastSeenAt = now.minusDays(3),
        ),
    )

    fun jobs(now: LocalDateTime): List<Job> {
        val today = now.toLocalDate()
        return listOf(
            Job(
                FakeIds.JOB_PHOTOS, "Photos",
                remote = Endpoint(FakeIds.NAS, "/photos/Pixel"),
                local = Endpoint(FakeIds.PHONE, "/DCIM/Camera"),
                method = SyncMethod.SendOnly,
                triggers = Triggers(scheduled = true, interval = SyncInterval.Hourly, wifiOnly = true, chargingOnly = true),
                filters = Filters(include = listOf("*.jpg", "*.heic", "*.mp4"), exclude = listOf(".thumbnails/", ".trashed-*")),
                status = JobStatus.Ok,
                lastRunAt = now.minusMinutes(8),
                lastRunId = FakeIds.RUN_PHOTOS,
                nextRunAt = now.plusMinutes(12),
            ),
            Job(
                FakeIds.JOB_DOCUMENTS, "Documents",
                remote = Endpoint(FakeIds.NEXTCLOUD, "/Documents"),
                local = Endpoint(FakeIds.PHONE, "/Documents"),
                method = SyncMethod.TwoWay,
                triggers = Triggers(scheduled = true, interval = SyncInterval.Hourly, wifiOnly = true),
                status = JobStatus.Running,
                lastRunAt = today.atTime(21, 24),
                lastRunId = FakeIds.RUN_DOCUMENTS,
                nextRunAt = today.atTime(22, 24),
            ),
            Job(
                FakeIds.JOB_MUSIQUE, "Musique",
                remote = Endpoint(FakeIds.SERVEUR, "/musique"),
                local = Endpoint(FakeIds.PHONE, "/Music"),
                method = SyncMethod.ReceiveMirror,
                triggers = Triggers(scheduled = true, interval = SyncInterval.Daily, wifiOnly = true),
                status = JobStatus.Ok,
                lastRunAt = today.minusDays(1).atTime(23, 10),
                lastRunId = FakeIds.RUN_MUSIQUE_HIER,
                nextRunAt = today.atTime(23, 10),
            ),
            Job(
                FakeIds.JOB_SAUVEGARDES, "Sauvegardes",
                remote = Endpoint(FakeIds.FTP, "/sauvegardes/Pixel"),
                local = Endpoint(FakeIds.PHONE, "/Documents"),
                method = SyncMethod.SendOnly,
                triggers = Triggers(scheduled = true, interval = SyncInterval.Daily, wifiOnly = true, chargingOnly = true),
                status = JobStatus.Conflicts,
                lastRunAt = today.atTime(18, 40),
                lastRunId = FakeIds.RUN_SAUVEGARDES,
                pendingConflicts = 2,
                nextRunAt = today.plusDays(1).atTime(LocalTime.of(3, 0)),
            ),
        )
    }

    fun history(now: LocalDateTime): List<HistoryEntry> {
        val today = now.toLocalDate()
        val yesterday = today.minusDays(1)
        return listOf(
            HistoryEntry(
                FakeIds.RUN_DOCUMENTS, FakeIds.JOB_DOCUMENTS, today.atTime(21, 24), Duration.ofSeconds(108),
                RunOutcome.Success, sent = 152, sentBytes = 312 * MO, received = 144, receivedBytes = 96 * MO,
                unchanged = 952,
            ),
            HistoryEntry(
                FakeIds.RUN_PHOTOS, FakeIds.JOB_PHOTOS, today.atTime(21, 12), Duration.ofSeconds(72),
                RunOutcome.Success, automatic = true, sent = 38, sentBytes = 214 * MO, unchanged = 4_010,
            ),
            HistoryEntry(
                FakeIds.RUN_SAUVEGARDES, FakeIds.JOB_SAUVEGARDES, today.atTime(18, 40), Duration.ofSeconds(41),
                RunOutcome.Conflicts, automatic = true, conflicts = 2, unchanged = 1_246,
            ),
            HistoryEntry(
                FakeIds.RUN_MUSIQUE_HIER, FakeIds.JOB_MUSIQUE, yesterday.atTime(23, 10), Duration.ofSeconds(34),
                RunOutcome.Success, automatic = true, received = 12, receivedBytes = 96 * MO, unchanged = 1_228,
            ),
            HistoryEntry(
                FakeIds.RUN_PHOTOS_ECHEC, FakeIds.JOB_PHOTOS, yesterday.atTime(8, 12), Duration.ofSeconds(5),
                RunOutcome.Failed, automatic = true, failure = RunFailure.StorageUnreachable(FakeIds.NAS),
                retryAt = yesterday.atTime(9, 12),
            ),
        )
    }

    /** « 126 synchros en décembre ». */
    const val RUNS_THIS_MONTH = 126

    /** Documents à 62 % (184 / 296), 12,4 Mo/s, comme la maquette Synchro en cours. */
    fun documentsRun(now: LocalDateTime) = SyncRun(
        runId = FakeIds.RUN_DOCUMENTS_EN_COURS,
        jobId = FakeIds.JOB_DOCUMENTS,
        startedAt = now.minusSeconds(70),
        totalFiles = 296,
        doneFiles = 184,
        sentFiles = 96,
        receivedFiles = 88,
        conflicts = 0,
        bytesPerSecond = 12_400_000,
        sourceFiles = 1_248,
        sourceBytes = 3_400 * MO,
        destinationBytes = 3_300 * MO,
        activity = listOf(
            ActivityItem(3, "Facture_2026-12.pdf", ActivityDirection.Sent, 248 * KO),
            ActivityItem(2, "Notes réunion.md", ActivityDirection.Received, 12 * KO),
            ActivityItem(1, "Plan_reseau.drawio", ActivityDirection.Unchanged, 0),
        ),
    )

    /** Ce que la fin de la synchro de Documents doit donner : 152 envoyés · 312 Mo, 144 reçus · 96 Mo, 952 inchangés. */
    val documentsPlan = RunPlan(sentShare = 152f / 296f, sentFileBytes = 312 * MO / 152, receivedFileBytes = 96 * MO / 144, unchanged = 952)

    /** Analyse de la maquette (job Photos) : 128 à copier, 2 conflits, 5 ignorés, 4 010 identiques, 6 s. */
    /** [FakeScenario.AllGood] : en plus, des suppressions prévues et un fichier supprimé d'un côté, modifié de l'autre. */
    fun analysis(
        jobId: Long,
        now: LocalDateTime,
        scenario: FakeScenario = FakeScenario.Step1,
        method: SyncMethod = SyncMethod.SendOnly,
    ): Analysis {
        val deletions = scenario == FakeScenario.AllGood
        val yesterday = now.toLocalDate().minusDays(1)
        val fiveDaysAgo = now.toLocalDate().minusDays(5)
        return Analysis(
            jobId = jobId,
            method = method,
            comparedFiles = 4_145,
            duration = Duration.ofSeconds(6),
            conflicts = listOf(
                Conflict(
                    1, "PXL_20261218_1402.jpg", ConflictReason.ModifiedBothSides,
                    local = FileVersion(yesterday.atTime(14, 2), 4_200 * KO),
                    remote = FileVersion(yesterday.atTime(13, 40), 4_100 * KO),
                    choice = ConflictChoice.Local,
                ),
                Conflict(
                    2, "PXL_20261214_vid.mp4", ConflictReason.RenamedOnDestination,
                    local = FileVersion(fiveDaysAgo.atTime(10, 5), 48 * MO),
                    remote = FileVersion(fiveDaysAgo.atTime(10, 5), 48 * MO),
                ),
            ) + if (deletions) listOf(
                Conflict(
                    3, "Facture_2026.pdf", ConflictReason.DeletedOnOneSide,
                    local = FileVersion(yesterday.atTime(9, 30), 310 * KO), remote = null,
                ),
            ) else emptyList(),
            ignored = listOf(
                IgnoredFile(".thumbnails", isDirectory = true, sizeBytes = null),
                IgnoredFile("Camera/brouillon.tmp", isDirectory = false, sizeBytes = 84 * KO),
                IgnoredFile("Camera/essai.tmp", isDirectory = false, sizeBytes = 12 * KO),
                IgnoredFile("Montages/export.tmp", isDirectory = false, sizeBytes = 310 * MO),
                IgnoredFile("Privé", isDirectory = true, sizeBytes = null, unreadable = true),
            ),
            identical = 4_010,
            planned = effects(method, deletions),
            plannedFiles = 128 + if (deletions) 17 else 0,
            createdAt = now,
            // Une photothèque vidée sur le NAS, à confirmer.
            emptiedSides = if (scenario == FakeScenario.Warning) setOf(Side.Remote) else emptySet(),
        )
    }

    /** 128 fichiers à copier (un sur huit en remplace un autre), dans le sens de [method] ; à double sens, 28 sont reçus. */
    private fun effects(method: SyncMethod, deletions: Boolean): SyncEffects {
        val files = List(128) { i ->
            TransferFile(
                "Camera/PXL_202612%02d_%04d.jpg".format(1 + i % 28, 900 + i), 2_400 * KO + i * 31 * KO,
                if (i % 8 == 0) TransferKind.Replaces else TransferKind.New,
            )
        }.sortedBy { it.path }
        val moved = if (!method.deletesAfterTransfer) emptyList() else
            files.map { DeletedFile(it.path, it.sizeBytes, DeletionCause.AfterCopy) }
        val sent = when (method.direction) {
            SyncDirection.Send -> 128
            SyncDirection.TwoWay -> 100
            SyncDirection.Receive -> 0
        }
        val receives = method.direction == SyncDirection.Receive
        return SyncEffects(
            sends = files.take(sent), receives = files.drop(sent),
            deletedOnRemote = (if (receives) moved else emptyList()) + if (deletions) deletedFiles(14) else emptyList(),
            deletedOnLocal = (if (receives) emptyList() else moved) + if (deletions) deletedFiles(3) else emptyList(),
        )
    }

    /** Des fichiers à supprimer, dans deux dossiers et à la racine. */
    private fun deletedFiles(n: Int) = List(n) { i ->
        val folder = listOf("Factures/2025/", "Vacances/", "")[i % 3]
        DeletedFile("%sDocument %02d.pdf".format(folder, i + 1), (120L + 87 * i) * KO)
    }

    /** Arborescences fictives du sélecteur de dossier, par (stockage, chemin). */
    fun folders(now: LocalDateTime): Map<Pair<Long, String>, List<FolderEntry>> {
        fun dir(name: String, items: Int, modified: LocalDateTime? = null) = FolderEntry(name, true, itemCount = items, modifiedAt = modified)
        return mapOf(
            (FakeIds.PHONE to "/") to listOf(dir("DCIM", 2), dir("Documents", 1_248), dir("Download", 37), dir("Music", 860), dir("Pictures", 3)),
            (FakeIds.PHONE to "/DCIM") to listOf(dir("Camera", 9_771, now), dir("Screenshots", 412)),
            (FakeIds.NAS to "/") to listOf(dir("musique", 1_240), dir("photos", 1), dir("sauvegardes", 2)),
            (FakeIds.NAS to "/photos") to listOf(dir("Pixel", 4)),
            (FakeIds.NAS to "/photos/Pixel") to listOf(
                dir("2024", 2_318),
                dir("2025", 3_041),
                dir("2026", 4_012, now),
                dir("Captures", 412),
                // Caché : le choix de dossier ne le montre pas, et il ne compte pas dans les 4 éléments de Pixel.
                FolderEntry(".nomedia", isDirectory = false, sizeBytes = 0),
            ),
            (FakeIds.SERVEUR to "/") to listOf(dir("musique", 1_240), dir("projets", 18)),
            (FakeIds.NEXTCLOUD to "/") to listOf(dir("Documents", 1_250), dir("Photos", 0)),
            (FakeIds.FTP to "/") to listOf(dir("sauvegardes", 1)),
            (FakeIds.FTP to "/sauvegardes") to listOf(dir("Pixel", 1_248)),
        )
    }

    /** Ce que trouve la recherche sur le réseau local (Premier stockage). */
    val devices = listOf(
        DiscoveredDevice("NAS-MAISON", StorageType.SMB, "192.168.1.20"),
        DiscoveredDevice("raspberrypi.local", StorageType.SFTP, "192.168.1.42"),
    )

    /** Fichiers qui défilent dans « Activité » pendant une synchro simulée. */
    val activityNames = listOf(
        "Rapport_trimestre.pdf", "IMG_20261219_2104.jpg", "Courses.md", "Budget_2026.ods", "VID_20261219_1830.mp4",
        "Contrat_location.pdf", "Recette_crepes.md", "Capture_2026-12-19.png", "Playlist_hiver.mp3", "Devis_cuisine.pdf",
    )
}

/**
 * Les situations des maquettes :
 * - [Step1] : les 17 écrans de la Direction A (étape 1) ;
 * - [Attention] : l'Accueil en rouge (`TableauDeBord-probleme`) et `Jobs` (3 choses à vérifier : 2 conflits de
 *   Sauvegardes, le serveur FTP injoignable depuis 3 jours, 12 photos non copiées) ;
 * - [AllGood] : `docs/design/A2/TableauDeBord-ok` (tout est à jour, aucune synchro en cours) ;
 * - [Warning] : un léger souci seulement (les 2 conflits de Sauvegardes, Documents en cours) : l'Accueil en orange ;
 * - [Migrated] : [Attention] plus un job de la v0.1 à recréer (« Archives », du serveur vers le NAS), désactivé.
 */
enum class FakeScenario { Step1, Attention, AllGood, Warning, Migrated }

/** Les données de [scenario] à partir de celles de l'étape 1. */
internal fun FakeData.forScenario(
    scenario: FakeScenario,
    now: LocalDateTime,
    storages: List<Storage>,
    jobs: List<Job>,
    history: List<HistoryEntry>,
): Triple<List<Storage>, List<Job>, List<HistoryEntry>> {
    if (scenario == FakeScenario.Step1) return Triple(storages, jobs, history)
    val today = now.toLocalDate()
    val go = 1_000_000_000L
    // Espace connu de tous les stockages (bande « Stockages » du tableau de bord).
    val withSpace = storages.map { s ->
        when (s.id) {
            FakeIds.SERVEUR -> s.copy(freeBytes = 312 * go, totalBytes = 495 * go)
            FakeIds.NEXTCLOUD -> s.copy(freeBytes = 18 * go, totalBytes = 64 * go)
            FakeIds.FTP -> if (scenario == FakeScenario.AllGood || scenario == FakeScenario.Warning) {
                s.copy(status = StorageStatus.Online, lastSeenAt = now, freeBytes = 96 * go, totalBytes = 175 * go)
            } else {
                s.copy(offlineSince = now.minusDays(3))
            }
            else -> s
        }
    }
    // « Prochaine synchro : Photos à 22:12 » (une heure après sa dernière synchro).
    val photosNext = today.atTime(22, 12)
    return when (scenario) {
        FakeScenario.Attention, FakeScenario.Migrated -> Triple(
            withSpace,
            jobs.map { if (it.id == FakeIds.JOB_PHOTOS) it.copy(nextRunAt = photosNext) else it } +
                if (scenario == FakeScenario.Migrated) listOf(archivesJob()) else emptyList(),
            // Documents se synchronise : sa ligne de 21:24 n'existe pas encore ; Photos a laissé 12 fichiers.
            history.filterNot { it.runId == FakeIds.RUN_DOCUMENTS }.map {
                if (it.runId == FakeIds.RUN_PHOTOS) it.copy(errors = 12, mainErrorKind = FileErrorKind.AccessDenied) else it
            },
        )
        else -> Triple(
            withSpace,
            jobs.map {
                when (it.id) {
                    FakeIds.JOB_PHOTOS -> it.copy(nextRunAt = photosNext)
                    FakeIds.JOB_DOCUMENTS -> if (scenario == FakeScenario.Warning) it else it.copy(status = JobStatus.Ok)
                    FakeIds.JOB_SAUVEGARDES -> if (scenario == FakeScenario.Warning) it
                    else it.copy(status = JobStatus.Ok, pendingConflicts = 0, lastRunAt = today.atTime(3, 0))
                    else -> it
                }
            },
            // Orange : Documents se synchronise (sa ligne de 21:24 n'existe pas encore), Sauvegardes garde ses conflits.
            history.filterNot { scenario == FakeScenario.Warning && it.runId == FakeIds.RUN_DOCUMENTS }.map {
                if (it.runId == FakeIds.RUN_SAUVEGARDES && scenario == FakeScenario.AllGood) {
                    it.copy(
                        at = today.atTime(3, 0), outcome = RunOutcome.Success, conflicts = 0, sent = 1_204,
                        sentBytes = 2_300_000_000L, duration = Duration.ofSeconds(312),
                    )
                } else it
            }.sortedByDescending { it.at },
        )
    }
}

/** Un ancien job « Serveur → NAS » de la v0.1 : deux stockages réseau, gardé désactivé par la migration. */
private fun archivesJob() = Job(
    FakeIds.JOB_ARCHIVES, "Archives",
    remote = Endpoint(FakeIds.NAS, "/archives"),
    local = Endpoint(FakeIds.SERVEUR, "/projets"),
    method = SyncMethod.SendMirror,
    triggers = Triggers(scheduled = true, interval = SyncInterval.Daily, wifiOnly = true),
    enabled = false,
    invalidReason = JobInvalidReason.BothRemote,
)

/**
 * Comment se répartit une synchro simulée.
 *
 * @property sentShare part des fichiers envoyés (du téléphone vers le stockage distant), le reste est reçu.
 */
internal data class RunPlan(
    val sentShare: Float,
    val sentFileBytes: Long,
    val receivedFileBytes: Long,
    val unchanged: Int,
)
