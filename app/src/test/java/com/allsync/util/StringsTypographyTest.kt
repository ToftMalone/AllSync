package com.allsync.util

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Les textes de l'app suivent la typographie du projet : aucune espace ordinaire là où la ligne ne doit pas se couper. */
class StringsTypographyTest {
    private val rules = listOf(
        "espace ordinaire avant « : ; ! ? »" to Regex("""[^\s·] [:;!?](\s|$)"""),
        "espace ordinaire dans « »" to Regex("""« | »"""),
        "espace ordinaire entre un nombre et son unité" to Regex("""(%(\d\$)?[ds]|\d) (min|h|s|%%|Ko|Mo|Go)(?![\p{L}’])"""),
        "apostrophe droite" to Regex("""\p{L}\\?'\p{L}"""),
    )

    @Test
    fun `les textes ont des espaces insecables`() {
        val files = File("src/main/res/values").listFiles { f -> f.name.startsWith("strings") }.orEmpty()
        assertTrue(files.isNotEmpty())
        val faults = files.sorted().flatMap { f ->
            val xml = f.readText().replace(Regex("(?s)<!--.*?-->"), "")
            Regex("""(?s)<(string|item)([^>]*)>(.*?)</\1>""").findAll(xml)
                .filterNot { "translatable=\"false\"" in it.groupValues[2] }
                .flatMap { m -> rules.filter { (_, r) -> r.containsMatchIn(m.groupValues[3]) }.map { "${f.name} : ${it.first} : ${m.groupValues[3]}" } }
                .toList()
        }
        assertEquals(faults.joinToString("\n"), 0, faults.size)
    }
}
