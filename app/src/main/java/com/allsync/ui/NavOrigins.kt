package com.allsync.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Une carte d'où une page peut s'ouvrir : sa place à l'écran, sa couleur de fond et son arrondi. */
@Immutable
data class NavOrigin(val bounds: Rect, val color: Color, val radius: Dp)

/** Les cartes et lignes visibles d'où une page peut s'ouvrir en transformation de conteneur, par clé. */
class NavOrigins {
    val entries = mutableStateMapOf<Any, NavOrigin>()
}

val LocalNavOrigins = staticCompositionLocalOf { NavOrigins() }

/**
 * Déclare cette carte comme origine possible d'une page : `nav.open(Screen.Job(id), origin = key)` fera grandir la
 * page depuis elle (fond [color], coins [radius] : 28 dp pour une carte, 20 dp pour une ligne), et s'y refermer.
 */
@Composable
fun Modifier.navOrigin(key: Any, color: Color, radius: Dp = 28.dp): Modifier {
    val origins = LocalNavOrigins.current
    return onGloballyPositioned {
        val bounds = it.boundsInRoot()
        // Vide quand la carte est sortie de l'écran en défilant : sa dernière place reste la bonne.
        if (!bounds.isEmpty) origins.entries[key] = NavOrigin(bounds, color, radius)
    }
}
