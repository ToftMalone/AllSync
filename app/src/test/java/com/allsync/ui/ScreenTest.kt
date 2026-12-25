package com.allsync.ui

import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import com.allsync.MainViewModel
import com.allsync.bench.BenchApplication
import com.allsync.bench.benchClock
import com.allsync.data.AllSyncRepository
import com.allsync.data.AppSettings
import com.allsync.data.fake.FakeRepository
import com.allsync.data.fake.FakeScenario
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.Toaster
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.util.AppClock
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration
import java.time.LocalDateTime

/**
 * Base des tests d'écran : l'app avec les données fictives ([scenario]), sans animations, dans la coquille
 * ([showShell]) ou non ([show]). L'horloge de Compose est avancée à la main par [pass] : un champ qui a le focus ne
 * laisse jamais l'écran au repos.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "fr-rFR-w390dp-h844dp-notnight-mdpi", application = BenchApplication::class)
abstract class ScreenTest(private val scenario: FakeScenario = FakeScenario.Step1) {
    /**
     * Les tests du vrai dépôt ferment la base alors que ses flux tournent encore : ces erreurs-là attendent dans
     * kotlinx-coroutines-test, qui les reprocherait au premier test d'écran venu. On les vide avant de commencer.
     */
    @get:Rule(order = 0)
    val leftovers = object : ExternalResource() {
        override fun before() {
            runCatching { runTest {} }
        }
    }

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<ComponentActivity>()

    protected var settings = AppSettings(dynamicColor = false, onboardingDone = true)
    protected val toaster = Toaster()
    protected lateinit var vm: MainViewModel
    protected val repo: FakeRepository get() = (rule.activity.application as BenchApplication).fake

    /** Le dépôt donné à l'app : le fictif, ou une partie remplacée par le test. */
    protected open fun repository(fake: FakeRepository): AllSyncRepository = fake

    @Before
    fun setUpScreen() {
        rule.mainClock.autoAdvance = false
        benchClock = LocalDateTime.of(2026, 12, 19, 21, 30)
        AppClock.now = { benchClock }
        BenchApplication.scenario = scenario
        BenchApplication.wrap = ::repository
        Settings.Global.putFloat(rule.activity.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 0f)
        vm = MainViewModel(rule.activity.application)
    }

    @After
    fun restoreClock() {
        AppClock.now = LocalDateTime::now
    }

    protected fun showShell() = show { MainShell(vm) }

    protected fun show(content: @Composable () -> Unit) {
        rule.setContent {
            AllSyncTheme(settings) {
                CompositionLocalProvider(LocalToaster provides remember { toaster }) { content() }
            }
        }
        pass(1_000)
    }

    /** Laisse passer [ms], pour les délais des coroutines comme pour l'horloge de Compose. */
    protected fun pass(ms: Long = 500) {
        var left = ms
        while (left > 0) {
            val step = minOf(left, 50)
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(step))
            // Compose l'envoie par un message du fil principal, que la fin d'un test précédent peut avoir jeté.
            Snapshot.sendApplyNotifications()
            rule.mainClock.advanceTimeBy(step)
            left -= step
        }
    }
}
