package com.allsync.bench

import androidx.compose.ui.platform.ViewRootForTest
import com.allsync.data.model.Endpoint
import com.allsync.data.model.Job
import com.allsync.storage.StorageSecret
import com.allsync.testing.setActiveNetwork
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.graphics.Canvas
import android.app.NotificationManager
import android.graphics.Bitmap
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.allsync.AllSyncApplication
import com.allsync.MainViewModel
import com.allsync.data.AllSyncRepository
import com.allsync.data.AppSettings
import com.allsync.data.EncryptedFolderChangeException
import com.allsync.data.ThemeMode
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.fake.FakeScenario
import com.allsync.di.AppContainer
import com.allsync.exec.QuickTile
import com.allsync.di.DefaultAppContainer
import com.allsync.exec.SyncScheduler
import com.allsync.system.SystemStatus
import com.allsync.update.AppUpdater
import org.junit.rules.TestName
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Analysis
import com.allsync.data.model.RunFailure
import com.allsync.data.model.RenamedFile
import com.allsync.data.model.SyncRun
import com.allsync.data.model.RunOutcome
import com.allsync.data.model.JobDraft
import com.allsync.data.model.JobStatus
import com.allsync.data.model.Side
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.ui.MainShell
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.Toaster
import com.allsync.ui.screens.dashboard.Greetings
import com.allsync.ui.screens.config.AvailableContent
import com.allsync.ui.screens.create.CustomIntervalFields
import com.allsync.update.UpdateInfo
import com.allsync.data.model.IntervalInput
import com.allsync.data.model.IntervalUnit
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.allsync.ui.screens.onboarding.BienvenueScreen
import com.allsync.ui.screens.onboarding.OnboardingFlow
import com.allsync.ui.screens.onboarding.PermissionsScreen
import com.allsync.ui.screens.onboarding.PremierStockageScreen
import com.allsync.ui.screens.onboarding.PretScreen
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.cs
import com.allsync.util.AppClock
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowEnvironment
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.time.LocalDateTime
import org.robolectric.Shadows.shadowOf
import java.time.Duration
import android.os.Looper

/** L'heure des maquettes : samedi 19 décembre 2026, 21:30 (« Bonsoir », Documents à 62 %). */
private val BenchNow: LocalDateTime = LocalDateTime.of(2026, 12, 19, 21, 30)

/** L'heure du banc, avancée par les captures qui en ont besoin (analyse périmée). */
internal var benchClock: LocalDateTime = BenchNow

/**
 * L'app du banc : données des maquettes à l'heure figée, synchro simulée arrêtée sur son état de départ. Le scénario
 * ([scenario], choisi par le test avant le premier accès au dépôt) donne les données de l'étape 1 ou celles des
 * maquettes A2 du tableau de bord. Pas de réseau : ni mise à jour, ni planification, ni état système réel.
 */
class BenchApplication : AllSyncApplication() {
    val fake by lazy { FakeRepository(appScope, clock = { benchClock }, tickMillis = 24 * 3_600_000L, scenario = scenario) }
    override val repository: AllSyncRepository by lazy { wrap(fake) }

    override val container: AppContainer by lazy {
        val real = DefaultAppContainer(this, appScope)
        object : AppContainer by real {
            override val repository: AllSyncRepository get() = this@BenchApplication.repository
            override val updater: AppUpdater = AppUpdater.None
            override val scheduler: SyncScheduler = SyncScheduler.None
            override val systemStatus: SystemStatus = SystemStatus.Fixed()
        }
    }

    companion object {
        var scenario: FakeScenario = FakeScenario.Step1

        /** Un test d'écran peut remplacer une partie du dépôt fictif (avant le premier accès au dépôt). */
        var wrap: (FakeRepository) -> AllSyncRepository = { it }
    }
}

/**
 * Banc de captures pour la revue visuelle : chaque écran, rendu avec les données fictives dans le thème de l'app,
 * écrit en PNG dans `app/build/screens/<Nom>.png` (noms des maquettes `docs/design/A/<Nom>.dc.html`).
 *
 * Conditions des maquettes : téléphone en français (règles de pluriel : « 0 conflit »), 390 × 844 dp à 1 px = 1 dp
 * (mdpi), thème clair, couleurs dynamiques coupées, animations supprimées (formes immobiles, entrées terminées), barre
 * d'état de 48 dp. Les écrans à dock ou barre flottante sont rendus dans la coquille (`MainShell`).
 *
 * Lancement (ignoré sans `-Pscreens`) :
 * `./gradlew :app:testDebugUnitTest --tests com.allsync.bench.ScreenBench -Pscreens`
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "fr-rFR-w390dp-h844dp-notnight-mdpi", application = BenchApplication::class)
class ScreenBench {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @get:Rule
    val testName = TestName()

    private var settings = AppSettings(theme = ThemeMode.Light, dynamicColor = false, onboardingDone = true)
    private lateinit var vm: MainViewModel

    @Before
    fun setUp() {
        assumeTrue("Banc de captures : lancer avec -Pscreens", System.getProperty("allsync.screens") == "true")
        benchClock = BenchNow
        AppClock.now = { benchClock }
        // La phrase de l'en-tête est tirée au sort dans l'app : ici la première, et la plus longue sur l'écran « problème ».
        Greetings.draw = if (testName.methodName == "tableauDeBordProbleme") 5 else 0
        // Le dépôt n'est créé qu'au premier accès (MainViewModel) : le scénario doit être choisi avant.
        BenchApplication.wrap = when (testName.methodName) {
            "analyseRenommages", "analyseRenommagesListe", "termineRenommages", "historiqueRenommages" -> ::renames
            "termineEchec" -> { fake -> photosFailed(fake, RunFailure.AuthRejected(FakeIds.NAS)) }
            "termineChiffrementIllisible" -> { fake -> photosFailed(fake, RunFailure.Unexpected(RunFailure.ENCRYPTED_FOLDER_UNREADABLE)) }
            "termineDossierChiffre" -> { fake -> photosFailed(fake, RunFailure.Unexpected(RunFailure.FOLDER_ENCRYPTED)) }
            "nouveau3DossierAVerifier" -> { fake ->
                object : AllSyncRepository by fake {
                    override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long =
                        if (encryptionPassword == null) fake.saveJob(job) else throw EncryptedFolderChangeException(unverified = true)
                }
            }
            "nouveau3AutreDossier" -> { fake ->
                object : AllSyncRepository by fake {
                    override suspend fun saveJob(job: Job, encryptionPassword: StorageSecret.Password?): Long =
                        if (job.options.encrypt) fake.saveJob(job, encryptionPassword) else throw EncryptedFolderChangeException()
                }
            }
            "jobHeure", "jobsHeure", "termineHeure" -> ::photosAtThree
            else -> { fake -> fake }
        }
        BenchApplication.scenario = when (testName.methodName) {
            "tableauDeBordProbleme", "tableauDeBordProblemeFeuille", "jobs", "historiqueIncomplete", "jobIncomplete", "termineIncomplete" -> FakeScenario.Attention
            "tableauDeBordAttention", "tableauDeBordAttentionFeuille", "jobsChoix", "tableauDeBordChoixFeuille", "analyseDossierVide" -> FakeScenario.Warning
            "tableauDeBordRecreer", "jobsRecreer", "jobRecreer", "nouveau1Recreer", "nouveau2Recreer" -> FakeScenario.Migrated
            "tableauDeBordOk", "analyseSuppressions", "analyseSuppressionsListe", "analyseEnvoisListe", "analyseIgnoresListe", "analyseSuppressionChoisie", "analyseRefaite", "analyseGrandTexte" -> FakeScenario.AllGood
            else -> FakeScenario.Step1
        }
        val activity = rule.activity
        // « Supprimer les animations » : formes immobiles et entrées déjà jouées (LocalReduceMotion).
        Settings.Global.putFloat(activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        vm = MainViewModel(activity.application)
    }

    // ---- 0 · Premier lancement -----------------------------------------------------------------------------------

    @Test fun bienvenue() = shot("Bienvenue") { BienvenueScreen(vm, NoFlow) }

    @Test fun permissions() {
        // Robolectric n'a pas de stockage externe : sans lui, « Accès aux fichiers » ne peut pas être lu.
        ShadowEnvironment.addExternalDir("emulated/0")
        shot("Permissions") { PermissionsScreen(vm, NoFlow) }
    }

    @Test fun premierStockage() = shot("PremierStockage", settleMs = 5_000) { PremierStockageScreen(vm, NoFlow) }

    @Test fun pret() = shot("Pret") { PretScreen(FakeIds.NAS, vm, NoFlow) }

    // ---- 1 · Synchroniser ----------------------------------------------------------------------------------------

    /**
     * Onglet Accueil minimaliste : un léger souci (orange, les conflits de Sauvegardes, Documents en cours), un
     * problème (rouge, le serveur FTP injoignable), puis tout va bien ; « Voir » ouvre la feuille « À vérifier ».
     */
    @Test fun tableauDeBordAttention() = shell("TableauDeBord-attention")

    @Test fun tableauDeBordAttentionFeuille() = shell("TableauDeBord-attention-feuille", interact = { openAlertsSheet() })

    @Test fun tableauDeBordProbleme() = shell("TableauDeBord-probleme")

    @Test fun tableauDeBordProblemeFeuille() = shell("TableauDeBord-probleme-feuille", interact = { openAlertsSheet() })

    @Test fun tableauDeBordOk() = shell("TableauDeBord-ok")

    @Test fun jobs() = shell("Jobs") { selectTab(Tab.Jobs) }

    /** Les conflits de Sauvegardes tranchés, mais pas encore appliqués : la carte et l'alerte le disent en orange. */
    @Test fun jobsChoix() {
        decideConflicts()
        shell("Jobs-choix") { selectTab(Tab.Jobs) }
    }

    @Test fun tableauDeBordChoixFeuille() {
        decideConflicts()
        shell("TableauDeBord-choix-feuille", interact = { openAlertsSheet() })
    }

    /** Après la migration v1 → v2 : un job de la v0.1 à recréer (deux stockages réseau). */
    @Test fun tableauDeBordRecreer() = shell("TableauDeBord-recreer")

    @Test fun jobsRecreer() = shell("Jobs-recreer") { selectTab(Tab.Jobs) }

    @Test fun jobRecreer() = shell("Job-recreer") {
        selectTab(Tab.Jobs)
        open(Screen.Job(FakeIds.JOB_ARCHIVES))
    }

    /** « Recréer » : l'étape 1 en modification, le dossier local (sur le serveur) retiré. */
    @Test fun nouveau1Recreer() {
        vm.recreateJob(FakeIds.JOB_ARCHIVES)
        shell("Nouveau1-recreer")
    }

    /** « Recréer », étape 2 : la méthode reprise du job (un miroir) et son avertissement, avant d'enregistrer. */
    @Test fun nouveau2Recreer() {
        vm.recreateJob(FakeIds.JOB_ARCHIVES)
        shell("Nouveau2-recreer") { open(Screen.Nouveau2(FakeIds.JOB_ARCHIVES, recreate = true)) }
    }

    /** L'ancien Accueil de l'étape 1, aujourd'hui l'onglet Jobs, avec les données de l'étape 1. */
    @Test fun accueil() = shell("Accueil") { selectTab(Tab.Jobs) }

    @Test fun job() = shell("Job") { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    @Test fun analyse() = shell("Analyse") {
        open(Screen.Job(FakeIds.JOB_PHOTOS))
        open(Screen.Analyse(FakeIds.JOB_PHOTOS))
    }

    /** « Synchroniser » en données mobiles sur un job prévu pour le Wi-Fi : la question avant de lancer. */
    @Test fun jobDonneesMobiles() = shell("Job-donnees-mobiles", dialog = true, interact = { askMobileData("Synchroniser") }) {
        open(Screen.Job(FakeIds.JOB_PHOTOS))
    }

    @Test fun jobsDonneesMobiles() = shell("Jobs-donnees-mobiles", dialog = true, interact = { askMobileData("Tout lancer") }) { selectTab(Tab.Jobs) }

    /** Un Wi-Fi facturé à l'usage (partage de connexion). */
    @Test fun jobReseauFacture() =
        shell("Job-reseau-facture", dialog = true, interact = { askMobileData("Synchroniser", TRANSPORT_WIFI) }) { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    /** « Dupliquer » : la copie est désactivée. */
    @Test fun jobDuplique() = shell(
        "Job-duplique",
        interact = {
            rule.onNodeWithContentDescription("Plus d’options").performClick()
            pass(1_000)
            rule.onNodeWithText("Dupliquer").performClick()
            pass(500)
            vm.nav.replaceTop(Screen.Job(vm.repository.jobs.value.last().id))
        },
    ) { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    /** « Envoyer puis supprimer » : les fichiers comptent à envoyer et à supprimer du téléphone. */
    @Test fun analyseDeplacement() {
        val photos = checkNotNull(vm.repository.job(FakeIds.JOB_PHOTOS))
        runBlocking { vm.repository.saveJob(photos.copy(method = SyncMethod.SendThenDelete)) }
        vm.repository.analyze(FakeIds.JOB_PHOTOS)
        shell("Analyse-deplacement") {
            open(Screen.Job(FakeIds.JOB_PHOTOS))
            open(Screen.Analyse(FakeIds.JOB_PHOTOS))
        }
    }

    /** À double sens, avec des suppressions des deux côtés. */
    @Test fun analyseSuppressions() = shell("Analyse-suppressions") { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** Rien que des fichiers renommés, sur le NAS et sur le téléphone : le bouton les compte. */
    @Test fun analyseRenommages() = shell("Analyse-renommages") { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** Les listes des tuiles et des lignes : ce qui part (remplacés d'abord), ce qui est renommé, ce qui est ignoré. */
    @Test fun analyseEnvoisListe() = analysisList("Analyse-envois-liste") { rule.onNodeWithContentDescription("à envoyer", substring = true) }

    @Test fun analyseRenommagesListe() = analysisList("Analyse-renommages-liste") { rule.onNodeWithText("14 fichiers à renommer") }

    @Test fun analyseIgnoresListe() = analysisList("Analyse-ignores-liste") { rule.onNodeWithText("5 éléments ignorés") }

    private fun analysisList(name: String, node: () -> SemanticsNodeInteraction) =
        shell(name, interact = { node().performSemanticsAction(SemanticsActions.OnClick) }) { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** La tuile touchée : la liste des fichiers à supprimer du stockage. */
    @Test fun analyseSuppressionsListe() = shell(
        "Analyse-suppressions-liste",
        interact = { rule.onNodeWithContentDescription("14 à supprimer", substring = true).performSemanticsAction(SemanticsActions.OnClick) },
    ) { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** Conflit « supprimé d'un côté » tranché pour ce côté : « Supprimer », et une suppression de plus au-dessus. */
    @Test fun analyseSuppressionChoisie() = shell(
        "Analyse-suppression-choisie",
        interact = {
            rule.onNodeWithText("Facture_2026.pdf").performSemanticsAction(SemanticsActions.OnClick)
            rule.mainClock.advanceTimeBy(1_000)
            rule.onNodeWithText("Supprimer").performSemanticsAction(SemanticsActions.OnClick)
            pass(1_000)
            rule.onRoot().performTouchInput { swipeUp() }
        },
    ) { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** Le job se synchronise et aucune analyse n'est prête. */
    @Test fun analysePendantSynchro() = shell("Analyse-pendant-synchro") { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    /** Dossier vidé sur le NAS : à confirmer. */
    @Test fun analyseDossierVide() = shell("Analyse-dossier-vide") { open(Screen.Analyse(FakeIds.JOB_PHOTOS)) }

    /** « Synchroniser » plus de 10 min après l'analyse : elle est refaite, rien n'est lancé. */
    @Test fun analyseRefaite() = shell(
        "Analyse-refaite",
        interact = {
            benchClock = BenchNow.plusMinutes(12)
            rule.onNodeWithText("Synchroniser", substring = true).performClick()
            pass(3_000)
        },
    ) { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    @Test fun enCours() = shell("EnCours") { open(Screen.EnCours(FakeIds.JOB_DOCUMENTS)) }

    /** En pause : la page, la carte du job et la pastille du tableau de bord ; puis avec une autre synchro en cours. */
    @Test fun enCoursPause() {
        vm.repository.pauseSync(FakeIds.JOB_DOCUMENTS)
        shell("EnCours-pause") { open(Screen.EnCours(FakeIds.JOB_DOCUMENTS)) }
    }

    @Test fun jobsPause() {
        vm.repository.pauseSync(FakeIds.JOB_DOCUMENTS)
        shell("Jobs-pause") { selectTab(Tab.Jobs) }
    }

    @Test fun tableauDeBordPause() {
        vm.repository.pauseSync(FakeIds.JOB_DOCUMENTS)
        shell("TableauDeBord-pause")
    }

    @Test fun tableauDeBordPauseEtEnCours() {
        vm.repository.pauseSync(FakeIds.JOB_DOCUMENTS)
        vm.repository.startSync(FakeIds.JOB_PHOTOS)
        shell("TableauDeBord-pause-et-en-cours")
    }

    /** Demandée sans réseau : « En attente du réseau… » et Annuler. */
    @Test fun enCoursSansReseau() {
        vm.repository.stopSync(FakeIds.JOB_DOCUMENTS)
        shell("EnCours-sans-reseau", interact = { pass(6_000) }) { open(Screen.EnCours(FakeIds.JOB_PHOTOS)) }
    }

    @Test fun termine() = shell("Termine") { open(Screen.Termine(FakeIds.RUN_DOCUMENTS)) }

    /** Une synchro « Envoyer uniquement » (Photos) : envoyés, non copiés, conflits, inchangés. */
    @Test fun termineEnvoi() = shell("Termine-envoi") { open(Screen.Termine(FakeIds.RUN_PHOTOS)) }

    /** 12 fichiers non copiés : l'orange de « Incomplète », comme l'Historique et le Détail du job. */
    @Test fun termineIncomplete() = shell("Termine-incomplete") {
        open(Screen.Termine(checkNotNull(vm.repository.job(FakeIds.JOB_PHOTOS)?.lastRunId)))
    }

    /** Mot de passe refusé : « Ouvrir le stockage ». */
    @Test fun termineEchec() = shell("Termine-echec") { open(Screen.Termine(FakeIds.RUN_PHOTOS)) }

    /** Une synchro à double sens qui a renommé et supprimé. */
    @Test fun termineRenommages() = shell("Termine-renommages") { open(Screen.Termine(FakeIds.RUN_DOCUMENTS)) }

    @Test fun historiqueRenommages() = shell("Historique-renommages") { selectTab(Tab.History) }

    private fun renames(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override val analyses = MutableStateFlow(
            mapOf(
                FakeIds.JOB_DOCUMENTS to Analysis(
                    FakeIds.JOB_DOCUMENTS, SyncMethod.TwoWay, comparedFiles = 1_248, duration = Duration.ofSeconds(3), conflicts = emptyList(),
                    identical = 1_233, createdAt = benchClock,
                    renamedOnRemote = List(14) {
                        val new = "Factures/2026/Facture %02d.pdf".format(it + 1)
                        RenamedFile(if (it % 2 == 0) "Factures/2026/scan_%04d.pdf".format(it + 31) else "À trier/Facture %02d.pdf".format(it + 1), new)
                    },
                    renamedOnLocal = listOf(RenamedFile("Notes.md", "Notes réunion.md")),
                ),
            ),
        )
        override val runs = MutableStateFlow(emptyMap<Long, SyncRun>())
        override val history = MutableStateFlow(
            fake.history.value.map {
                when (it.runId) {
                    FakeIds.RUN_DOCUMENTS -> it.copy(renamed = 14, deleted = 2)
                    FakeIds.RUN_PHOTOS -> it.copy(sent = 0, sentBytes = 0, renamed = 3)
                    else -> it
                }
            },
        )
    }

    private fun photosFailed(fake: FakeRepository, failure: RunFailure): AllSyncRepository = object : AllSyncRepository by fake {
        override val history = MutableStateFlow(
            fake.history.value.map {
                if (it.runId != FakeIds.RUN_PHOTOS) it
                else it.copy(outcome = RunOutcome.Failed, failure = failure, sent = 0, sentBytes = 0)
            },
        )
    }

    // ---- 2 · Créer un job ----------------------------------------------------------------------------------------

    @Test fun nouveau1() = shell("Nouveau1") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
    }

    @Test fun dossier() = shell("Dossier") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Dossier(Side.Remote))
    }

    @Test fun nouveau2() = shell("Nouveau2") {
        // La maquette de l'étape 2 montre « En charge uniquement » coupé (le Détail du job, lui, l'affiche activé).
        vm.startDraft(photosDraft().let { it.copy(triggers = it.triggers.copy(chargingOnly = false)) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    /** « Planifier » touché : les quatre choix rapides et « Personnalisé… » (ici choisi : toutes les 1 h 30). */
    @Test fun nouveau2Planifier() = shell("Nouveau2-planifier", interact = { rule.onNodeWithText("Planifier").performClick() }) {
        vm.startDraft(photosDraft().let { it.copy(triggers = it.triggers.copy(interval = SyncInterval(90))) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    /** « Chaque jour à une heure précise » choisi : la feuille, puis l'étape 2 et le Détail du job. */
    @Test fun nouveau2PlanifierHeure() = shell("Nouveau2-planifier-heure", interact = { rule.onNodeWithText("Planifier").performClick() }) {
        vm.startDraft(photosDraft().let { it.copy(triggers = it.triggers.copy(dailyAt = 180)) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    @Test fun nouveau2Heure() = shell("Nouveau2-heure") {
        vm.startDraft(photosDraft().let { it.copy(triggers = it.triggers.copy(dailyAt = 180)) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    @Test fun nouveau2HeureDialogue() = shell(
        "Nouveau2-heure-dialogue", dialog = true,
        interact = {
            rule.onNodeWithText("Planifier").performClick()
            rule.mainClock.advanceTimeBy(1_000)
            rule.onNodeWithText("Chaque jour à une heure précise").performClick()
        },
    ) {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    private fun photosAtThree(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        private fun com.allsync.data.model.Job.atThree() = if (id != FakeIds.JOB_PHOTOS) this else copy(
            triggers = triggers.copy(dailyAt = 180),
            nextRunAt = BenchNow.toLocalDate().plusDays(1).atTime(3, 0),
        )
        override val jobs = MutableStateFlow(fake.jobs.value.map { it.atThree() })
        override fun job(id: Long) = jobs.value.firstOrNull { it.id == id }
    }

    @Test fun jobHeure() = shell("Job-heure") { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    @Test fun jobsHeure() = shell("Jobs-heure") { selectTab(Tab.Jobs) }

    @Test fun termineHeure() = shell("Termine-heure") { open(Screen.Termine(FakeIds.RUN_PHOTOS)) }

    /** La tuile est déjà dans les réglages rapides. */
    @Test fun reglagesTuileAjoutee() {
        QuickTile.setAdded(rule.activity, true)
        shell("Reglages-tuile-ajoutee") { open(Screen.Reglages) }
    }

    /**
     * « Personnalisé… » : le contenu du dialogue (le nombre, son unité, l'erreur dessous), posé sur une carte de
     * dialogue. Le vrai dialogue n'est pas capturé : son champ prend le focus et Robolectric n'est alors jamais au repos.
     */
    @Test fun nouveau2Personnalise() = shot("Nouveau2-personnalise") {
        Box(Modifier.fillMaxSize().background(Color(0x52000000)), contentAlignment = Alignment.Center) {
            Column(
                Modifier.width(312.dp).clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerHigh).padding(24.dp),
            ) {
                Text("Intervalle personnalisé", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
                Box(Modifier.padding(top = 16.dp)) {
                    CustomIntervalFields(
                        "10", {}, IntervalUnit.Minutes, {}, IntervalInput.parse("10", IntervalUnit.Minutes), onDone = {},
                    )
                }
            }
        }
    }

    /**
     * La fenêtre « Version 0.3 disponible » au démarrage : son contenu avec les vraies notes de `v0.3.md`, posé sur une
     * carte de dialogue (le vrai dialogue ne laisse pas Robolectric au repos).
     */
    @Test fun miseAJour() = shot("MiseAJour") {
        val info = UpdateInfo("0.3", "v0.3", java.io.File("../.github/release-notes/v0.3.md").readText(), "", 8_677_322L, null)
        Box(Modifier.fillMaxSize().background(Color(0x52000000)), contentAlignment = Alignment.Center) {
            Column(
                Modifier.width(312.dp).clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainerHigh).padding(24.dp),
            ) {
                Text("Version 0.3 disponible", style = MaterialTheme.typography.headlineSmall, color = cs.onSurface)
                Box(Modifier.padding(top = 16.dp)) { AvailableContent(info) }
                Row(Modifier.fillMaxWidth().padding(top = 24.dp), horizontalArrangement = Arrangement.End) {
                    Text("Plus tard", Modifier.padding(12.dp), color = cs.primary, style = MaterialTheme.typography.labelLarge)
                    Text("Installer", Modifier.padding(12.dp), color = cs.primary, style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }

    /** « Envoyer puis supprimer » : l'avertissement de suppression après transfert, sous le groupe Envoi. */
    @Test fun nouveau2Deplacement() = shell("Nouveau2-deplacement") {
        vm.startDraft(photosDraft().withMethod(SyncMethod.SendThenDelete))
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    /** « Réception miroir » : pas de « nouvelle photo », avertissement de suppression sur le téléphone. */
    @Test fun nouveau2Reception() = shell("Nouveau2-reception") {
        vm.startDraft(photosDraft().withMethod(SyncMethod.ReceiveMirror))
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    /** « Réception miroir » choisie au doigt : l'avertissement remonte au-dessus des boutons du bas. */
    @Test fun nouveau2ReceptionChoisie() =
        shell("Nouveau2-reception-choisie", interact = { rule.onNodeWithText("Réception miroir").performClick() }) {
            vm.startDraft(photosDraft())
            open(Screen.Nouveau1())
            open(Screen.Nouveau2())
        }

    /** Nouveau job vide : les deux cartes neutres, distant en haut. */
    @Test fun nouveau1Vide() = shell("Nouveau1-vide") {
        vm.startDraft()
        open(Screen.Nouveau1())
    }

    /** Idée « Récupérer ma musique » : le dossier du stockage reste à choisir, « Suivant » grisé. */
    @Test fun nouveau1Musique() = shell("Nouveau1-musique") {
        vm.startDraft(
            JobDraft(name = "Musique", local = Endpoint(FakeIds.PHONE, "/Music"), method = SyncMethod.ReceiveMirror),
        )
        open(Screen.Nouveau1())
    }

    @Test fun dossierLocal() = shell("Dossier-local") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Dossier(Side.Local))
    }

    @Test fun jobMusique() = shell("Job-reception") { open(Screen.Job(FakeIds.JOB_MUSIQUE)) }

    @Test fun nouveau3() = shell("Nouveau3") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
        open(Screen.Nouveau3())
    }

    /** L'option « Chiffrer sur le stockage » allumée, puis sa feuille : vide, et avec deux mots de passe différents. */
    @Test fun nouveau3Chiffre() = shell("Nouveau3-chiffre", interact = { rule.onNodeWithText("Chiffrer sur le stockage").performScrollTo() }) {
        vm.startDraft(photosDraft().let { it.copy(options = it.options.copy(encrypt = true), encryptionPassword = StorageSecret.Password("mot de passe".toCharArray())) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau3())
    }

    @Test fun nouveau3FeuilleChiffrement() = shell("Nouveau3-feuille-chiffrement", dialog = true, interact = { rule.onNodeWithText("Chiffrer sur le stockage").performClick() }) {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Nouveau3())
    }

    @Test fun nouveau3FeuilleChiffrementErreur() = shell(
        "Nouveau3-feuille-chiffrement-erreur", dialog = true,
        interact = {
            rule.onNodeWithText("Chiffrer sur le stockage").performClick()
            pass(1_000)
            rule.onAllNodes(hasSetTextAction())[0].performTextInput("mot de passe")
            rule.onAllNodes(hasSetTextAction())[1].performTextInput("mot de paste")
        },
    ) {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Nouveau3())
    }

    /** Un job chiffré importé, sans son mot de passe : le Détail le dit, ses options aussi. */
    @Test fun jobChiffreSansMotDePasse() {
        encryptPhotos(missing = true)
        shell("Job-chiffre-sans-mot-de-passe") { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
    }

    @Test fun nouveau3ChiffreSansMotDePasse() {
        encryptPhotos(missing = true)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        shell("Nouveau3-chiffre-sans-mot-de-passe", interact = { rule.onNodeWithText("Chiffrer sur le stockage").performScrollTo() })
    }

    @Test fun nouveau3FeuilleChiffrementARetaper() {
        encryptPhotos(missing = true)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        shell("Nouveau3-feuille-chiffrement-a-retaper", dialog = true, interact = { rule.onNodeWithText("Chiffrer sur le stockage").performClick() })
    }

    @Test fun nouveau3FeuilleChiffrementChanger() {
        encryptPhotos(missing = false)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        shell("Nouveau3-feuille-chiffrement-changer", dialog = true, interact = { rule.onNodeWithText("Chiffrer sur le stockage").performClick() })
    }

    /** Le Détail d'un job chiffré, en bas de page. */
    @Test fun jobChiffre() {
        encryptPhotos(missing = false)
        shell("Job-chiffre", interact = { rule.onNodeWithText("Chiffré sur le stockage").performScrollTo() }) { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
    }

    /** Une synchro refusée : le dossier distant ne se déchiffre pas. */
    @Test fun termineChiffrementIllisible() {
        encryptPhotos(missing = false)
        shell("Termine-chiffrement-illisible") { open(Screen.Termine(FakeIds.RUN_PHOTOS)) }
    }

    /** « Enregistrer » refusé : le chiffrement change, il faut un autre dossier. */
    @Test fun nouveau3AutreDossier() {
        encryptPhotos(missing = false)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        vm.updateDraft { it.copy(options = it.options.copy(encrypt = false)) }
        shell("Nouveau3-autre-dossier", dialog = true, interact = { rule.onNodeWithText("Enregistrer").performClick() })
    }

    /** « Enregistrer » refusé : le dossier n'a pas pu être relu avec l'ancien mot de passe. */
    @Test fun nouveau3DossierAVerifier() {
        encryptPhotos(missing = false)
        vm.editJob(FakeIds.JOB_PHOTOS, 3)
        vm.updateDraft { it.copy(encryptionPassword = StorageSecret.Password("un nouveau".toCharArray())) }
        shell("Nouveau3-dossier-a-verifier", dialog = true, interact = { rule.onNodeWithText("Enregistrer").performClick() })
    }

    /** Une synchro refusée : le job n'est pas chiffré, son dossier distant l'est. */
    @Test fun termineDossierChiffre() = shell("Termine-dossier-chiffre") { open(Screen.Termine(FakeIds.RUN_PHOTOS)) }

    /** « Supprimer » un job chiffré : le mot de passe part avec lui. */
    @Test fun jobChiffreSupprimer() {
        encryptPhotos(missing = false)
        shell("Job-chiffre-supprimer", dialog = true, interact = {
            rule.onNodeWithContentDescription("Plus d’options").performClick()
            pass(1_000)
            rule.onNodeWithText("Supprimer").performClick()
        }) { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
    }

    private fun encryptPhotos(missing: Boolean) {
        val photos = checkNotNull(vm.repository.job(FakeIds.JOB_PHOTOS))
        runBlocking { vm.repository.saveJob(photos.copy(options = photos.options.copy(encrypt = true), encryptionPasswordMissing = missing)) }
    }

    /** « Créer le job » alors que « Musique », un miroir, contient le dossier choisi. */
    @Test fun nouveau3DossierPartage() = shell("Nouveau3-dossier-partage", interact = { rule.onNodeWithText("Créer le job").performClick() }) {
        vm.startDraft(
            photosDraft().copy(name = "Vinyles", local = Endpoint(FakeIds.PHONE, "/Music/Vinyles"), method = SyncMethod.ReceiveOnly),
        )
        open(Screen.Nouveau1())
        open(Screen.Nouveau3())
    }

    // ---- 3 · Suivre et configurer --------------------------------------------------------------------------------

    @Test fun historique() = shell("Historique") { selectTab(Tab.History) }

    /** Une synchro qui a laissé 12 fichiers : « Incomplète », en orange. */
    @Test fun historiqueIncomplete() = shell("Historique-incomplete") { selectTab(Tab.History) }

    @Test fun jobIncomplete() = shell("Job-incomplete") { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    /** « Voir le journal » d'une synchro : la puce « Job : X ». */
    @Test fun historiqueJob() {
        vm.openJournal(FakeIds.JOB_PHOTOS)
        shell("Historique-job")
    }

    /** Un très grand texte système : les en-têtes et les lignes s'agrandissent, les puces défilent. */
    @Test fun historiqueGrandTexte() = shell("Historique-grand-texte", fontScale = 2f) { selectTab(Tab.History) }

    @Test fun dossierGrandTexte() = shell("Dossier-grand-texte", fontScale = 2f) {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Dossier(Side.Remote))
    }

    /** Les cartes des deux dossiers et la ligne des suppressions, en très grand texte. */
    @Test fun nouveau1GrandTexte() = shell("Nouveau1-grand-texte", fontScale = 2f) {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
    }

    @Test fun analyseGrandTexte() = shell("Analyse-grand-texte", fontScale = 2f) { open(Screen.Analyse(FakeIds.JOB_DOCUMENTS)) }

    @Test fun stockages() = shell("Stockages") { selectTab(Tab.Storages) }

    /** Adresse changée sans retaper le mot de passe : « Tester » n'envoie pas celui du coffre et le redemande. */
    @Test fun ajoutStockageRetaper() = shell(
        "AjoutStockage-retaper",
        interact = {
            rule.onNodeWithText("192.168.1.20").performTextReplacement("192.168.1.77")
            rule.onNodeWithText("Tester").performClick()
            pass(1_000)
            rule.onNodeWithText("OK").performClick()
            pass(1_000)
            rule.onRoot().performTouchInput { swipeUp() }
        },
    ) { open(Screen.AjoutStockage(editStorageId = FakeIds.NAS)) }

    /** Coffre du téléphone en panne : le message vient à l'écran tout seul, juste au-dessus des boutons. */
    @Test fun ajoutStockageCoffre() = shell(
        "AjoutStockage-coffre",
        interact = {
            (vm.repository as FakeRepository).vaultBroken = true
            rule.onNodeWithText("Enregistrer").performClick()
            pass(1_500)
        },
    ) { open(Screen.AjoutStockage(editStorageId = FakeIds.NAS)) }

    @Test fun ajoutStockage() = shell("AjoutStockage") {
        selectTab(Tab.Storages)
        open(Screen.AjoutStockage(preset = StorageType.SMB, host = "192.168.1.20"))
    }

    /** Une adresse illisible : la raison sous le champ, « Enregistrer » grisé. */
    @Test fun ajoutStockageAdresse() = shell(
        "AjoutStockage-adresse",
        interact = {
            rule.onNodeWithText("192.168.1.20").performTextReplacement("nas local")
            pass(1_000)
        },
    ) { open(Screen.AjoutStockage(preset = StorageType.SMB, host = "192.168.1.20")) }

    /** « Conflits et erreurs » allumé alors qu'Android bloque les notifications. */
    @Test fun reglagesNotificationsRefusees() {
        shadowOf(rule.activity.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(false)
        shell("Reglages-notifications", interact = {
            rule.onRoot().performTouchInput { swipeUp() }
            pass(1_000)
        }) { open(Screen.Reglages) }
    }

    @Test fun reglages() {
        // La maquette montre « Thème : Système » ; le qualificatif `notnight` le rend clair comme les autres écrans.
        settings = settings.copy(theme = ThemeMode.System)
        shell("Reglages") { open(Screen.Reglages) }
    }

    /** « Données mobiles » : Jamais ou Toujours. */
    @Test fun reglagesDonneesMobiles() =
        shell("Reglages-donnees-mobiles", dialog = true, interact = { rule.onNodeWithText("Données mobiles").performClick() }) { open(Screen.Reglages) }

    // ---- Outils --------------------------------------------------------------------------------------------------

    /** Tous les conflits de Sauvegardes ont un choix. */
    private fun decideConflicts() {
        val job = checkNotNull(vm.repository.job(FakeIds.JOB_SAUVEGARDES))
        runBlocking { vm.repository.saveJob(job.copy(status = JobStatus.Ok, pendingConflicts = 0, choicesToApply = 2)) }
    }

    /** Touche [button] sur un réseau facturé à l'usage : les données mobiles, sauf autre [transport]. */
    private fun askMobileData(button: String, transport: Int = TRANSPORT_CELLULAR) {
        rule.activity.setActiveNetwork(transport, metered = true)
        rule.onNodeWithText(button).performClick()
    }

    /** Touche « Voir » sous l'état de l'Accueil. */
    private fun openAlertsSheet() {
        rule.onNodeWithText("Voir").performClick()
    }

    /** Le job Photos de la maquette, comme s'il était en cours de création. */
    private fun photosDraft(): JobDraft = JobDraft.from(checkNotNull(vm.repository.job(FakeIds.JOB_PHOTOS)))

    /** Un écran de la coquille : onglets et dock, ou pages ouvertes par [navigate] par-dessus. */
    private fun shell(
        name: String, interact: () -> Unit = {}, fontScale: Float = 1f, dialog: Boolean = false,
        navigate: com.allsync.nav.Navigator.() -> Unit = {},
    ) {
        vm.nav.navigate()
        shot(name, interact = interact, fontScale = fontScale, dialog = dialog) { MainShell(vm) }
    }

    /** Un dialogue est une fenêtre à part : il est dessiné au milieu de la page assombrie, comme le fait Android. */
    private fun captureWithDialog(): Bitmap {
        val (page, dialog) = rule.onAllNodes(isRoot()).fetchSemanticsNodes().map { (it.root as ViewRootForTest).view.rootView }
        val bitmap = Bitmap.createBitmap(page.width, page.height, Bitmap.Config.ARGB_8888)
        rule.runOnUiThread {
            Canvas(bitmap).apply {
                page.draw(this)
                drawColor(0x52000000)
                translate((page.width - dialog.width) / 2f, (page.height - dialog.height) / 2f)
                dialog.draw(this)
            }
        }
        return bitmap
    }

    /** Laisse passer [ms] pour les délais du faux dépôt (l'horloge de Compose n'avance que les animations). */
    private fun pass(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        rule.mainClock.advanceTimeBy(ms)
        rule.waitForIdle()
    }

    /** [interact] : touches faites avant la capture (puce de filtre…), une fois l'écran posé. */
    private fun shot(
        name: String, settleMs: Long = 2_000, interact: () -> Unit = {}, fontScale: Float = 1f, dialog: Boolean = false,
        content: @Composable () -> Unit,
    ) {
        val activity = rule.activity
        rule.setContent {
            val toaster = remember { Toaster() }
            AllSyncTheme(settings) {
                CompositionLocalProvider(LocalToaster provides toaster, LocalDensity provides Density(1f, fontScale)) {
                    Box(Modifier.fillMaxSize().background(cs.surface)) { content() }
                }
            }
        }
        rule.runOnUiThread {
            // Bord à bord avec la barre d'état de 48 dp des maquettes.
            WindowCompat.setDecorFitsSystemWindows(activity.window, false)
            val insets = WindowInsetsCompat.Builder()
                .setInsets(WindowInsetsCompat.Type.statusBars(), Insets.of(0, StatusBarDp, 0, 0))
                .build()
            ViewCompat.dispatchApplyWindowInsets(activity.window.decorView, insets)
        }
        rule.mainClock.advanceTimeBy(settleMs)
        rule.waitForIdle()
        interact()
        rule.mainClock.advanceTimeBy(settleMs)
        rule.waitForIdle()
        val bitmap = if (dialog) captureWithDialog() else rule.onRoot().captureToImage().asAndroidBitmap()
        val dir = File(System.getProperty("allsync.screens.dir") ?: "build/screens").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        /** Barre d'état des maquettes (mdpi : 1 px = 1 dp). */
        const val StatusBarDp = 48
    }
}

/** Le parcours d'accueil du banc : aucun bouton n'y mène nulle part. */
private object NoFlow : OnboardingFlow {
    override fun next() = Unit
    override fun back() = Unit
    override fun addStorage(preset: StorageType?, device: DiscoveredDevice?) = Unit
    override fun skipStorage() = Unit
    override fun finish(then: Screen?) = Unit
}
