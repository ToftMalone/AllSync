package com.allsync.ui.components

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AccessibilityManager
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.allsync.bench.BenchApplication
import com.allsync.data.AppSettings
import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileVersion
import com.allsync.ui.theme.AllSyncTheme
import java.time.LocalDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Champs, message court, en-tête d'onglet et dates d'un conflit. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "fr-rFR-w360dp-h800dp-notnight-mdpi", application = BenchApplication::class)
class SharedComponentsTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun `un champ annonce sa valeur et son libelle`() {
        rule.setContent {
            AllSyncTheme(AppSettings(dynamicColor = false)) {
                Column(Modifier.width(300.dp)) {
                    FilledField("192.168.1.20", {}, Modifier.testTag("rempli"), label = "Adresse")
                    FilledField("", {}, Modifier.testTag("vide"), label = "Utilisateur")
                }
            }
        }
        listOf(Triple("rempli", "Adresse", "192.168.1.20"), Triple("vide", "Utilisateur", "")).forEach { (tag, label, value) ->
            val node = rule.onNode(hasSetTextAction() and hasText(label)).fetchSemanticsNode()
            assertEquals(tag, node.config[SemanticsProperties.TestTag])
            assertEquals(value, node.config[SemanticsProperties.EditableText].text)
            assertNull("le libellé cacherait la valeur", node.config.getOrNull(SemanticsProperties.ContentDescription))
            // Ce que reçoit vraiment le lecteur d'écran.
            val info = (node.root as ViewRootForTest).view.accessibilityNodeProvider.createAccessibilityNodeInfo(node.id)!!
            assertNull(info.contentDescription)
            assertEquals(value, info.text?.toString().orEmpty())
            // Libellé de 20 dp, 4 dp, champ de 52 dp : comme avant.
            assertEquals(76, node.size.height)
        }
    }

    @Test
    fun `un message long reste le temps d etre lu`() {
        assertEquals(2_400L, readingTimeMs("Journal exporté"))
        assertEquals(7_200L, readingTimeMs("x".repeat(120)))

        val toaster = Toaster()
        var asked = 0L
        // « Délai pour agir » d'Android : ici, le double.
        val slower = object : AccessibilityManager {
            override fun calculateRecommendedTimeoutMillis(
                originalTimeoutMillis: Long, containsIcons: Boolean, containsText: Boolean, containsControls: Boolean,
            ): Long {
                asked = originalTimeoutMillis
                return originalTimeoutMillis * 2
            }
        }
        rule.mainClock.autoAdvance = false
        rule.setContent {
            AllSyncTheme(AppSettings(dynamicColor = false)) {
                CompositionLocalProvider(LocalAccessibilityManager provides slower) { Snackbar(toaster) }
            }
        }
        fun pass(ms: Long) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.mainClock.advanceTimeBy(ms)
            rule.waitForIdle()
        }
        rule.runOnUiThread { toaster.show("x".repeat(100)) }
        pass(11_000)
        assertEquals(6_000L, asked)
        assertEquals("encore affiché", "x".repeat(100), toaster.message)
        pass(4_000)
        assertNull(toaster.message)
    }

    @Test
    fun `le sous-titre d un onglet n est jamais coupe`() {
        val long = "Une phrase d’accueil assez longue pour prendre plus de deux lignes quand le texte est agrandi, avec sa chute à la fin."
        rule.setContent {
            AllSyncTheme(AppSettings(dynamicColor = false)) {
                CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) { PageHeader.Tab("AllSync", subtitle = long) }
            }
        }
        val results = mutableListOf<TextLayoutResult>()
        rule.onNodeWithText(long).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        val layout = results.single()
        assertTrue("${layout.lineCount} lignes", layout.lineCount > 2)
        assertFalse(layout.hasVisualOverflow)
        assertFalse(layout.isLineEllipsized(layout.lineCount - 1))
    }

    @Test
    fun `les dates d un conflit ont leur annee des que l une n est pas de cette annee`() {
        val now = LocalDateTime.of(2026, 12, 19, 9, 0)
        fun dates(local: LocalDateTime?, remote: LocalDateTime?): List<String> {
            val c = Conflict(
                1, "a.txt", ConflictReason.ModifiedBothSides, local?.let { FileVersion(it, 1) }, remote?.let { FileVersion(it, 1) },
            )
            return listOfNotNull(local, remote).map { it.format(versionDateFormat(c, now)) }
        }
        val old = LocalDateTime.of(2023, 4, 3, 10, 0)
        val recent = LocalDateTime.of(2026, 3, 12, 14, 2)
        assertEquals(listOf("12 mars, 14:02", "12 mars, 14:02"), dates(recent, recent))
        assertEquals(listOf("3 avr. 2023, 10:00", "12 mars 2026, 14:02"), dates(old, recent))
        assertEquals(listOf("3 avr. 2023, 10:00"), dates(null, old))
        assertEquals(listOf("12 mars, 14:02"), dates(recent, null))
    }
}
