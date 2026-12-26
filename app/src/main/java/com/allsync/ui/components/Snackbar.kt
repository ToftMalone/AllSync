// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.theme.LocalReduceMotion
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import kotlinx.coroutines.delay

/** Le message court affiché en bas de l'écran (ART `Toaster`) : un seul à la fois, le dernier remplace le précédent. */
class Toaster {
    var message by mutableStateOf<String?>(null)
        private set
    var serial by mutableIntStateOf(0)
        private set

    fun show(text: String) {
        message = text
        serial++
    }

    /** Retire le message [forSerial], s'il est toujours celui affiché. */
    fun dismiss(forSerial: Int) {
        if (serial == forSerial) message = null
    }
}

/** Le temps de lire [text] : 2,4 s (ART) jusqu'à 40 caractères, puis 60 ms par caractère (résultat d'un import). */
internal fun readingTimeMs(text: String): Long = maxOf(2_400L, 60L * text.length)

/** Le [Toaster] de l'app, fourni par la coquille. */
val LocalToaster = staticCompositionLocalOf { Toaster() }

/**
 * Le message court (ART AntApp `Snackbar`) : `inverseSurface`, rayon 8, au moins 48 dp, texte 14/20 et « OK » 14/600
 * `inversePrimary`. Il monte de 20 dp en fondu (`Motion.standard()`), reste 2,4 s (plus quand il est long,
 * [readingTimeMs], ou selon le « Délai pour agir » d'Android), part en 200 ms ; un toucher le ferme. [bottom] est sa distance à la barre de navigation : au-dessus du dock (108 dp) ou d'une barre d'actions.
 */
@Composable
fun Snackbar(toaster: Toaster, modifier: Modifier = Modifier, bottom: Dp = 108.dp) {
    val msg = toaster.message
    val serial = toaster.serial
    val reduce = LocalReduceMotion.current
    val accessibility = LocalAccessibilityManager.current
    val y = remember { Animatable(1f) }
    var text by remember { mutableStateOf("") }
    LaunchedEffect(serial, msg) {
        if (msg != null) {
            text = msg
            if (reduce) y.snapTo(0f) else y.animateTo(0f, Motion.standard())
            val reading = readingTimeMs(msg)
            delay(accessibility?.calculateRecommendedTimeoutMillis(reading, containsText = true, containsControls = true) ?: reading)
            toaster.dismiss(serial)
        } else {
            if (reduce) y.snapTo(1f) else y.animateTo(1f, tween(200, easing = Motion.Emphasized))
        }
    }
    if (y.value >= 1f && msg == null) return
    Row(
        modifier
            .windowInsetsPadding(WindowInsets.navigationBars.union(SideInsets))
            .padding(start = 16.dp, end = 16.dp, bottom = bottom)
            .fillMaxWidth()
            .graphicsLayer {
                translationY = y.value * 20.dp.toPx()
                alpha = 1f - y.value
            }
            .clip(RoundedCornerShape(8.dp))
            .background(cs.inverseSurface)
            .clickable(enabled = msg != null) { toaster.dismiss(serial) }
            .semantics { liveRegion = LiveRegionMode.Polite }
            .heightIn(min = 48.dp)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, Modifier.weight(1f), style = rf(14, 20), color = cs.inverseOnSurface)
        Text(
            stringResource(R.string.chrome_snackbar_ok), Modifier.padding(start = 12.dp),
            style = rf(14, 20, 600), color = cs.inversePrimary,
        )
    }
}
