// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.nav.NavState
import com.allsync.nav.SheetEntrance
import com.allsync.nav.Tab
import com.allsync.nav.sheetEntrance
import com.allsync.ui.components.DockLayer
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.components.Snackbar
import com.allsync.ui.pages.LocalToolBack
import com.allsync.ui.pages.PageHostContent
import com.allsync.ui.pages.TabHost
import com.allsync.ui.pages.ToolBackStack
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.cs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * L'app une fois l'accueil passé : la couche des onglets (Accueil, Jobs, Historique, Stockages) avec le dock, et par-dessus
 * la feuille des pages ouvertes.
 *
 * La feuille s'ouvre en transformation de conteneur depuis la carte touchée (`Modifier.navOrigin`) : elle grandit de la
 * carte à l'écran entier en 520 ms et s'y referme en 380 ms ; Réglages, Nouveau job, Ajouter un stockage et toute page
 * ouverte sans carte (alerte, notification) glissent depuis la droite comme les Réglages d'ART. Le retour prédictif
 * rapetisse la page quand il ramène aux onglets.
 */
@Composable
fun MainShell(vm: MainViewModel) {
    val nav by vm.nav.state.collectAsStateWithLifecycle()
    val haptics = AllSyncTheme.haptics
    val origins = remember { NavOrigins() }
    // Les onglets ne sont plus composés sous une page ouverte : on les retrouve comme on les a laissés.
    val tabStates = rememberSaveableStateHolder()
    val pageOpen = nav.pageOpen

    val progress = remember { Animatable(0f) }
    val contentAlpha = remember { Animatable(0f) }
    val back = remember { Animatable(0f) }
    var shown by remember { mutableStateOf<NavState?>(null) }
    // Glissée, ou grandie depuis sa carte : choisi à l'ouverture et gardé jusqu'à la fermeture, même si une carte
    // apparaît ou disparaît dessous entre-temps.
    var slides by remember { mutableStateOf(false) }
    // Survit à une rotation : une page déjà ouverte réapparaît telle quelle, sans rejouer son ouverture.
    var settled by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(pageOpen) {
        if (pageOpen) {
            if (settled && shown == null) {
                shown = vm.nav.state.value
                slides = vm.nav.state.value.slidesIn(origins)
                progress.snapTo(1f)
                contentAlpha.snapTo(1f)
                return@LaunchedEffect
            }
            // Rouverte pendant sa fermeture : elle regrandit d'où elle est, pas depuis la carte d'un bond.
            val closing = shown != null && progress.value > 0f
            shown = vm.nav.state.value
            back.snapTo(0f)
            if (!closing) {
                slides = vm.nav.state.value.slidesIn(origins)
                progress.snapTo(0f)
                contentAlpha.snapTo(0f)
            }
            haptics.confirm()
            launch { contentAlpha.animateTo(1f, tween(300, if (closing) 0 else 120, Motion.Emphasized)) }
            progress.animateTo(1f, tween(520, easing = Motion.Emphasized))
            settled = true
        } else {
            // Aussi sans page affichée : après la mort du processus, l'état gardé est celui d'une page oubliée depuis, et
            // la prochaine doit s'ouvrir normalement.
            settled = false
            if (shown == null) return@LaunchedEffect
            // Après un retour prédictif, la page garde la taille où le geste l'a laissée en rentrant dans sa carte.
            launch { contentAlpha.animateTo(0f, tween(120)) }
            progress.animateTo(0f, tween(380, easing = Motion.EmphasizedAccelerate))
            back.snapTo(0f)
            shown = null
        }
    }
    LaunchedEffect(nav) {
        if (!nav.pageOpen) return@LaunchedEffect
        shown = nav
        // Remplacée par une page venue d'ailleurs (notification touchée) : plus de carte où se refermer.
        if (nav.cardIn(origins) == null) slides = true
    }

    val toolBack = remember { ToolBackStack() }
    val toolSteps = toolBack.entries.isNotEmpty()
    val closesToTabs = !toolSteps && nav.backClosesPages
    PredictiveBackHandler(enabled = closesToTabs) { events ->
        var buzzed = false
        try {
            events.collect { e ->
                back.snapTo(e.progress)
                if (!buzzed && e.progress > 0.3f) {
                    buzzed = true
                    haptics.threshold()
                }
            }
            vm.nav.closePages()
        } catch (e: CancellationException) {
            scope.launch { back.animateTo(0f, Motion.standard()) }
            throw e
        }
    }
    BackHandler(enabled = !closesToTabs && (pageOpen || nav.tab != Tab.Home)) {
        if (!(pageOpen && toolBack.pop())) vm.nav.back()
    }

    var rootSize by remember { mutableStateOf(IntSize.Zero) }
    CompositionLocalProvider(LocalNavOrigins provides origins) {
        Box(Modifier.fillMaxSize().onSizeChanged { rootSize = it }) {
            val tabsVisible = shown == null || progress.value < 1f || back.value > 0f || progress.isRunning
            if (tabsVisible) TabHost(vm, nav.tab, tabStates)

            shown?.let { s ->
                PageSheet(
                    origin = if (slides) null else s.cardIn(origins),
                    slide = slides,
                    rootSize = rootSize,
                    progress = progress.value,
                    back = back.value,
                    contentAlpha = { contentAlpha.value },
                ) {
                    CompositionLocalProvider(LocalToolBack provides toolBack) {
                        PageHostContent(vm, s.current)
                    }
                }
            }

            DockLayer(
                visible = !pageOpen,
                tab = nav.tab,
                showFab = nav.tab == Tab.Jobs,
                onTab = vm.nav::selectTab,
                onNewJob = { vm.newJob() },
                modifier = Modifier.align(Alignment.BottomCenter),
            )

            // Au-dessus du dock sur les onglets, au-dessus de la barre d'actions (ou des boutons du bas) sur une page.
            Snackbar(LocalToaster.current, Modifier.align(Alignment.BottomCenter), bottom = if (pageOpen) 100.dp else 108.dp)
        }
    }
}

/** La carte d'où la première page de la pile a été ouverte, à sa dernière place connue à l'écran ; null s'il n'y en a pas. */
private fun NavState.cardIn(origins: NavOrigins): NavOrigin? = origin?.let { origins.entries[it] }

/** La page s'ouvre en glissant : c'est son entrée (Réglages…), ou elle n'a pas de carte d'où grandir. */
private fun NavState.slidesIn(origins: NavOrigins): Boolean =
    stack.firstOrNull()?.sheetEntrance == SheetEntrance.Slide || cardIn(origins) == null

/** La feuille d'une page : grandit depuis sa carte d'[origin], ou glisse depuis la droite ([slide]), selon [progress]. */
@Composable
private fun PageSheet(
    origin: NavOrigin?,
    slide: Boolean,
    rootSize: IntSize,
    progress: Float,
    back: Float,
    contentAlpha: () -> Float,
    content: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val full = Rect(0f, 0f, rootSize.width.toFloat(), rootSize.height.toFloat())
    val from = origin?.bounds ?: full
    val rect = lerpRect(from, full, progress)
    val maxCorner = with(density) { 28.dp.toPx() }
    val originCorner = with(density) { (origin?.radius ?: 28.dp).toPx() }
    val radius = if (slide) maxCorner * back else maxOf(originCorner * (1f - progress), maxCorner * back)
    val startBg = origin?.color ?: cs.surface
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val sc = 1f - 0.1f * back
                scaleX = sc; scaleY = sc
                if (slide) {
                    translationX = (1f - progress) * size.width * 0.25f
                    alpha = progress
                }
                clip = true
                shape = RoundRectShape(rect, radius)
            }
            .background(lerp(startBg, cs.surface, progress)),
    ) {
        Box(Modifier.fillMaxSize().graphicsLayer { alpha = contentAlpha() }) { content() }
    }
}

private fun lerpRect(a: Rect, b: Rect, t: Float) = Rect(
    lerp(a.left, b.left, t), lerp(a.top, b.top, t), lerp(a.right, b.right, t), lerp(a.bottom, b.bottom, t),
)

/** Découpe selon un rectangle arrondi absolu, à l'intérieur de la couche. */
private class RoundRectShape(private val rect: Rect, private val radius: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rounded(RoundRect(rect, CornerRadius(radius)))
}
