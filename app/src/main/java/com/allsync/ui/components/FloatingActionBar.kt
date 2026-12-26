// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.LocalReduceMotion
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Shadows
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

private val BarShape = RoundedCornerShape(32.dp)

/** Hauteur du dégradé au-dessus des boutons du bas : 150 dp moins les boutons (56) et leur marge (24). */
private val BUTTONS_FADE = 70.dp

/**
 * La barre d'actions flottante des pages (Détail du job, Analyse, Synchro en cours, Choisir un dossier) : la pilule du
 * dock en pleine largeur. 64 dp (plus avec un grand texte système), rayon 32, `surfaceContainerHigh`, ombre 0 8 24 à 22 %, 16 dp des bords et 24 dp
 * au-dessus de la barre de navigation (et du clavier). À poser en bas de la page (aligné `BottomCenter`) : elle prend
 * toute la largeur, avec derrière elle le dégradé qui fond la page.
 *
 * Elle monte comme le dock à son arrivée (ressort 0,6 / 500 depuis 180 dp) et redescend quand [visible] passe à faux
 * (350 ms, Emphasized Accelerate).
 */
@Composable
fun FloatingActionBar(
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    contentPadding: PaddingValues = PaddingValues(8.dp),
    spacing: Dp = 6.dp,
    content: @Composable RowScope.() -> Unit,
) {
    BottomLayer(visible, modifier) { offset ->
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .graphicsLayer { translationY = offset() }
                .dropShadow(BarShape, Shadow(radius = 24.dp, color = Shadows.Dock, offset = DpOffset(0.dp, 8.dp)))
                .clip(BarShape)
                .background(cs.surfaceContainerHigh)
                .heightIn(min = 64.dp)
                .padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/**
 * Les boutons du bas sans pilule (assistant Nouveau job, Ajouter un stockage, Synchro terminée, premier lancement) :
 * 16 dp des bords, 24 dp au-dessus de la barre de navigation et du clavier, écart 8 par défaut. Même arrivée que
 * [FloatingActionBar] et même dégradé derrière.
 */
@Composable
fun BottomActions(
    modifier: Modifier = Modifier,
    visible: Boolean = true,
    spacing: Dp = 8.dp,
    content: @Composable RowScope.() -> Unit,
) {
    BottomLayer(visible, modifier, solidBehindContent = true) { offset ->
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .graphicsLayer { translationY = offset() },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing),
            content = content,
        )
    }
}

/**
 * Bouton de la barre flottante : 48 dp, rayon 24. Plein (`primary`) ou tonal (`primaryContainer`). En petit, icône 20
 * à 6 dp d'un texte 14/600 (Détail du job) ; en [large], icône 24 à 8 dp d'un texte 15/600 (Analyse, Synchro en
 * cours). La largeur vient du [modifier] (`weight`).
 */
@Composable
fun BarButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: String? = null,
    tonal: Boolean = false,
    large: Boolean = false,
    enabled: Boolean = true,
) {
    val bg = when {
        !enabled -> cs.onSurface.copy(alpha = 0.12f)
        tonal -> cs.primaryContainer
        else -> cs.primary
    }
    val fg = when {
        !enabled -> cs.onSurface.copy(alpha = 0.38f)
        tonal -> cs.onPrimaryContainer
        else -> cs.onPrimary
    }
    Row(
        modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(bg)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 20.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (large) 8.dp else 6.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Symbol(icon, size = if (large) 24.dp else 20.dp, filled = true, tint = fg, description = null)
        Text(
            text, style = rf(if (large) 15 else 14, 20, 600), color = fg,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Le texte de gauche de la barre de Choisir un dossier : légende 12/16 `onSurfaceVariant` au-dessus d'une valeur
 * 15/20/600 (le chemin choisi), coupée au début plutôt qu'à la fin.
 */
@Composable
fun BarCaption(caption: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text(caption, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1)
        Text(
            value, style = rf(15, 20, 600), color = cs.onSurface,
            maxLines = 1, overflow = TextOverflow.StartEllipsis,
        )
    }
}

/**
 * Le calque du bas commun au dock et aux barres (ART AntApp `DockLayer`) : dégradé de 150 dp vers le fond (sans
 * toucher), [insets] puis 24 dp de marge, et l'entrée / sortie du dock : translation depuis 180 dp avec un ressort
 * (0,6 / 500) à l'arrivée, 350 ms Emphasized Accelerate au départ, sans animation si elles sont supprimées. Le contenu
 * applique lui-même la translation [offset] (le dégradé, lui, ne suit qu'à 80 %).
 *
 * @param enterOnStart monte depuis le bas dès la première composition (barres des pages) ; sinon, déjà en place
 *   (le dock au lancement).
 * @param solidBehindContent le dégradé finit en haut du contenu, sur un fond plein dessous : sans cela, le texte de la
 *   page se lirait à travers des boutons sans fond ([BottomActions]).
 */
@Composable
internal fun BottomLayer(
    visible: Boolean,
    modifier: Modifier,
    insets: WindowInsets = WindowInsets.navigationBars.union(WindowInsets.ime),
    enterOnStart: Boolean = true,
    solidBehindContent: Boolean = false,
    content: @Composable (offset: () -> Float) -> Unit,
) {
    val reduce = LocalReduceMotion.current
    val hidden = with(LocalDensity.current) { 180.dp.toPx() }
    val offset = remember { Animatable(if (visible && (reduce || !enterOnStart)) 0f else hidden) }
    LaunchedEffect(visible, reduce) {
        val target = if (visible) 0f else hidden
        when {
            reduce -> offset.snapTo(target)
            visible -> offset.animateTo(0f, spring(0.6f, 500f))
            else -> offset.animateTo(hidden, tween(350, easing = Motion.EmphasizedAccelerate))
        }
    }
    if (!visible && offset.value >= hidden) return
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        // La page se fond sous la barre au lieu de buter dessus ; le dégradé part avec elle et ne prend aucun toucher.
        if (!solidBehindContent) Box(
            Modifier.fillMaxWidth().height(150.dp).graphicsLayer { translationY = offset.value * 0.8f }
                .background(Brush.verticalGradient(listOf(Color.Transparent, cs.background.copy(alpha = 0.92f), cs.background))),
        )
        val solid = cs.background
        Box(
            Modifier
                .fillMaxWidth()
                .then(
                    if (!solidBehindContent) Modifier else Modifier.drawBehind {
                        val fade = BUTTONS_FADE.toPx()
                        translate(top = offset.value * 0.8f) {
                            drawRect(
                                Brush.verticalGradient(listOf(solid.copy(alpha = 0f), solid), startY = -fade, endY = 0f),
                                topLeft = Offset(0f, -fade), size = Size(size.width, fade),
                            )
                            drawRect(solid, size = Size(size.width, size.height + hidden))
                        }
                    },
                )
                .windowInsetsPadding(insets.union(SideInsets))
                .padding(bottom = 24.dp),
            contentAlignment = Alignment.BottomCenter,
        ) { content { offset.value } }
    }
}
