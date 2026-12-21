// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.LocalReduceMotion
import com.allsync.ui.theme.Motion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Rotation linéaire continue, en degrés. Immobile (0°) quand les animations sont supprimées : la forme garde alors
 * l'angle statique de la maquette.
 */
@Composable
fun rememberSpin(periodMs: Int, reverse: Boolean = false): State<Float> {
    if (LocalReduceMotion.current) return remember { mutableFloatStateOf(0f) }
    val t = rememberInfiniteTransition(label = "spin")
    return t.animateFloat(
        0f, if (reverse) -360f else 360f,
        infiniteRepeatable(tween(periodMs, easing = LinearEasing)),
        label = "spin",
    )
}

/** Applique une rotation lue à chaque image dans la couche graphique (pas de recomposition). */
fun Modifier.spinning(angle: State<Float>, base: Float = 0f) = graphicsLayer { rotationZ = base + angle.value }

/** Anneau qui s'étend : échelle 0,6 → 2,2, opacité 0,7 → 0. Absent quand les animations sont supprimées. */
@Composable
fun PulseRing(color: Color, size: Dp, modifier: Modifier = Modifier, periodMs: Int = 1600, filled: Boolean = false) {
    if (LocalReduceMotion.current) return
    val t = rememberInfiniteTransition(label = "pulse")
    val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(periodMs, easing = Motion.Emphasized)), label = "pulse")
    Box(
        modifier
            .size(size)
            .graphicsLayer {
                val s = 0.6f + 1.6f * p
                scaleX = s; scaleY = s; alpha = 0.7f * (1f - p)
            }
            .clip(CircleShape)
            .then(if (filled) Modifier.background(color) else Modifier.border(2.dp, color, CircleShape)),
    )
}

/** Point qui clignote doucement (opacité 1 → 0,25). Fixe quand les animations sont supprimées. */
@Composable
fun BlinkDot(color: Color, size: Dp, periodMs: Int = 1600) {
    val alpha = if (LocalReduceMotion.current) 1f else {
        val t = rememberInfiniteTransition(label = "blink")
        t.animateFloat(1f, 0.25f, infiniteRepeatable(tween(periodMs / 2, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "blink").value
    }
    Box(Modifier.size(size).graphicsLayer { this.alpha = alpha }.clip(CircleShape).background(color))
}

/**
 * Entrée des listes : translation de 18 dp et opacité avec spring(0.8, 380), retardée de [index] × [stepMs] à la
 * première composition. Sans animation : affichée directement à sa place.
 */
@Composable
fun Modifier.rise(index: Int = 0, stepMs: Int = 45, distance: Dp = 18.dp): Modifier {
    val reduce = LocalReduceMotion.current
    val y = remember { Animatable(if (reduce) 0f else 1f) }
    val a = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(Unit) {
        if (reduce) return@LaunchedEffect
        // Seules les premières lignes sont échelonnées : les suivantes montent avec la dernière.
        delay((index.coerceIn(0, MAX_STAGGER) * stepMs).toLong())
        launch { y.animateTo(0f, Motion.standard()) }
        a.animateTo(1f, tween(300, easing = Motion.Emphasized))
    }
    return graphicsLayer {
        translationY = y.value * distance.toPx()
        alpha = a.value
    }
}

/**
 * L'entrée d'une longue liste (LazyColumn) : [rise] ne joue que pendant l'arrivée de la liste, pas pour les lignes
 * composées plus tard en défilant.
 */
@Stable
class ListEntrance internal constructor() {
    internal var done = false
}

/** L'entrée en cours ; elle repart quand [key] change (autre dossier, autre filtre). */
@Composable
fun rememberListEntrance(key: Any? = Unit): ListEntrance {
    val entrance = remember(key) { ListEntrance() }
    LaunchedEffect(entrance) {
        delay((MAX_STAGGER * 45L) + 300L)
        entrance.done = true
    }
    return entrance
}

/** [rise] pour une ligne de liste paresseuse : seulement si elle apparaît pendant [entrance]. */
@Composable
fun Modifier.riseWith(entrance: ListEntrance, index: Int): Modifier {
    val enters = remember { !entrance.done }
    return if (enters) rise(index) else this
}

/** Les lignes au-delà de celle-ci montent en même temps qu'elle. */
private const val MAX_STAGGER = 8

/** Entrée « pop » : échelle 0,4 → 1 et rotation −40° → 0 avec un ressort rebondissant. */
@Composable
fun Modifier.pop(delayMs: Int = 0, key: Any? = Unit): Modifier {
    val reduce = LocalReduceMotion.current
    val p = remember(key) { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(key) {
        if (reduce) return@LaunchedEffect
        delay(delayMs.toLong())
        p.animateTo(1f, spring(0.55f, 420f))
    }
    return popLayer { p.value }
}

/**
 * Le geste de [pop] pour une avancée [progress] tenue ailleurs (0 = caché, 1 = en place) : échelle 0,4 → 1, rotation
 * −40° → 0, opacité. Lu à chaque image dans la couche graphique.
 */
fun Modifier.popLayer(progress: () -> Float): Modifier = graphicsLayer {
    val v = progress()
    val s = 0.4f + 0.6f * v
    scaleX = s; scaleY = s
    rotationZ = -40f * (1f - v)
    alpha = v.coerceIn(0f, 1f)
}

/** Entrée du contenu d'une page : translation de 12 dp → 0 et opacité, 400 ms emphasized. */
@Composable
fun Modifier.fadeUp(delayMs: Int = 0): Modifier {
    val reduce = LocalReduceMotion.current
    val p = remember { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(Unit) { if (!reduce) p.animateTo(1f, tween(400, delayMs, Motion.Emphasized)) }
    return graphicsLayer {
        translationY = (1f - p.value) * 12.dp.toPx()
        alpha = p.value
    }
}

/** Posé par le corps défilant d'une page (PageColumn) : ses cartes entrent avec [fadeUp] quand elles apparaissent. */
val LocalCardEntrance = staticCompositionLocalOf { false }
