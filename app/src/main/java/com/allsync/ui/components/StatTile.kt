// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.Sym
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
 *
 * [icon] précède le nombre, [detail] suit le libellé (« 6,2 Go »). Avec [onClick], la tuile ouvre quelque chose
 * ([onClickLabel], pour TalkBack) : chevron en face du nombre. Le nombre passe avant eux : jamais coupé (« 100 000 »,
 * grand texte, petit écran).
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
    icon: String? = null,
    detail: String? = null,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
) {
    // Largeur libre à côté du nombre dans une grille de deux colonnes (pas de mesure : [TileGrid] veut des tailles intrinsèques).
    val room = (LocalConfiguration.current.screenWidthDp - 40) / 2 - 32 - value.length * DIGIT_WIDTH * LocalDensity.current.fontScale
    Column(
        modifier
            .heightIn(min = size.height)
            .clip(RoundedCornerShape(24.dp))
            .background(container)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick) else Modifier)
            .padding(size.padding)
            .clearAndSetSemantics { contentDescription = listOfNotNull("$value $label", detail).joinToString(", ") },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (icon != null && room >= 26) Symbol(icon, Modifier.padding(end = 6.dp), size = 20.dp, filled = true, tint = content, description = null)
            Box(Modifier.weight(1f)) { RollingText(value, style = size.valueStyle, color = content) }
            if (onClick != null && room >= 46) Symbol(Sym.ChevronRight, size = 20.dp, tint = content, description = null)
        }
        Text(
            label, Modifier.padding(top = size.labelGap), style = rf(12, 16, 600), color = labelColor,
            // Une tuile d'action dit de quel côté elle agit, à la fin : jamais coupée.
            maxLines = if (icon != null) Int.MAX_VALUE else 2, overflow = TextOverflow.Ellipsis,
        )
        if (detail != null) Text(detail, style = rf(12, 16), color = labelColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Largeur d'un chiffre à 28 sp, séparateurs de milliers compris, arrondie au-dessus (« 20 480 » : 87 dp). */
private const val DIGIT_WIDTH = 15.5f

/** Les données d'une tuile, pour [StatGrid]. */
@Immutable
data class StatTileData(
    val value: String,
    val label: String,
    val container: Color,
    val content: Color,
    val labelColor: Color = content,
    val icon: String? = null,
    val detail: String? = null,
    val onClick: (() -> Unit)? = null,
    val onClickLabel: String? = null,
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
        StatTile(
            tile.value, tile.label, tile.container, tile.content, cellModifier, tile.labelColor, size,
            tile.icon, tile.detail, tile.onClick, tile.onClickLabel,
        )
    }
}
