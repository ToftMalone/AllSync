// AllSync, GPL-3.0. Ombres et couleurs selon les maquettes Direction A (Job, EnCours, Nouveau1).
package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.dropShadow
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.shadow.Shadow
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.Side
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncDirection
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Shadows
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import java.util.Locale

/** Ce qu'une carte de EndpointPair montre d'un bout du job. Les textes sont déjà formatés par l'écran. */
@Immutable
data class EndpointInfo(
    val type: StorageType,
    /** « Téléphone », « NAS · SMB », « Nextcloud ». */
    val title: String,
    /** « /DCIM/Camera ». */
    val path: String,
    /** Seconde ligne sous le chemin (« 1 248 fichiers · 3,4 Go »), Synchro en cours seulement. */
    val detail: String? = null,
) {
    companion object {
        /** Le bout [path] de [storage], titré du nom du stockage. */
        fun of(storage: Storage, path: String, detail: String? = null) = EndpointInfo(storage.type, storage.name, path, detail)
    }
}

/** Sens de la flèche centrale : `arrow_forward` ou `swap_horiz`. */
enum class PairDirection { OneWay, TwoWay }

fun SyncMethod.pairDirection(): PairDirection =
    if (direction == SyncDirection.TwoWay) PairDirection.TwoWay else PairDirection.OneWay

/** Horizontal : Détail du job et Synchro en cours. Vertical : Nouveau job 1, avec « Parcourir » et « Inverser ». */
enum class PairLayout { Horizontal, Vertical }

/**
 * La source et la destination d'un job, deux cartes jointes aux couleurs du type de stockage de chaque côté.
 *
 * En horizontal, [source] et [dest] sont obligatoires. En vertical, une carte sans bout choisi ([source] ou [dest] null) reste neutre et montre « Aucun dossier choisi ».
 *
 * @param onSwap bouton « Inverser source et destination » (vertical seulement), absent si null.
 * @param onBrowse bouton « Parcourir » de chaque carte (vertical seulement), absent si null.
 */
@Composable
fun EndpointPair(
    source: EndpointInfo?,
    dest: EndpointInfo?,
    direction: PairDirection,
    layout: PairLayout,
    modifier: Modifier = Modifier,
    onSwap: (() -> Unit)? = null,
    onBrowse: ((Side) -> Unit)? = null,
) = when (layout) {
    PairLayout.Horizontal -> HorizontalPair(requireNotNull(source), requireNotNull(dest), direction, modifier)
    PairLayout.Vertical -> VerticalPair(source, dest, modifier, onSwap, onBrowse)
}

@Composable
private fun HorizontalPair(source: EndpointInfo, dest: EndpointInfo, direction: PairDirection, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Comme les maquettes (flex: 1 sur des cartes de padding différent) : la place libre est partagée à parts
        // égales après les paddings, donc la destination (34 + 12) est 14 dp plus large que la source (16 + 16).
        val sourceWidth = (maxWidth - 4.dp - 14.dp) / 2
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // 148 dp (Détail du job), 168 avec la ligne de détail (Synchro en cours).
            val minHeight = if (source.detail != null || dest.detail != null) 168.dp else 148.dp
            val card = Modifier.fillMaxHeight().heightIn(min = minHeight)
            HorizontalCard(
                Side.Local, source, RoundedCornerShape(28.dp, 6.dp, 6.dp, 28.dp), PaddingValues(16.dp),
                card.width(sourceWidth),
            )
            HorizontalCard(
                Side.Remote, dest, RoundedCornerShape(6.dp, 28.dp, 28.dp, 6.dp),
                PaddingValues(start = 34.dp, top = 16.dp, end = 12.dp, bottom = 16.dp), card.weight(1f),
            )
        }
        val (icon, label) = when (direction) {
            PairDirection.OneWay -> Sym.ArrowForward to R.string.contenu_endpoint_one_way
            PairDirection.TwoWay -> Sym.SwapHoriz to R.string.contenu_endpoint_two_way
        }
        RoundPuck(icon, stringResource(label), 48.dp, onClick = null)
    }
}

@Composable
private fun HorizontalCard(side: Side, info: EndpointInfo, shape: Shape, padding: PaddingValues, modifier: Modifier) {
    val roles = AllSyncTheme.storage[info.type]
    CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
        Column(modifier.clip(shape).background(roles.container).padding(padding)) {
            StorageShapedIcon(info.type, 44.dp, optical = false, color = roles.accent, iconColor = roles.onAccent)
            Overline(side, Modifier.padding(top = 12.dp))
            Text(info.title, Modifier.padding(top = 2.dp), style = rf(17, 22, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(info.path, Modifier.padding(top = 2.dp), style = rf(13, 18), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (info.detail != null) Text(info.detail, style = rf(13, 18), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun VerticalPair(
    source: EndpointInfo?,
    dest: EndpointInfo?,
    modifier: Modifier,
    onSwap: (() -> Unit)?,
    onBrowse: ((Side) -> Unit)?,
) {
    Box(modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            VerticalCard(
                Side.Local, source, RoundedCornerShape(28.dp, 28.dp, 6.dp, 6.dp),
                PaddingValues(start = 20.dp, top = 16.dp, end = 16.dp, bottom = 16.dp), onBrowse,
            )
            VerticalCard(
                Side.Remote, dest, RoundedCornerShape(6.dp, 6.dp, 28.dp, 28.dp),
                PaddingValues(start = 20.dp, top = 22.dp, end = 16.dp, bottom = 16.dp), onBrowse,
            )
        }
        if (onSwap != null) {
            val haptics = AllSyncTheme.haptics
            // Centré sur la jointure de 4 dp : 132 + 2 − 22.
            RoundPuck(
                Sym.SwapVert, stringResource(R.string.contenu_endpoint_swap), 44.dp,
                onClick = { haptics.tick(); onSwap() },
                modifier = Modifier.align(Alignment.TopCenter).offset(y = 112.dp),
            )
        }
    }
}

@Composable
private fun VerticalCard(side: Side, info: EndpointInfo?, shape: Shape, padding: PaddingValues, onBrowse: ((Side) -> Unit)?) {
    val roles = info?.let { AllSyncTheme.storage[it.type] }
    val bg = roles?.container ?: cs.surfaceContainerHigh
    val fg = roles?.onContainer ?: cs.onSurface
    CompositionLocalProvider(LocalContentColor provides fg) {
        Column(
            Modifier.fillMaxWidth().height(132.dp).clip(shape).background(bg).padding(padding),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (info != null && roles != null) {
                    StorageShapedIcon(info.type, 44.dp, optical = false, color = roles.accent, iconColor = roles.onAccent)
                } else {
                    ShapedIcon(
                        Sym.Folder, RoundedCornerShape(15.dp), 44.dp, cs.surfaceContainerHighest, cs.onSurfaceVariant, 24.dp,
                    )
                }
                Column {
                    Overline(side)
                    Text(
                        info?.title ?: stringResource(R.string.contenu_endpoint_none),
                        style = rf(17, 22, 600), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    info?.path.orEmpty(), Modifier.weight(1f), style = rf(14, 20, 500),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (onBrowse != null) {
                    Box(
                        Modifier
                            .height(40.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(cs.surfaceContainerLowest)
                            .clickable(role = Role.Button) { onBrowse(side) }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(stringResource(R.string.contenu_endpoint_browse), style = rf(13, 18, 600), color = fg) }
                }
            }
        }
    }
}

/** « SOURCE » / « DESTINATION » en petites capitales espacées. */
@Composable
private fun Overline(side: Side, modifier: Modifier = Modifier) {
    val label = stringResource(if (side == Side.Local) R.string.contenu_endpoint_source else R.string.contenu_endpoint_destination)
    Text(label.uppercase(Locale.FRENCH), modifier, style = rf(12, 16, 600, tracking = 0.4f), maxLines = 1)
}

/** Pastille ronde couleur du fond, posée à cheval sur les deux cartes (ombre 0 2 8 à 18 %). */
@Composable
private fun RoundPuck(icon: String, label: String, size: Dp, onClick: (() -> Unit)?, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .dropShadow(CircleShape, Shadow(radius = 8.dp, color = Shadows.Chip, offset = DpOffset(0.dp, 2.dp)))
            .clip(CircleShape)
            .background(cs.surface)
            .then(
                if (onClick != null) Modifier.clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
                else Modifier,
            )
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Symbol(icon, tint = cs.primary, description = null) }
}
