package com.allsync.ui.components

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.allsync.bench.BenchApplication
import com.allsync.data.AppSettings
import com.allsync.data.model.StorageType
import com.allsync.ui.screens.sync.ListRowFrame
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Le plus grand texte système agrandit barres, lignes et cartes au lieu d'y être coupé ; au réglage normal, rien ne change. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], qualifiers = "fr-rFR-w390dp-h1200dp-notnight-mdpi", application = BenchApplication::class)
class LargeTextTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var fontScale by mutableFloatStateOf(1f)

    private fun height(tag: String): Int = rule.onNodeWithTag(tag).fetchSemanticsNode().size.height

    /** Le texte [text], d'interligne [sp], a toute sa hauteur et n'est coupé par aucun bord. */
    private fun assertWhole(text: String, sp: Int) {
        val node = rule.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        // Au pixel près : l'agrandissement d'Android n'est pas proportionnel.
        val wanted = with(Density(1f, fontScale)) { sp.sp.toPx() } - 1f
        assertTrue("$text : ${node.size.height} px de haut", node.size.height >= wanted)
        assertTrue("$text : ${node.boundsInRoot.height} px visibles", node.boundsInRoot.height >= wanted)
    }

    @Test
    fun `rien n est coupe en grand texte et rien ne bouge en taille normale`() {
        rule.setContent {
            AllSyncTheme(AppSettings(dynamicColor = false)) {
                CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                    Column(Modifier.width(390.dp).verticalScroll(rememberScrollState())) {
                        FloatingActionBar(Modifier.testTag("barre")) {
                            BarCaption("Dossier choisi", "/photos/Pixel", Modifier.weight(1f))
                            BarButton("Choisir", {})
                        }
                        ListRowFrame(
                            Sym.Delete, Color.Red, Color.White, "3 fichiers à supprimer", "Sur le NAS", Modifier.testTag("ligne"),
                        )
                        ListRowFrame(
                            Sym.Delete, Color.Red, Color.White, "1 234 fichiers à supprimer", "Sur Nextcloud", Modifier.testTag("liste"),
                            onClick = {},
                        )
                        EndpointPair(
                            EndpointInfo(StorageType.SMB, "NAS · SMB", "/photos/distant"),
                            EndpointInfo(StorageType.PHONE, "Téléphone", "/DCIM/local"),
                            PairDirection.Send, PairLayout.Vertical, Modifier.testTag("cartes"), onBrowse = {},
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
        fun whole() {
            assertWhole("Dossier choisi", 16)
            assertWhole("/photos/Pixel", 20)
            assertWhole("3 fichiers à supprimer", 20)
            assertWhole("Sur le NAS", 16)
            assertWhole("NAS · SMB", 22)
            assertWhole("/photos/distant", 20)
            assertWhole("/DCIM/local", 20)
        }
        whole()
        assertEquals("ligne de 60 dp", 60, height("ligne"))
        assertEquals("cliquable aussi", 60, height("liste"))
        assertEquals("deux cartes de 132 dp jointes par 4 dp", 268, height("cartes"))
        assertEquals("barre de 64 dp, 24 dp au-dessus du bas, dans son dégradé de 150 dp", 150, height("barre"))

        fontScale = 2f
        rule.waitForIdle()
        whole()
        // Une ligne qui ouvre une liste passe à la ligne au lieu de couper son compte.
        assertWhole("1 234 fichiers à supprimer", 2 * 20)
        // Le nom et le chemin d'une carte ne se touchent pas.
        val name = rule.onNodeWithText("NAS · SMB", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val path = rule.onNodeWithText("/photos/distant", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        assertTrue("${path.top - name.bottom} px entre les deux", path.top - name.bottom >= 12f)
    }
}
