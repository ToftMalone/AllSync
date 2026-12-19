// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/** Les deux tailles de tuile des maquettes. */
enum class StatTileSize(
    internal val height: Dp,
    internal val padding: PaddingValues,
    internal val labelGap: Dp,
) {
    /** Analyse : hauteur 76, chiffre 28/32. */
    Large(76.dp, PaddingValues(horizontal = 16.dp, vertical = 12.dp), 2.dp),

    /** Synchro terminée : hauteur 84, chiffre 26/30. */
    Medium(84.dp, PaddingValues(horizontal = 16.dp, vertical = 14.dp), 4.dp),
    ;

    internal val valueStyle: TextStyle
        get() = when (this) {
            // Chiffres proportionnels comme les maquettes (« 128 » plus serré qu'en chiffres tabulaires).
            Large -> gs(28, 32, 500)
            Medium -> gs(26, 30, 500)
        }
}

/**
 * Une tuile de chiffre (Analyse, Synchro terminée) : grand nombre qui roule quand il change, libellé dessous.
 * Tuile neutre : `container = cs.surfaceContainerHigh, content = cs.onSurface, labelColor = cs.onSurfaceVariant`.
 */
@Composable
fun StatTile(
    value: String,
    label: String,
    container: Color,
    content: Color,
    modifier: Modifier = Modifier,
    labelColor: Color = content,
    size: StatTileSize = StatTileSize.Large,
) {
    Column(
        modifier
            .heightIn(min = size.height)
            .clip(RoundedCornerShape(24.dp))
            .background(container)
            .padding(size.padding)
            .clearAndSetSemantics { contentDescription = "$value $label" },
    ) {
        RollingText(value, style = size.valueStyle, color = content)
        Text(
            label, Modifier.padding(top = size.labelGap), style = rf(12, 16, 600), color = labelColor,
            maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Les données d'une tuile, pour [StatGrid]. */
@Immutable
data class StatTileData(
    val value: String,
    val label: String,
    val container: Color,
    val content: Color,
    val labelColor: Color = content,
)

/** Grille 2 × 2 de tuiles espacées de 8 dp, de même hauteur dans une rangée ([TileGrid]). */
@Composable
fun StatGrid(
    tiles: List<StatTileData>,
    modifier: Modifier = Modifier,
    size: StatTileSize = StatTileSize.Large,
    gap: Dp = 8.dp,
) {
    TileGrid(tiles, modifier, gap) { tile, _, cellModifier ->
        StatTile(tile.value, tile.label, tile.container, tile.content, cellModifier, tile.labelColor, size)
    }
}
