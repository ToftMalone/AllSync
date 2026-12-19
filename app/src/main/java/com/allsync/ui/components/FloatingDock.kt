// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.nav.Tab
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Shadows
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import kotlinx.coroutines.launch

private val DockShape = RoundedCornerShape(32.dp)
private val FabShape = RoundedCornerShape(20.dp)

/**
 * Le dock flottant des onglets (maquette Accueil, Historique, Stockages) : bouton Accueil rond plein `primary`, puis
 * les onglets Jobs, Historique et Stockages ; l'onglet actif s'ouvre en pilule `primaryContainer` avec son libellé.
 */
@Composable
fun FloatingDock(tab: Tab, onTab: (Tab) -> Unit, onHome: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = AllSyncTheme.haptics
    // Petit écrasement élastique d'ART, ici au changement d'onglet.
    val squash = remember { Animatable(0f) }
    LaunchedEffect(tab) {
        squash.snapTo(1f)
        launch { squash.animateTo(0f, spring(0.5f, 500f)) }
    }
    Row(
        modifier
            .graphicsLayer {
                scaleX = 1f + 0.06f * squash.value
                scaleY = 1f - 0.1f * squash.value
            }
            .dropShadow(DockShape, Shadow(radius = 24.dp, color = Shadows.Dock, offset = DpOffset(0.dp, 8.dp)))
            .clip(DockShape)
            .background(cs.surfaceContainerHigh)
            .height(64.dp)
            .padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            Modifier.size(48.dp).clip(CircleShape).background(cs.primary)
                .clickable(role = Role.Button) { haptics.tick(); onHome() },
            contentAlignment = Alignment.Center,
        ) { Symbol(Sym.Home, tint = cs.onPrimary) }
        Tab.entries.forEach { t ->
            val (icon, label) = when (t) {
                Tab.Jobs -> Sym.Sync to stringResource(R.string.tab_jobs)
                Tab.History -> Sym.Schedule to stringResource(R.string.tab_history)
                Tab.Storages -> Sym.Dns to stringResource(R.string.tab_storages)
            }
            TabButton(icon, label, t == tab) {
                haptics.tick()
                onTab(t)
            }
        }
    }
}

/**
 * Un onglet du dock : son icône seule (cercle de 48), ou ouvert en pilule avec son libellé (14 + 24 + 8 + libellé +
 * 18 dp). En s'ouvrant, la pilule se teinte en fondu, l'icône se remplit, icône et libellé glissent avec la largeur.
 */
@Composable
private fun TabButton(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    val style = rf(14, 20, 600)
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val labelW = remember(label) { with(density) { measurer.measure(label, style).size.width.toDp() } }
    val open = TabStart + TabIcon + TabGap + labelW + TabEnd
    val width by animateDpAsState(if (active) open else TabClosed, Motion.standard(), label = "tabW")
    val shown by animateFloatAsState(if (active) 1f else 0f, tween(250, easing = Motion.Emphasized), label = "tabOn")
    // Ouverture de la pilule : le contenu (icône, puis libellé) reste centré pendant qu'elle grandit.
    val opened = ((width - TabClosed) / (open - TabClosed)).coerceIn(0f, 1f)
    val container = cs.primaryContainer
    val fg = lerp(cs.onSurfaceVariant, cs.onPrimaryContainer, shown)
    Box(
        Modifier
            .width(width)
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(container.copy(alpha = container.alpha * shown))
            .clickable(onClick = onClick)
            .clearAndSetSemantics {
                contentDescription = label
                role = Role.Tab
                selected = active
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(
            Modifier
                .offset {
                    val closedX = (TabClosed - TabIcon) / 2
                    IntOffset((closedX + (TabStart - closedX) * opened).roundToPx(), 0)
                }
                .wrapContentWidth(Alignment.Start, unbounded = true),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                Symbol(icon, Modifier.graphicsLayer { alpha = 1f - shown }, size = TabIcon, tint = fg, description = null)
                Symbol(icon, Modifier.graphicsLayer { alpha = shown }, size = TabIcon, filled = true, tint = fg, description = null)
            }
            if (shown > 0.01f) {
                Text(
                    label, Modifier.padding(start = TabGap).graphicsLayer { alpha = shown },
                    style = style, color = fg, maxLines = 1, softWrap = false,
                )
            }
        }
    }
}

private val TabClosed = 48.dp
private val TabIcon = 24.dp
private val TabGap = 8.dp
private val TabStart = 14.dp
private val TabEnd = 18.dp

/** FAB « Nouveau job » de l'Accueil : carré arrondi de 64, `primary`, icône `add` 28. */
@Composable
fun NewJobFab(onClick: () -> Unit, modifier: Modifier = Modifier) {
    val haptics = AllSyncTheme.haptics
    val label = stringResource(R.string.new_job)
    Box(
        modifier
            .size(64.dp)
            .dropShadow(FabShape, Shadow(radius = 24.dp, color = Shadows.Fab, offset = DpOffset(0.dp, 8.dp)))
            .clip(FabShape)
            .background(cs.primary)
            .clickable(role = Role.Button) { haptics.tick(); onClick() },
        contentAlignment = Alignment.Center,
    ) { Symbol(Sym.Add, size = 28.dp, tint = cs.onPrimary, description = label) }
}

/**
 * Le dock en bas de l'écran, 24 dp au-dessus de la barre de navigation, avec le FAB à sa droite sur l'Accueil.
 * Il monte avec un ressort quand on revient aux onglets et descend quand une page s'ouvre (ART DockLayer) ; un dégradé
 * fond la page sous lui. Le FAB apparaît avec `pop` quand on revient sur l'onglet Jobs.
 */
@Composable
fun DockLayer(
    visible: Boolean,
    tab: Tab,
    showFab: Boolean,
    onTab: (Tab) -> Unit,
    onHome: () -> Unit,
    onNewJob: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val hidden = with(density) { 180.dp.toPx() }
    val offset = remember { Animatable(if (visible) 0f else hidden) }
    LaunchedEffect(visible) {
        if (visible) offset.animateTo(0f, spring(0.6f, 500f))
        else offset.animateTo(hidden, tween(350, easing = Motion.EmphasizedAccelerate))
    }
    if (!visible && offset.value >= hidden) return
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.BottomCenter) {
        // La page se fond sous le dock au lieu de buter dessus ; le dégradé part avec lui et ne prend aucun toucher.
        Box(
            Modifier.fillMaxWidth().height(150.dp).graphicsLayer { translationY = offset.value * 0.8f }
                .background(Brush.verticalGradient(listOf(Color.Transparent, cs.background.copy(alpha = 0.92f), cs.background))),
        )
        Row(
            Modifier
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(bottom = 24.dp)
                .graphicsLayer { translationY = offset.value },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FloatingDock(tab, onTab, onHome)
            if (showFab) NewJobFab(onNewJob, Modifier.pop(key = tab))
        }
    }
}
