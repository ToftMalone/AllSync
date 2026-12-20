package com.allsync.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GlobTest {
    private fun filter(include: List<String> = emptyList(), exclude: List<String> = emptyList(), ci: Boolean = false) =
        GlobFilter(include, exclude, ci)

    @Test
    fun `sans filtre tout passe`() {
        val f = filter()
        assertTrue(f.accepts("a/b/c.jpg", false))
        assertTrue(f.shouldDescend("a/b"))
    }

    @Test
    fun `motif sans barre = nom a toute profondeur`() {
        val f = filter(exclude = listOf("*.tmp"))
        assertFalse(f.accepts("x.tmp", false))
        assertFalse(f.accepts("a/b/x.tmp", false))
        assertTrue(f.accepts("a/b/x.tmpl", false))
        assertTrue(f.accepts("a/tmp", false))
    }

    @Test
    fun `motif avec barre ancre a la racine`() {
        val f = filter(exclude = listOf("Photos/2025/**"))
        assertFalse(f.accepts("Photos/2025/a.jpg", false))
        assertFalse(f.accepts("Photos/2025/x/y.jpg", false))
        assertFalse(f.shouldDescend("Photos/2025"))
        assertTrue(f.accepts("Photos/2026/a.jpg", false))
        assertTrue(f.accepts("Autre/Photos/2025/a.jpg", false))
        val g = filter(exclude = listOf("/Notes"))
        assertFalse(g.accepts("Notes", false))
        assertTrue(g.accepts("a/Notes", false))
    }

    @Test
    fun `barre finale = dossier seulement, avec son contenu`() {
        val f = filter(exclude = listOf(".thumbnails/", "cache/"))
        assertFalse(f.shouldDescend(".thumbnails"))
        assertFalse(f.shouldDescend("a/cache"))
        assertFalse(f.accepts("a/cache/x.bin", false))
        assertTrue(f.accepts("cache", false)) // un fichier nommé « cache » passe
    }

    @Test
    fun `etoile double, point d'interrogation et classes`() {
        val f = filter(include = listOf("**/IMG_????.jpg", "doc[0-9].txt", "n[!a]te.md"))
        assertTrue(f.accepts("IMG_0001.jpg", false))
        assertTrue(f.accepts("a/b/IMG_1234.jpg", false))
        assertFalse(f.accepts("a/IMG_12345.jpg", false))
        assertTrue(f.accepts("x/doc7.txt", false))
        assertFalse(f.accepts("docA.txt", false))
        assertTrue(f.accepts("note.md", false))
        assertFalse(f.accepts("nate.md", false))
    }

    @Test
    fun `inclusion vide = tout, sinon au moins une, et l'exclusion gagne`() {
        val f = filter(include = listOf("Photos/**"), exclude = listOf("*.tmp"))
        assertTrue(f.accepts("Photos/a.jpg", false))
        assertFalse(f.accepts("Photos/a.tmp", false))
        assertFalse(f.accepts("Docs/a.pdf", false))
        assertTrue(f.shouldDescend("Photos"))
        assertTrue(f.shouldDescend("Photos/2025"))
        assertFalse(f.shouldDescend("Docs"))
    }

    @Test
    fun `un dossier est parcouru s'il peut contenir une inclusion`() {
        val f = filter(include = listOf("A/B/*.jpg"))
        assertTrue(f.shouldDescend("A"))
        assertTrue(f.shouldDescend("A/B"))
        assertFalse(f.shouldDescend("A/C"))
        assertFalse(f.shouldDescend("A/B/C"))
        assertTrue(f.accepts("A/B/x.jpg", false))
        assertFalse(f.accepts("A/x.jpg", false))
        val dirInclude = filter(include = listOf("Photos/"))
        assertTrue(dirInclude.accepts("Photos/2025/a.jpg", false))
        assertTrue(dirInclude.shouldDescend("Photos/2025"))
        assertFalse(dirInclude.accepts("a.jpg", false))
    }

    @Test
    fun `insensible a la casse si un cote l'est`() {
        assertFalse(filter(exclude = listOf("*.TMP"), ci = true).accepts("a/x.tmp", false))
        assertTrue(filter(exclude = listOf("*.TMP"), ci = false).accepts("a/x.tmp", false))
    }

    @Test
    fun `elements internes toujours exclus`() {
        assertTrue(GlobFilter.isInternal(".allsync", true))
        assertFalse(GlobFilter.isInternal(".allsync", false))
        assertTrue(GlobFilter.isInternal(".a.jpg.allsync-part", false))
        assertTrue(GlobFilter.isInternal(".allsync-swap-1234-a.jpg", false))
        assertFalse(GlobFilter.isInternal(".nomedia", false))
        assertTrue(GlobFilter.isInsideInternal(".allsync/versions/a.jpg"))
        assertTrue(GlobFilter.isInsideInternal("x/.allsync/versions/a.jpg"))
        assertFalse(GlobFilter.isInsideInternal("x/allsync/a.jpg"))
    }

    @Test
    fun `lignes vides et commentaires ignores, caracteres speciaux echappes`() {
        val f = filter(exclude = listOf("", "  ", "# commentaire", "a+b (1).txt"))
        assertFalse(f.accepts("a+b (1).txt", false))
        assertTrue(f.accepts("aab (1).txt", false))
        assertEquals(false, f.isEmpty)
    }
}
