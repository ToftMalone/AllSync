package com.allsync.util

import java.text.NumberFormat
import java.util.Locale

/** Espace fine insécable : séparateur de milliers (« 4 010 ») et espace avant « ! ? : ». */
const val NNBSP = '\u202F'

/** Espace insécable (« 62 % », « 4,2 Mo »). */
const val NBSP = '\u00A0'

private val Fr = Locale.FRANCE

/** Nombre entier à la française : « 4 010 », « 1 248 ». */
fun formatCount(n: Long): String = NumberFormat.getIntegerInstance(Fr).format(n).replace('\u00A0', NNBSP)

fun formatCount(n: Int): String = formatCount(n.toLong())

/**
 * Taille en unités décimales françaises, une décimale sous [oneDecimalBelow] (10 par défaut) : « 0 o », « 248 Ko »,
 * « 4,2 Mo », « 312 Mo », « 3,4 Go », « 2,1 To ». Les débits en gardent une jusqu'à 100 (« 12,4 Mo/s »).
 */
fun formatBytes(bytes: Long, oneDecimalBelow: Double = 10.0): String {
    val units = listOf("o", "Ko", "Mo", "Go", "To")
    var value = bytes.toDouble().coerceAtLeast(0.0)
    var unit = 0
    while (value >= 1000 && unit < units.lastIndex) {
        value /= 1000
        unit++
    }
    val nf = NumberFormat.getNumberInstance(Fr).apply {
        maximumFractionDigits = if (unit > 0 && value < oneDecimalBelow) 1 else 0
        minimumFractionDigits = 0
    }
    return nf.format(value).replace('\u00A0', NNBSP) + NBSP + units[unit]
}
