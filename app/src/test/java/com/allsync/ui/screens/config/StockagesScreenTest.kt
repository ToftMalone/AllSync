package com.allsync.ui.screens.config

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import com.allsync.nav.Tab
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StockagesScreenTest : ScreenTest() {
    /** « Modifier NAS » est le nom de l'action : il ne remplace pas ce que dit la carte (nom, état, place). */
    @Test
    fun a_storage_card_is_read_with_its_content() {
        vm.nav.selectTab(Tab.Storages)
        showShell()
        val card = rule.onNode(
            SemanticsMatcher("action « Modifier NAS »") { it.config.getOrNull(SemanticsActions.OnClick)?.label == "Modifier NAS" },
        ).fetchSemanticsNode()
        assertNull(card.config.getOrNull(SemanticsProperties.ContentDescription)?.firstOrNull { "Modifier" in it })
        val text = card.config.getOrNull(SemanticsProperties.Text).orEmpty().joinToString(" ")
        assertTrue(text, "NAS" in text && text.length > "NAS".length)
    }
}
