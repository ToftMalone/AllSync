package com.allsync.ui.screens.config

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChangelogSectionsTest {
    @Test
    fun sections_bullets_and_nested_points_are_cut_at_their_headings() {
        val notes = """
            Intro de la version.

            ### ✨ Nouveautés
            - 🚀 Envoi plus rapide
              - 🔐 Toujours chiffré
            - 📶 Wi-Fi éveillé

            ### 🐛 Résolutions de bugs
            - 🗂️ Dossier recréé
              qui avait disparu
        """.trimIndent()
        val s = changelogSections(notes)
        assertEquals(listOf(null, "✨ Nouveautés", "🐛 Résolutions de bugs"), s.map { it.title })
        assertEquals(listOf(ChangelogItem("Intro de la version.")), s[0].items)
        assertEquals(
            listOf(ChangelogItem("🚀 Envoi plus rapide"), ChangelogItem("🔐 Toujours chiffré", sub = true), ChangelogItem("📶 Wi-Fi éveillé")),
            s[1].items,
        )
        assertEquals(listOf(ChangelogItem("🗂️ Dossier recréé qui avait disparu")), s[2].items)
    }

    @Test
    fun empty_notes_give_no_section_and_markdown_marks_are_removed() {
        assertTrue(changelogSections("").isEmpty())
        assertTrue(changelogSections("### Titre seul").isEmpty())
        assertEquals("Gras et code", changelogSections("- **Gras** et `code`").single().items.single().text)
    }

    /** Les notes de chaque release du dépôt s'affichent dans la fenêtre : au moins une partie, dans l'ordre voulu. */
    @Test
    fun every_release_note_of_the_repository_reads_in_the_expected_section_order() {
        val dir = File("../.github/release-notes")
        val files = dir.listFiles { f -> f.extension == "md" }.orEmpty()
        assertFalse("aucune note de version trouvée dans ${dir.absolutePath}", files.isEmpty())
        val order = listOf("✨ Nouveautés", "🐛 Résolutions de bugs", "🧰 Autres")
        for (f in files) {
            val titles = changelogSections(f.readText()).mapNotNull { it.title }
            assertTrue("${f.name} : aucune section", titles.isNotEmpty())
            assertEquals("${f.name} : sections dans le désordre", titles.sortedBy { order.indexOf(it) }, titles)
            assertTrue("${f.name} : titre inconnu $titles", titles.all { it in order })
        }
    }
}
