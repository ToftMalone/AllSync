// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.data.model.StorageType
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym

/**
 * Une icône posée sur une forme expressive (port de `ShapeBadge` d'ART). La forme peut tourner lentement, l'icône
 * reste droite : c'est l'« icône contre-rotée » des maquettes.
 *
 * @param angle angle statique de la forme dans la maquette, qui sert aussi de phase de départ de la rotation.
 * @param spinMs durée d'un tour complet, 0 pour une forme fixe. La rotation s'arrête quand les animations sont
 *   supprimées (la forme garde alors [angle]).
 */
@Composable
fun ShapedIcon(
    icon: String,
    shape: Shape,
    size: Dp,
    color: Color,
    iconColor: Color,
    iconSize: Dp,
    modifier: Modifier = Modifier,
    angle: Float = 0f,
    spinMs: Int = 0,
    reverse: Boolean = false,
    filled: Boolean = true,
) {
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val shapeMod = if (spinMs > 0) Modifier.spinning(rememberSpin(spinMs, reverse), base = angle)
        else Modifier.graphicsLayer { rotationZ = angle }
        Box(Modifier.matchParentSize().then(shapeMod).clip(shape).background(color))
        Symbol(icon, size = iconSize, filled = filled, tint = iconColor, description = null)
    }
}

/** Les formes des badges : une par type de stockage. */
enum class IconShape {
    /** Carré arrondi (coins ≈ un tiers du côté), tourné. */
    RoundedSquare,

    /** Trèfle à quatre lobes (`MaterialShapes.Clover4Leaf`). */
    Clover,

    /** Étoile à 12 pointes (`MaterialShapes.Burst`). */
    Burst,

    /** Cercle. */
    Circle,
    ;

    /**
     * Part de la boîte occupée par la forme pour que les quatre formes paraissent de même taille : un carré tourné
     * déborde visuellement, l'étoile remplit tout. Ces rapports redonnent les tailles des maquettes (Accueil 46/48/50
     * dans 50, Stockages 44/46/48 dans 48).
     */
    val opticalScale: Float
        get() = when (this) {
            RoundedSquare, Circle -> 0.92f
            Clover -> 0.96f
            Burst -> 1f
        }
}

/** Arrondi du carré : un tiers du côté environ (44 → 15, 104 → 35, 132 → 44, 36 → 12). */
private const val SQUARE_CORNER_FRACTION = 0.335f

/** La forme Compose de [kind] pour une boîte de [size] (le carré a besoin de la taille pour son arrondi). */
@Composable
fun IconShape.toShape(size: Dp): Shape = when (this) {
    IconShape.RoundedSquare -> RoundedCornerShape(size * SQUARE_CORNER_FRACTION)
    IconShape.Clover -> MaterialShapes.Clover4Leaf.toShape()
    IconShape.Burst -> MaterialShapes.Burst.toShape()
    IconShape.Circle -> CircleShape
}

/**
 * Forme, angle, rotation et icône d'un type de stockage : la seule définition, utilisée partout où un stockage ou un
 * job montre son badge (SPEC §5.3, 10.A Q3–Q5).
 *
 * @property spinMs période de rotation quand le badge tourne (cartes de job et de stockage), 0 si la forme est
 *   invariante par rotation (cercle).
 */
@Immutable
data class ShapeSpec(
    val shape: IconShape,
    val icon: String,
    val angle: Float = 0f,
    val spinMs: Int = 0,
    val reverse: Boolean = false,
)

fun StorageType.shapeSpec(): ShapeSpec = when (this) {
    StorageType.PHONE -> ShapeSpec(IconShape.RoundedSquare, Sym.Smartphone, angle = -10f, spinMs = 24_000, reverse = true)
    StorageType.SMB -> ShapeSpec(IconShape.RoundedSquare, Sym.Dns, angle = 18f, spinMs = 30_000)
    StorageType.SFTP -> ShapeSpec(IconShape.Clover, Sym.Terminal, spinMs = 40_000, reverse = true)
    StorageType.WEBDAV -> ShapeSpec(IconShape.Burst, Sym.Cloud, spinMs = 30_000)
    // Un cercle qui tourne ne se voit pas : pas de rotation pour FTP.
    StorageType.FTP -> ShapeSpec(IconShape.Circle, Sym.Download)
}

/**
 * Le badge d'un type de stockage, aux couleurs de ce type (forme `accent`, icône `onAccent`).
 *
 * @param size côté de la boîte. Avec [optical], la forme est réduite selon [IconShape.opticalScale] pour que les
 *   quatre formes paraissent de même taille ; sans, elle remplit la boîte (badges 44 de EndpointPair).
 * @param spinning fait tourner la forme (SPEC 10.A Q5 : cartes de job et de stockage) ; fixe ailleurs.
 */
@Composable
fun StorageShapedIcon(
    type: StorageType,
    size: Dp,
    modifier: Modifier = Modifier,
    iconSize: Dp = 24.dp,
    spinning: Boolean = false,
    optical: Boolean = true,
    color: Color = AllSyncTheme.storage[type].accent,
    iconColor: Color = AllSyncTheme.storage[type].onAccent,
) {
    val spec = type.shapeSpec()
    val shapeSize = if (optical) size * spec.shape.opticalScale else size
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        ShapedIcon(
            icon = spec.icon,
            shape = spec.shape.toShape(shapeSize),
            size = shapeSize,
            color = color,
            iconColor = iconColor,
            iconSize = iconSize,
            angle = spec.angle,
            spinMs = if (spinning) spec.spinMs else 0,
            reverse = spec.reverse,
        )
    }
}
