package com.allsync.bench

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
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onRoot
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.allsync.AllSyncApplication
import com.allsync.MainViewModel
import com.allsync.data.AllSyncRepository
import com.allsync.data.AppSettings
import com.allsync.data.ThemeMode
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.fake.FakeScenario
import com.allsync.di.AppContainer
import com.allsync.di.DefaultAppContainer
import com.allsync.exec.SyncScheduler
import com.allsync.system.SystemStatus
import com.allsync.update.AppUpdater
import org.junit.rules.TestName
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.JobDraft
import com.allsync.data.model.Side
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.ui.MainShell
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.Toaster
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
import java.time.LocalDateTime

/** L'heure des maquettes : samedi 19 décembre 2026, 21:30 (« Bonsoir », Documents à 62 %). */
private val BenchNow: LocalDateTime = LocalDateTime.of(2026, 12, 19, 21, 30)

/**
 * L'app du banc : données des maquettes à l'heure figée, synchro simulée arrêtée sur son état de départ. Le scénario
 * ([scenario], choisi par le test avant le premier accès au dépôt) donne les données de l'étape 1 ou celles des
 * maquettes A2 du tableau de bord. Pas de réseau : ni mise à jour, ni planification, ni état système réel.
 */
class BenchApplication : AllSyncApplication() {
    override val repository: AllSyncRepository by lazy {
        FakeRepository(appScope, clock = { BenchNow }, tickMillis = 24 * 3_600_000L, scenario = scenario)
    }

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
        AppClock.now = { BenchNow }
        // Le dépôt n'est créé qu'au premier accès (MainViewModel) : le scénario doit être choisi avant.
        BenchApplication.scenario = when (testName.methodName) {
            "tableauDeBordAttention", "jobs" -> FakeScenario.Attention
            "tableauDeBordOk" -> FakeScenario.AllGood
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

    /** Onglet Accueil (maquettes A2) : quelque chose à vérifier, puis tout va bien. */
    @Test fun tableauDeBordAttention() = shell("TableauDeBord-attention")

    @Test fun tableauDeBordOk() = shell("TableauDeBord-ok")

    @Test fun jobs() = shell("Jobs") { selectTab(Tab.Jobs) }

    /** L'ancien Accueil de l'étape 1, aujourd'hui l'onglet Jobs, avec les données de l'étape 1. */
    @Test fun accueil() = shell("Accueil") { selectTab(Tab.Jobs) }

    @Test fun job() = shell("Job") { open(Screen.Job(FakeIds.JOB_PHOTOS)) }

    @Test fun analyse() = shell("Analyse") {
        open(Screen.Job(FakeIds.JOB_PHOTOS))
        open(Screen.Analyse(FakeIds.JOB_PHOTOS))
    }

    @Test fun enCours() = shell("EnCours") { open(Screen.EnCours(FakeIds.JOB_DOCUMENTS)) }

    @Test fun termine() = shell("Termine") { open(Screen.Termine(FakeIds.RUN_DOCUMENTS)) }

    // ---- 2 · Créer un job ----------------------------------------------------------------------------------------

    @Test fun nouveau1() = shell("Nouveau1") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
    }

    @Test fun dossier() = shell("Dossier") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Dossier(Side.Destination))
    }

    @Test fun nouveau2() = shell("Nouveau2") {
        // La maquette de l'étape 2 montre « En charge uniquement » coupé (le Détail du job, lui, l'affiche activé).
        vm.startDraft(photosDraft().let { it.copy(triggers = it.triggers.copy(chargingOnly = false)) })
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
    }

    @Test fun nouveau3() = shell("Nouveau3") {
        vm.startDraft(photosDraft())
        open(Screen.Nouveau1())
        open(Screen.Nouveau2())
        open(Screen.Nouveau3())
    }

    // ---- 3 · Suivre et configurer --------------------------------------------------------------------------------

    @Test fun historique() = shell("Historique") { selectTab(Tab.History) }

    @Test fun stockages() = shell("Stockages") { selectTab(Tab.Storages) }

    @Test fun ajoutStockage() = shell("AjoutStockage") {
        selectTab(Tab.Storages)
        open(Screen.AjoutStockage(preset = StorageType.SMB, host = "192.168.1.20"))
    }

    @Test fun reglages() {
        // La maquette montre « Thème : Système » ; le qualificatif `notnight` le rend clair comme les autres écrans.
        settings = settings.copy(theme = ThemeMode.System)
        shell("Reglages") { open(Screen.Reglages) }
    }

    // ---- Outils --------------------------------------------------------------------------------------------------

    /** Le job Photos de la maquette, comme s'il était en cours de création. */
    private fun photosDraft(): JobDraft = JobDraft.from(checkNotNull(vm.repository.job(FakeIds.JOB_PHOTOS)))

    /** Un écran de la coquille : onglets et dock, ou pages ouvertes par [navigate] par-dessus. */
    private fun shell(name: String, navigate: com.allsync.nav.Navigator.() -> Unit = {}) {
        vm.nav.navigate()
        shot(name) { MainShell(vm) }
    }

    private fun shot(name: String, settleMs: Long = 2_000, content: @Composable () -> Unit) {
        val activity = rule.activity
        rule.setContent {
            val toaster = remember { Toaster() }
            AllSyncTheme(settings) {
                CompositionLocalProvider(LocalToaster provides toaster) {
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
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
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
