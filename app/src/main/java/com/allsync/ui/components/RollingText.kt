// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import com.allsync.ui.theme.Motion

/**
 * Un grand nombre qui roule : chaque caractère qui change sort en glissant et le nouveau entre, vers le haut quand la
 * valeur monte, vers le bas quand elle descend (comme un compteur kilométrique). Les caractères sont appariés depuis la
 * droite : les unités restent en place et un nouveau chiffre de tête apparaît simplement.
 */
@Composable
fun RollingText(text: String, modifier: Modifier = Modifier, style: TextStyle = LocalTextStyle.current, color: Color = Color.Unspecified) {
    val last = remember { arrayOf(text) }
    val up = remember(text) { (number(text) ?: 0.0) >= (number(last[0]) ?: 0.0) }
    last[0] = text
    // Comme une ligne CSS : la ligne fait exactement l'interligne du style (« 128 » en 28/32 tient dans 32 dp, centré),
    // alors que Compose garde la hauteur de la police quand l'interligne est plus petit (36 dp pour Google Sans Flex).
    val lineHeight = style.lineHeight
    val lineBox = if (lineHeight.isSp) {
        val dp = with(LocalDensity.current) { lineHeight.toDp() }
        Modifier.height(dp).wrapContentHeight(unbounded = true)
    } else {
        Modifier
    }
    Row(modifier.then(lineBox).clearAndSetSemantics { contentDescription = text }) {
        val n = text.length
        for (i in 0 until n) {
            key(n - i) {
                AnimatedContent(
                    text[i],
                    transitionSpec = {
                        val d = if (up) 1 else -1
                        (slideInVertically(tween(320, easing = Motion.Emphasized)) { h -> d * h } + fadeIn(tween(220))) togetherWith
                            (slideOutVertically(tween(320, easing = Motion.Emphasized)) { h -> -d * h } + fadeOut(tween(160))) using SizeTransform(clip = true)
                    },
                    label = "roll",
                ) { ch -> Text(ch.toString(), style = style, color = color, maxLines = 1) }
            }
        }
    }
}

/** Le nombre que montre un texte (« -61 », « 15,4 », « 2 351 »), pour savoir dans quel sens il a bougé. */
private fun number(s: String): Double? = s.filter { it.isDigit() || it == ',' || it == '.' || it == '-' || it == '−' }
    .replace(',', '.').replace('−', '-').toDoubleOrNull()
