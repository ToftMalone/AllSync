// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.allsync.R

private val Weights = listOf(300, 400, 500, 600, 700, 800)

@OptIn(ExperimentalTextApi::class)
private fun variableFamily(res: Int) = FontFamily(
    Weights.map { w ->
        Font(res, weight = FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
    },
)

/** Google Sans Flex : titres d’écran, grands chiffres. */
val GoogleSansFlex = variableFamily(R.font.google_sans_flex)

/** Roboto Flex : tout le reste (titres de liste, corps, libellés). */
val RobotoFlex = variableFamily(R.font.roboto_flex)

@OptIn(ExperimentalTextApi::class)
val SymbolsOutlined = FontFamily(
    Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 0f))),
)

@OptIn(ExperimentalTextApi::class)
val SymbolsFilled = FontFamily(
    Font(R.font.material_symbols_rounded, variationSettings = FontVariation.Settings(FontVariation.Setting("FILL", 1f))),
)

/**
 * Interligne à la manière du CSS des maquettes : la ligne garde toute sa hauteur (pas de rognage de la première et de
 * la dernière ligne, que Compose fait par défaut) et le texte est centré dedans.
 */
private val CssLineHeight = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

private fun lsPx(px: Float, size: Float): TextUnit = (px / size).em

/** Style Google Sans Flex ; tailles en sp = px de la maquette, [tracking] en px de la maquette. */
fun gs(size: Int, line: Int = size, weight: Int = 500, tracking: Float = 0f, tnum: Boolean = false) = TextStyle(
    fontFamily = GoogleSansFlex,
    fontSize = size.sp,
    lineHeight = line.sp,
    fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()),
    fontFeatureSettings = if (tnum) "tnum" else null,
    lineHeightStyle = CssLineHeight,
)

/** Style Roboto Flex ; interligne par défaut 1,4 × la taille. */
fun rf(size: Number, line: Number = size.toFloat() * 1.4f, weight: Int = 400, tracking: Float = 0f, tnum: Boolean = false) = TextStyle(
    fontFamily = RobotoFlex,
    fontSize = size.toFloat().sp,
    lineHeight = line.toFloat().sp,
    fontWeight = FontWeight(weight),
    letterSpacing = lsPx(tracking, size.toFloat()),
    fontFeatureSettings = if (tnum) "tnum" else null,
    lineHeightStyle = CssLineHeight,
)

val AllSyncTypography = Typography(
    displayLarge = gs(57, 64, 400),
    displayMedium = gs(45, 52, 400),
    displaySmall = gs(36, 44, 400),
    headlineLarge = gs(32, 40, 500),
    headlineMedium = gs(28, 36, 500),
    headlineSmall = gs(24, 32, 500),
    titleLarge = gs(22, 28, 500),
    titleMedium = rf(16, 24, 600),
    titleSmall = rf(14, 20, 600),
    bodyLarge = rf(16, 24, 400),
    bodyMedium = rf(14, 20, 400),
    bodySmall = rf(12, 16, 400),
    labelLarge = rf(14, 20, 600),
    labelMedium = rf(12, 16, 600),
    labelSmall = rf(11, 16, 500),
)
