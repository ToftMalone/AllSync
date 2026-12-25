package com.allsync.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.allsync.MainViewModel
import com.allsync.bench.BenchApplication
import com.allsync.data.AppSettings
import com.allsync.data.ThemeMode
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeScenario
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.ui.screens.dashboard.Greetings
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.cs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** La coquille : ce que retrouve l'utilisateur en refermant une page, et comment elle s'ouvre et se referme. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "fr-rFR-w390dp-h500dp-notnight-mdpi", application = BenchApplication::class)
class MainShellTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var vm: MainViewModel

    @Before
    fun setUp() {
        // Le tableau de bord avec des alertes ; choisi avant le premier accès au dépôt.
        BenchApplication.scenario = FakeScenario.Attention
        Greetings.draw = 0
        vm = MainViewModel(rule.activity.application)
        rule.mainClock.autoAdvance = false
    }

    @Composable
    private fun Shell(vm: MainViewModel) = AllSyncTheme(AppSettings(theme = ThemeMode.Light, dynamicColor = false, onboardingDone = true)) {
        Box(Modifier.fillMaxSize().background(cs.surface)) { MainShell(vm) }
    }

    /** Laisse passer [ms] d'animation. */
    private fun pass(ms: Long = 2_000) {
        shadowOf(Looper.getMainLooper()).idle()
        rule.mainClock.advanceTimeBy(ms)
        rule.waitForIdle()
    }

    private fun nav(step: com.allsync.nav.Navigator.() -> Unit) {
        rule.runOnUiThread { vm.nav.step() }
        pass()
    }

    @Test
    fun `l historique garde son filtre et sa place sous une page ouverte`() {
        rule.setContent { Shell(vm) }
        nav { selectTab(Tab.History) }
        rule.onNodeWithText("Erreurs").performClick()
        pass()
        rule.onNodeWithText("Erreurs").assertIsSelected()
        nav { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        rule.onNodeWithText("Erreurs").assertDoesNotExist()
        nav { back() }
        rule.onNodeWithText("Erreurs").assertIsSelected()
        // Un autre onglet non plus.
        nav { selectTab(Tab.Jobs) }
        nav { selectTab(Tab.History) }
        rule.onNodeWithText("Erreurs").assertIsSelected()

        rule.onNodeWithText("Tous").performClick()
        pass()
        rule.onNode(hasScrollToIndexAction()).performScrollToIndex(3)
        pass()
        val place = scrolled()
        assertTrue("la liste a défilé", place > 0f)
        nav { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        nav { back() }
        assertEquals(place, scrolled())
    }

    /** Le défilement de la liste de l'Historique. */
    private fun scrolled(): Float =
        rule.onNode(hasScrollToIndexAction()).fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()

    @Test
    fun `la feuille des alertes ne se rouvre pas au retour d une page`() {
        rule.setContent { Shell(vm) }
        pass()
        rule.onNodeWithText("Voir").performSemanticsAction(SemanticsActions.OnClick)
        pass()
        rule.onNodeWithText("À vérifier").assertExists()
        // Une notification touchée ouvre une page alors que la feuille est là.
        nav { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        rule.onNodeWithText("À vérifier").assertDoesNotExist()
        nav { back() }
        rule.onNodeWithText("Voir").assertExists()
        rule.onNodeWithText("À vérifier").assertDoesNotExist()
    }

    @Test
    fun `apres la mort du processus, la premiere page s ouvre avec son animation`() {
        val restoration = StateRestorationTester(rule)
        restoration.setContent { Shell(vm) }
        nav { open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        // L'app est tuée page ouverte : l'état d'Android revient, la navigation (ViewModel) repart de l'Accueil.
        vm = MainViewModel(rule.activity.application)
        rule.mainClock.autoAdvance = true
        restoration.emulateSavedInstanceStateRestore()
        rule.mainClock.autoAdvance = false
        pass()
        rule.onNodeWithText("Voir").assertExists()
        rule.runOnUiThread { vm.nav.open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        pass(100)
        rule.onNodeWithText("Voir").assertExists() // l'Accueil se voit encore sous la page qui grandit
        pass()
        rule.onNodeWithText("Voir").assertDoesNotExist()
    }

    /** La moitié haute de l'écran est vide : une seule couleur. */
    private fun blank(): Boolean {
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val first = bitmap.getPixel(2, 2)
        for (y in 2 until bitmap.height / 2 step 2) for (x in 2 until bitmap.width - 2 step 2) {
            if (bitmap.getPixel(x, y) != first) return false
        }
        return true
    }

    @Test
    fun `une page ouverte sans carte ne passe pas par un ecran vide`() {
        rule.setContent { Shell(vm) }
        pass()
        // Une alerte ou une notification touchée : aucune carte d'où grandir.
        rule.runOnUiThread { vm.nav.open(Screen.Job(FakeIds.JOB_PHOTOS)) }
        pass(80)
        assertFalse("ouverture", blank())
        pass()
        rule.runOnUiThread { vm.nav.back() }
        pass(300)
        assertFalse("fermeture", blank())
    }

    @Test
    fun `une page ouverte depuis sa carte s y referme`() {
        rule.setContent { Shell(vm) }
        nav { selectTab(Tab.Jobs) }
        rule.onNodeWithText("Photos").performClick()
        pass()
        rule.runOnUiThread { vm.nav.back() }
        pass(360)
        // La page n'est plus qu'un morceau de l'écran : le titre de l'onglet se lit sans voile au-dessus d'elle.
        val shrinking = rule.onRoot().captureToImage().asAndroidBitmap()
        pass()
        val tabs = rule.onRoot().captureToImage().asAndroidBitmap()
        val title = rule.onNode(hasText("Jobs") and SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)).fetchSemanticsNode().boundsInRoot
        for (y in title.top.toInt() until title.bottom.toInt()) for (x in title.left.toInt() until title.right.toInt()) {
            assertEquals(tabs.getPixel(x, y), shrinking.getPixel(x, y))
        }
    }

    @Test
    @Config(qualifiers = "fr-rFR-w844dp-h390dp-land-notnight-mdpi")
    fun `en paysage, la barre a 3 boutons et l encoche ne recouvrent rien`() {
        rule.setContent { Shell(vm) }
        rule.runOnUiThread {
            val window = rule.activity.window
            WindowCompat.setDecorFitsSystemWindows(window, false)
            ViewCompat.dispatchApplyWindowInsets(
                window.decorView,
                WindowInsetsCompat.Builder()
                    .setInsets(WindowInsetsCompat.Type.navigationBars(), Insets.of(0, 0, 48, 0))
                    .setInsets(WindowInsetsCompat.Type.displayCutout(), Insets.of(40, 0, 0, 0))
                    .build(),
            )
        }
        pass()
        fun bounds(matcher: SemanticsMatcher) = rule.onAllNodes(matcher).fetchSemanticsNodes().map { it.boundsInRoot }.filterNot { it.isEmpty }
        fun check(name: String) {
            val touchable = bounds(hasClickAction())
            assertTrue(name, touchable.isNotEmpty())
            touchable.forEach {
                assertTrue("$name, encoche : $it", it.left >= 40f)
                assertTrue("$name, barre : $it", it.right <= 844f - 48f)
            }
        }
        check("Accueil")
        listOf(Tab.Jobs, Tab.History, Tab.Storages).forEach { tab ->
            nav { selectTab(tab) }
            check(tab.name)
        }
        listOf(Screen.Job(FakeIds.JOB_PHOTOS), Screen.Reglages, Screen.Nouveau1()).forEach { page ->
            nav { open(page) }
            check(page.toString())
        }
    }
}
