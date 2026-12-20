// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

// ———————————————————————————————————————— Boutons ————————————————————————————————————————

/**
 * Bouton rond d'icône (ART `IconCircleButton`). Par défaut le bouton tonal des en-têtes : 48 dp,
 * `surfaceContainerHigh`, icône 24 `onSurface`. Pour les actions transparentes, voir [IconActionButton].
 */
@Composable
fun IconCircleButton(
    icon: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    bg: Color = cs.surfaceContainerHigh,
    tint: Color = cs.onSurface,
    size: Dp = 48.dp,
    iconSize: Dp = 24.dp,
    filled: Boolean = false,
    enabled: Boolean = true,
    label: String? = symbolLabel(icon),
) {
    Box(
        modifier.size(size).clip(CircleShape).background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Symbol(
            icon, size = iconSize, filled = filled, description = label,
            tint = if (enabled) tint else cs.onSurface.copy(alpha = 0.38f),
        )
    }
}

/** Bouton d'action transparent des en-têtes et des barres (`edit`, `more_vert`, `home`, `tune`, `schedule`). */
@Composable
fun IconActionButton(
    icon: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    label: String? = symbolLabel(icon),
) = IconCircleButton(
    icon, onClick, modifier, bg = Color.Transparent, tint = cs.onSurfaceVariant, enabled = enabled, label = label,
)

/** Les trois habits d'un [PillButton]. */
enum class PillStyle {
    /** Plein `primary` / `onPrimary`. */
    Filled,

    /** Tonal `primaryContainer` / `onPrimaryContainer`. */
    Tonal,

    /** Bord 1 dp `outline`, texte `onSurface`. */
    Outlined,
}

/**
 * Bouton pilule (ART `PillButton`) : 56 dp de haut, rayon 28, texte 15/600, icône 20 à 8 dp du texte. [cta] passe le
 * texte en 16/600 (bouton principal du premier lancement). L'icône se met avant le texte, ou après avec [iconAfter]
 * (« Suivant → »). Le passage actif ↔ inactif se fait en fondu.
 */
@Composable
fun PillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    style: PillStyle = PillStyle.Filled,
    icon: String? = null,
    iconAfter: Boolean = false,
    height: Dp = 56.dp,
    cta: Boolean = false,
    enabled: Boolean = true,
) {
    val shape = RoundedCornerShape(height / 2)
    val (bgOn, fgOn) = when (style) {
        PillStyle.Filled -> cs.primary to cs.onPrimary
        PillStyle.Tonal -> cs.primaryContainer to cs.onPrimaryContainer
        PillStyle.Outlined -> Color.Transparent to cs.onSurface
    }
    val spec = tween<Color>(200, easing = Motion.Emphasized)
    val bg by animateColorAsState(
        when {
            style == PillStyle.Outlined -> Color.Transparent
            enabled -> bgOn
            else -> cs.onSurface.copy(alpha = 0.12f)
        },
        spec, label = "pillBg",
    )
    val fg by animateColorAsState(if (enabled) fgOn else cs.onSurface.copy(alpha = 0.38f), spec, label = "pillFg")
    // Comme ART : l'icône est pleine sur un bouton plein ou tonal, au trait sur un bouton au trait.
    val iconFilled = style != PillStyle.Outlined
    val border = if (style == PillStyle.Outlined) {
        if (enabled) cs.outline else cs.onSurface.copy(alpha = 0.12f)
    } else null
    Row(
        modifier
            .height(height)
            .clip(shape)
            .background(bg)
            .then(if (border != null) Modifier.border(1.dp, border, shape) else Modifier)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = if (height >= 56.dp) 28.dp else 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null && !iconAfter) Symbol(icon, size = 20.dp, filled = iconFilled, tint = fg, description = null)
        Text(
            text, style = rf(if (cta) 16 else 15, 20, 600), color = fg,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (icon != null && iconAfter) Symbol(icon, size = 20.dp, filled = iconFilled, tint = fg, description = null)
    }
}

/**
 * Bouton texte : 48 dp de haut, rayon 24, `primary` 14/600, transparent (« Importer une configuration », « Aller à
 * l'accueil », « Chercher sur le réseau local » avec son icône 20 à 8 dp).
 */
@Composable
fun TextPillButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    color: Color = cs.primary,
    enabled: Boolean = true,
) {
    val fg = if (enabled) color else cs.onSurface.copy(alpha = 0.38f)
    Row(
        modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(start = if (icon != null) 12.dp else 16.dp, end = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, size = 20.dp, tint = fg, description = null)
        Text(text, style = rf(14, 20, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

// ———————————————————————————————————————— Badges et tuiles ————————————————————————————————————————

/**
 * Pastille d'état (ART `StatusChip`) : 28 dp, rayon 14, 12/600, padding 10. En tête, un point plein de 8 dp ([dot],
 * à 6 dp du texte), un anneau de 2 dp `outline` quand [offline], ou une icône 16 ([icon], à 4 dp). Le texte prend la
 * couleur du contenu (celle de la carte qui la porte), sauf [fg] donné.
 */
@Composable
fun StatusBadge(
    text: String,
    modifier: Modifier = Modifier,
    dot: Color? = null,
    offline: Boolean = false,
    icon: String? = null,
    bg: Color = cs.surfaceContainerLowest,
    fg: Color = if (offline) cs.onSurfaceVariant else LocalContentColor.current,
) {
    BadgeRow(bg, modifier, gap = if (icon != null) 4.dp else 6.dp) {
        when {
            offline -> Box(Modifier.size(8.dp).border(2.dp, cs.outline, CircleShape))
            dot != null -> Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
            icon != null -> Symbol(icon, size = 16.dp, filled = true, tint = fg, description = null)
        }
        Text(text, style = rf(12, 16, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Le cadre des pastilles et puces d'état : pilule de [height] (rayon moitié), fond [bg], padding horizontal
 * [padding], éléments espacés de [gap]. Partagé par [StatusBadge], la puce des cartes de job et celles de l'avancement.
 */
@Composable
internal fun BadgeRow(
    bg: Color,
    modifier: Modifier = Modifier,
    height: Dp = 28.dp,
    padding: Dp = 10.dp,
    gap: Dp = 4.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .background(bg)
            .padding(horizontal = padding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(gap),
        content = content,
    )
}

/**
 * Tuile d'ajout en pointillés (Nouveau job 1) : au moins 56 dp, rayon 20, bord 2 dp pointillé `outlineVariant`,
 * padding 8 16, icône `add` `primary` à 12 dp de deux lignes 14/20 (titre 600 `primary`, détail `onSurfaceVariant`).
 */
@Composable
fun DashedAddTile(
    title: String,
    subtitle: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String = Sym.Add,
) {
    val stroke = cs.outlineVariant
    val haptics = AllSyncTheme.haptics
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(20.dp))
            .drawBehind {
                val w = 2.dp.toPx()
                val r = 20.dp.toPx()
                drawRoundRect(
                    color = stroke,
                    topLeft = Offset(w / 2, w / 2),
                    size = Size(size.width - w, size.height - w),
                    cornerRadius = CornerRadius(r - w / 2),
                    style = Stroke(w, pathEffect = PathEffect.dashPathEffect(floatArrayOf(6.dp.toPx(), 4.dp.toPx()))),
                )
            }
            .clickable(role = Role.Button) { haptics.tick(); onClick() }
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Symbol(icon, tint = cs.primary, description = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.primary)
            if (subtitle != null) Text(subtitle, style = rf(14, 20), color = cs.onSurfaceVariant)
        }
    }
}

// ———————————————————————————————————————— Grille ————————————————————————————————————————

/**
 * Grille de deux colonnes (ART `TileGrid`) : rangées espacées de [gap], cellules de même largeur et de même hauteur
 * dans une rangée (la plus haute impose la sienne). [cell] reçoit le modifier de sa place, à passer à la tuile ; une
 * cellule seule en fin de liste garde sa demi-largeur.
 */
@Composable
fun <T> TileGrid(
    items: List<T>,
    modifier: Modifier = Modifier,
    gap: Dp = 8.dp,
    cell: @Composable (item: T, index: Int, modifier: Modifier) -> Unit,
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(gap)) {
        items.chunked(2).forEachIndexed { row, pair ->
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(gap)) {
                pair.forEachIndexed { col, item -> cell(item, row * 2 + col, Modifier.weight(1f).fillMaxHeight()) }
                if (pair.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

// ———————————————————————————————————————— Fil d'Ariane ————————————————————————————————————————

/**
 * Le chemin d'un dossier (Dossier) : pilule de 48 dp, rayon 24, `surfaceContainer`, padding 6, écart 2, 14/600.
 * En tête, la racine du stockage : rond de 36 `surfaceContainerLowest` avec son icône 18 en [rootTint] ; puis chaque
 * dossier, séparé par un chevron 16 `outline` ; le dossier courant (le dernier) est une pastille `primary`, les autres
 * sont des boutons transparents `onSurfaceVariant`. [onNavigate] reçoit la profondeur visée : 0 pour la racine, n pour
 * les n premiers dossiers de [path]. Un chemin trop long défile et montre toujours sa fin.
 */
@Composable
fun Breadcrumb(
    rootIcon: String,
    rootLabel: String,
    rootTint: Color,
    path: List<String>,
    onNavigate: (depth: Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val haptics = AllSyncTheme.haptics
    val scroll = rememberScrollState()
    // Un dossier de plus (ou de moins) : la fin du chemin reste en vue.
    LaunchedEffect(path.size, scroll.maxValue) { scroll.animateScrollTo(scroll.maxValue) }
    val navLabel = stringResource(R.string.chrome_breadcrumb)
    Row(
        modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainer)
            .semantics { contentDescription = navLabel }
            .horizontalScroll(scroll)
            .padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val rootCurrent = path.isEmpty()
        Box(
            Modifier.size(36.dp).clip(CircleShape)
                .background(if (rootCurrent) cs.primary else cs.surfaceContainerLowest)
                .clickable(enabled = !rootCurrent, role = Role.Button) { haptics.tick(); onNavigate(0) },
            contentAlignment = Alignment.Center,
        ) { Symbol(rootIcon, size = 18.dp, filled = true, tint = if (rootCurrent) cs.onPrimary else rootTint, description = rootLabel) }
        path.forEachIndexed { i, name ->
            Symbol(Sym.ChevronRight, size = 16.dp, tint = cs.outline, description = null)
            val current = i == path.lastIndex
            Box(
                Modifier
                    .height(36.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .then(
                        if (current) Modifier.background(cs.primary)
                        else Modifier.clickable(role = Role.Button) { haptics.tick(); onNavigate(i + 1) },
                    )
                    .padding(horizontal = if (current) 12.dp else 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    name, style = rf(14, 20, 600), maxLines = 1,
                    color = if (current) cs.onPrimary else cs.onSurfaceVariant,
                )
            }
        }
    }
}
