// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.theme

import android.os.Build
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.SpringSpec
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.allsync.data.AppSettings
import com.allsync.data.ThemeMode
import com.allsync.data.model.StorageType

object Motion {
    val Emphasized = CubicBezierEasing(0.2f, 0f, 0f, 1f)
    val EmphasizedAccelerate = CubicBezierEasing(0.3f, 0f, 0.8f, 0.15f)

    /** Le ressort principal des maquettes : spring(0.8, 380). */
    fun <T> standard(): SpringSpec<T> = spring(dampingRatio = 0.8f, stiffness = 380f)

    fun <T> emphasized(ms: Int, delay: Int = 0): FiniteAnimationSpec<T> = tween(ms, delay, Emphasized)
}

/** Arrondis du brief : 8, 12, 20, 24, 28, 32 dp (4 dp pour extraSmall, comme ART). */
val AllSyncShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(20.dp),
    largeIncreased = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp),
    extraLargeIncreased = RoundedCornerShape(32.dp),
)

/**
 * Retours haptiques, conventions d'ART : [confirm] ouvre une page ou lance une action forte (Synchroniser, Lancer,
 * Créer le job, Mettre en pause) ; [segment] choisit une option (version d'un conflit, mode, interrupteur) ; [tick] pour
 * les onglets du dock, le bouton Accueil, les puces de filtre et le FAB ; [threshold] au seuil du retour prédictif.
 */
class Haptics(private val view: View, private val enabled: Boolean) {
    private fun perform(constant: Int) {
        if (enabled) view.performHapticFeedback(constant)
    }

    fun tick() = perform(HapticFeedbackConstants.CLOCK_TICK)
    fun segment() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK)
    fun confirm() = perform(HapticFeedbackConstants.CONFIRM)
    fun longPress() = perform(HapticFeedbackConstants.LONG_PRESS)
    fun threshold() = perform(if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.CLOCK_TICK)
}

val LocalStorageColors = staticCompositionLocalOf { StorageColorsLight }
val LocalHaptics = staticCompositionLocalOf<Haptics> { error("Haptics non fourni") }
val LocalAppSettings = staticCompositionLocalOf { AppSettings() }

/** Rôles d'accent du stockage au premier plan (feuille de page ouverte depuis une JobCard…). */
val LocalAccent = staticCompositionLocalOf { StorageColorsLight.phone }

/**
 * Vrai quand l'option système « Supprimer les animations » est active (échelle de durée des animations à 0) :
 * les rotations continues s'arrêtent sur leur angle de départ et les entrées échelonnées s'affichent directement.
 */
val LocalReduceMotion = staticCompositionLocalOf { false }

object AllSyncTheme {
    val storage: StorageColors @Composable get() = LocalStorageColors.current
    val accent: AccentRoles @Composable get() = LocalAccent.current
    val haptics: Haptics @Composable get() = LocalHaptics.current
    val settings: AppSettings @Composable get() = LocalAppSettings.current
    val reduceMotion: Boolean @Composable get() = LocalReduceMotion.current
}

@Composable
fun isDarkTheme(settings: AppSettings): Boolean = when (settings.theme) {
    ThemeMode.System -> isSystemInDarkTheme()
    ThemeMode.Light -> false
    ThemeMode.Dark -> true
}

/** Relit l'échelle des animations du système à chaque retour au premier plan. */
@Composable
private fun rememberReduceMotion(): Boolean {
    val resolver = LocalContext.current.contentResolver
    fun read() = Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    var reduce by remember { mutableStateOf(read()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { reduce = read() }
    return reduce
}

@Composable
fun AllSyncTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val dark = isDarkTheme(settings)
    val context = LocalContext.current
    // minSdk 31 : les couleurs dynamiques existent toujours.
    val scheme = when {
        !settings.dynamicColor -> staticColorScheme(dark)
        dark -> dynamicDarkColorScheme(context)
        else -> dynamicLightColorScheme(context)
    }
    val storage = remember(scheme.primary, dark, settings.dynamicColor) {
        if (settings.dynamicColor) harmonizedStorageColors(scheme.primary, dark)
        else if (dark) StorageColorsDark else StorageColorsLight
    }
    val view = LocalView.current
    val haptics = remember(view, settings.haptics) { Haptics(view, settings.haptics) }
    val reduceMotion = rememberReduceMotion()
    MaterialExpressiveTheme(
        colorScheme = scheme.animated(),
        typography = AllSyncTypography,
        shapes = AllSyncShapes,
        motionScheme = MotionScheme.expressive(),
    ) {
        // Un texte sans couleur explicite prend LocalContentColor, noir par défaut.
        CompositionLocalProvider(
            LocalContentColor provides MaterialTheme.colorScheme.onSurface,
            LocalStorageColors provides storage,
            LocalHaptics provides haptics,
            LocalAppSettings provides settings,
            LocalReduceMotion provides reduceMotion,
            LocalAccent provides storage.phone,
            content = content,
        )
    }
}

/** Fournit les rôles d'accent du stockage [type] au contenu, avec un fondu de couleur quand il change. */
@Composable
fun ProvideStorageAccent(type: StorageType, content: @Composable () -> Unit) {
    val roles = LocalStorageColors.current[type]
    val spec = tween<Color>(350, easing = Motion.Emphasized)
    val accent by animateColorAsState(roles.accent, spec, label = "acc")
    val onAccent by animateColorAsState(roles.onAccent, spec, label = "onAcc")
    val container by animateColorAsState(roles.container, spec, label = "accC")
    val onContainer by animateColorAsState(roles.onContainer, spec, label = "onAccC")
    CompositionLocalProvider(
        LocalAccent provides AccentRoles(accent, onAccent, container, onContainer, roles.track),
        content = content,
    )
}

@Composable
private fun ColorScheme.animated(): ColorScheme {
    val spec = tween<Color>(400, easing = Motion.Emphasized)
    @Composable fun Color.a() = animateColorAsState(this, spec, label = "scheme").value
    return copy(
        primary = primary.a(), onPrimary = onPrimary.a(),
        primaryContainer = primaryContainer.a(), onPrimaryContainer = onPrimaryContainer.a(),
        background = background.a(), onBackground = onBackground.a(),
        surface = surface.a(), onSurface = onSurface.a(), onSurfaceVariant = onSurfaceVariant.a(),
        surfaceContainerLow = surfaceContainerLow.a(), surfaceContainer = surfaceContainer.a(),
        surfaceContainerHigh = surfaceContainerHigh.a(), surfaceContainerHighest = surfaceContainerHighest.a(),
        outline = outline.a(), outlineVariant = outlineVariant.a(),
        inverseSurface = inverseSurface.a(), inverseOnSurface = inverseOnSurface.a(),
    )
}

/** Raccourci vers le schéma de couleurs courant. */
val cs: ColorScheme @Composable get() = MaterialTheme.colorScheme
