package com.allsync.ui

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.core.view.WindowCompat
import com.allsync.AllSyncApplication
import com.allsync.MainViewModel
import com.allsync.bench.BenchApplication
import com.allsync.data.ThemeMode
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** L'heure et la batterie restent lisibles quand le thème de l'app n'est pas celui du téléphone. */
@RunWith(RobolectricTestRunner::class)
class SystemBarsTest {
    /** Comme [ScreenTest] : les erreurs laissées par un autre test ne sont pas pour celui-ci. */
    @get:Rule(order = 0)
    val leftovers = object : ExternalResource() {
        override fun before() {
            runCatching { runTest {} }
        }
    }

    @get:Rule(order = 1)
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun darkIcons(): Pair<Boolean, Boolean> = rule.runOnUiThread {
        val window = rule.activity.window
        WindowCompat.getInsetsController(window, window.decorView).run { isAppearanceLightStatusBars to isAppearanceLightNavigationBars }
    }

    private fun check(phoneDark: Boolean) {
        val app = rule.activity.application as AllSyncApplication
        fun pick(theme: ThemeMode) = runBlocking { app.settings.setTheme(theme) }
        pick(ThemeMode.System)
        val vm = MainViewModel(app)
        rule.runOnUiThread { rule.activity.edgeToEdge(vm) }
        rule.setContent { AllSyncApp(vm) }
        fun icons(theme: ThemeMode): Pair<Boolean, Boolean> {
            pick(theme)
            rule.waitUntil(5_000) {
                shadowOf(Looper.getMainLooper()).idle()
                vm.settings.value?.theme == theme
            }
            rule.waitForIdle()
            return darkIcons()
        }
        assertEquals("Système suit le téléphone", !phoneDark to !phoneDark, icons(ThemeMode.System))
        assertEquals("Sombre : icônes claires", false to false, icons(ThemeMode.Dark))
        assertEquals("Clair : icônes sombres", true to true, icons(ThemeMode.Light))
    }

    @Test
    @Config(sdk = [36], qualifiers = "fr-rFR-notnight", application = BenchApplication::class)
    fun `telephone clair`() = check(phoneDark = false)

    @Test
    @Config(sdk = [36], qualifiers = "fr-rFR-night", application = BenchApplication::class)
    fun `telephone sombre`() = check(phoneDark = true)
}
