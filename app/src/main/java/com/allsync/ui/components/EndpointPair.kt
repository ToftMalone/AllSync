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

/** Sens de la flèche centrale, qui vient de la méthode du job : `arrow_forward`, `arrow_back` ou `swap_horiz`. */
enum class PairDirection {
    /** Du téléphone (à gauche) vers le dossier distant (à droite). */
    Send,

    /** Du dossier distant vers le téléphone. */
    Receive,
    TwoWay,
}

fun SyncMethod.pairDirection(): PairDirection = when (direction) {
    SyncDirection.TwoWay -> PairDirection.TwoWay
    SyncDirection.Send -> PairDirection.Send
    SyncDirection.Receive -> PairDirection.Receive
}

/** Horizontal : Détail du job et Synchro en cours. Vertical : Nouveau job 1, avec « Parcourir ». */
enum class PairLayout { Horizontal, Vertical }

/**
 * Le dossier distant et le dossier local d'un job, deux cartes jointes aux couleurs du type de stockage de chaque côté.
 *
 * En horizontal, le téléphone est à gauche et le distant à droite (les deux sont obligatoires) ; la pastille centrale
 * dit le sens de la méthode ([direction]). En vertical (Nouveau job 1), le distant est en haut et le local en dessous,
 * sans pastille : le sens se choisit avec la méthode, à l'étape 2. Une carte sans dossier choisi ([remote] ou [local]
 * null) reste neutre et montre « Aucun dossier choisi ».
 *
 * @param onBrowse bouton « Parcourir » de chaque carte (vertical seulement), absent si null.
 */
@Composable
fun EndpointPair(
    remote: EndpointInfo?,
    local: EndpointInfo?,
    direction: PairDirection,
    layout: PairLayout,
    modifier: Modifier = Modifier,
    onBrowse: ((Side) -> Unit)? = null,
) = when (layout) {
    PairLayout.Horizontal -> HorizontalPair(requireNotNull(local), requireNotNull(remote), direction, modifier)
    PairLayout.Vertical -> VerticalPair(remote, local, modifier, onBrowse)
}

@Composable
private fun HorizontalPair(local: EndpointInfo, remote: EndpointInfo, direction: PairDirection, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        // Comme les maquettes (flex: 1 sur des cartes de padding différent) : la place libre est partagée à parts
        // égales après les paddings, donc la carte de droite (34 + 12) est 14 dp plus large que celle de gauche (16 + 16).
        val leftWidth = (maxWidth - 4.dp - 14.dp) / 2
        Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // 148 dp (Détail du job), 168 avec la ligne de détail (Synchro en cours).
            val minHeight = if (local.detail != null || remote.detail != null) 168.dp else 148.dp
            val card = Modifier.fillMaxHeight().heightIn(min = minHeight)
            HorizontalCard(
                Side.Local, local, RoundedCornerShape(28.dp, 6.dp, 6.dp, 28.dp), PaddingValues(16.dp),
                card.width(leftWidth),
            )
            HorizontalCard(
                Side.Remote, remote, RoundedCornerShape(6.dp, 28.dp, 28.dp, 6.dp),
                PaddingValues(start = 34.dp, top = 16.dp, end = 12.dp, bottom = 16.dp), card.weight(1f),
            )
        }
        val (icon, label) = when (direction) {
            PairDirection.Send -> Sym.ArrowForward to R.string.contenu_endpoint_send
            PairDirection.Receive -> Sym.ArrowBack to R.string.contenu_endpoint_receive
            PairDirection.TwoWay -> Sym.SwapHoriz to R.string.contenu_endpoint_two_way
        }
        RoundPuck(icon, stringResource(label), 48.dp)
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
private fun VerticalPair(remote: EndpointInfo?, local: EndpointInfo?, modifier: Modifier, onBrowse: ((Side) -> Unit)?) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        VerticalCard(Side.Remote, remote, RoundedCornerShape(28.dp, 28.dp, 6.dp, 6.dp), onBrowse)
        VerticalCard(Side.Local, local, RoundedCornerShape(6.dp, 6.dp, 28.dp, 28.dp), onBrowse)
    }
}

@Composable
private fun VerticalCard(side: Side, info: EndpointInfo?, shape: Shape, onBrowse: ((Side) -> Unit)?) {
    val roles = info?.let { AllSyncTheme.storage[it.type] }
    val bg = roles?.container ?: cs.surfaceContainerHigh
    val fg = roles?.onContainer ?: cs.onSurface
    CompositionLocalProvider(LocalContentColor provides fg) {
        Column(
            // 132 dp, plus avec un grand texte système : le chemin reste alors 12 dp sous le nom.
            Modifier.fillMaxWidth().heightIn(min = 132.dp).clip(shape).background(bg)
                .padding(start = 20.dp, top = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (info != null && roles != null) {
                    StorageShapedIcon(info.type, 44.dp, optical = false, color = roles.accent, iconColor = roles.onAccent)
                } else {
                    // Pas encore de dossier : un serveur en haut, le téléphone en bas, en neutre.
                    ShapedIcon(
                        if (side == Side.Remote) Sym.Dns else Sym.Smartphone, RoundedCornerShape(15.dp), 44.dp,
                        cs.surfaceContainerHighest, cs.onSurfaceVariant, 24.dp,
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
            Row(
                Modifier.padding(top = 12.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    info?.path ?: stringResource(
                        if (side == Side.Remote) R.string.contenu_endpoint_remote_hint else R.string.contenu_endpoint_local_hint,
                    ),
                    Modifier.weight(1f), style = if (info != null) rf(14, 20, 500) else rf(14, 20),
                    color = if (info != null) fg else cs.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (onBrowse != null) {
                    val label = stringResource(R.string.contenu_endpoint_browse)
                    val a11y = stringResource(
                        if (side == Side.Remote) R.string.contenu_endpoint_browse_remote else R.string.contenu_endpoint_browse_local,
                    )
                    Box(
                        Modifier
                            .height(40.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(cs.surfaceContainerLowest)
                            .clickable(role = Role.Button, onClickLabel = a11y) { onBrowse(side) }
                            .semantics { contentDescription = a11y }
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center,
                    ) { Text(label, style = rf(13, 18, 600), color = fg) }
                }
            }
        }
    }
}

/** « DOSSIER DISTANT » / « DOSSIER LOCAL » en petites capitales espacées. */
@Composable
private fun Overline(side: Side, modifier: Modifier = Modifier) {
    val label = stringResource(if (side == Side.Local) R.string.contenu_endpoint_local else R.string.contenu_endpoint_remote)
    Text(label.uppercase(Locale.FRENCH), modifier, style = rf(12, 16, 600, tracking = 0.4f), maxLines = 1)
}

/** Pastille ronde couleur du fond, posée à cheval sur les deux cartes (ombre 0 2 8 à 18 %). */
@Composable
private fun RoundPuck(icon: String, label: String, size: Dp, modifier: Modifier = Modifier) {
    Box(
        modifier
            .size(size)
            .dropShadow(CircleShape, Shadow(radius = 8.dp, color = Shadows.Chip, offset = DpOffset(0.dp, 2.dp)))
            .clip(CircleShape)
            .background(cs.surface)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { Symbol(icon, tint = cs.primary, description = null) }
}
