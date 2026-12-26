// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.StorageType
import com.allsync.ui.theme.AccentRoles
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.formatCount

/** La puce d'état en bas d'une carte de job. Les libellés de temps sont déjà formatés par l'écran. */
@Immutable
sealed interface JobCardStatus {
    /** Dernière synchro réussie : `check` + « il y a 8 min », sur fond blanc. */
    data class Done(val label: String) : JobCardStatus

    /** Synchro en cours : « En cours · 62 % » aux couleurs du stockage, le pourcentage roule ; ou « En pause · 62 % ». */
    data class Running(val percent: Int, val paused: Boolean = false) : JobCardStatus

    /** Conflits à trancher : `warning` + « 2 conflits » sur fond d'erreur. */
    data class Conflicts(val count: Int) : JobCardStatus

    /** Conflits tranchés, pas encore appliqués : « 2 choix à appliquer » sur fond orange, sans icône (état non dessiné). */
    data class ChoicesToApply(val count: Int) : JobCardStatus

    /** Dernière synchro finie avec des fichiers non copiés : `warning` + « 12 non copiés » en rouge sur fond blanc (A2). */
    data class NotCopied(val count: Int) : JobCardStatus

    /** Dernière synchro en échec : `error` + [label] sur fond d'erreur (état non dessiné, calqué sur les conflits). */
    data class Failed(val label: String) : JobCardStatus

    /** Jamais lancé : [label] sur fond blanc, sans icône (état non dessiné). */
    data class Idle(val label: String) : JobCardStatus
}

/**
 * Une carte de job de l'Accueil (base `NetworkCard` d'ART) : badge du stockage distant qui tourne, nom, description
 * sur deux lignes (« DCIM → NAS · SMB\nSauvegarde ») et puce d'état en bas. Couleurs = rôles de [type]
 * (SPEC 10.A Q4 : le côté qui n'est pas le téléphone).
 *
 * Pour la transformation de conteneur et l'entrée échelonnée, l'écran passe dans [modifier]
 * `Modifier.navOrigin(key, roles.container)` et `Modifier.rise(index)`.
 */
@Composable
fun JobCard(
    name: String,
    description: String,
    type: StorageType,
    status: JobCardStatus,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    roles: AccentRoles = AllSyncTheme.storage[type],
) {
    Box(
        modifier
            .heightIn(min = JobCardMinHeight)
            .clip(JobCardShape)
            .background(roles.container)
            .clickable(role = Role.Button, onClick = onClick),
    ) {
        CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
            Column(Modifier.fillMaxSize().padding(16.dp)) {
                Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) {
                    StorageShapedIcon(type, 50.dp, spinning = true, color = roles.accent, iconColor = roles.onAccent)
                }
                Text(
                    name, Modifier.padding(top = 12.dp), style = rf(18, 24, 600),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                // Deux lignes comme la maquette : la première (« Téléphone → Serveur FTP ») s'abrège seule pour ne pas
                // faire disparaître la seconde, la méthode, qui peut passer sur deux lignes (« Réception puis
                // suppression »).
                val lines = description.split('\n')
                Column(Modifier.padding(top = 4.dp)) {
                    lines.forEachIndexed { i, line ->
                        Text(
                            line, style = rf(13, 18),
                            maxLines = if (lines.size == 1 || i > 0) 2 else 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                // « margin-top: auto » de la maquette : 4 dp au moins, pour 196 dp avec deux lignes de description.
                Spacer(Modifier.weight(1f).heightIn(min = 4.dp))
                StatusChip(status, roles)
            }
        }
    }
}

/** Hauteur minimale d'une carte : les deux cartes d'une rangée prennent la hauteur de la plus haute. */
val JobCardMinHeight: Dp = 196.dp

val JobCardShape = RoundedCornerShape(28.dp)

/**
 * La grille de l'Accueil : deux cartes par rangée, espacées de 12 dp, de même hauteur dans une rangée ([TileGrid]).
 * [card] reçoit le modifier de sa place, à compléter puis passer à [JobCard].
 */
@Composable
fun <T> JobGrid(
    items: List<T>,
    modifier: Modifier = Modifier,
    gap: Dp = 12.dp,
    card: @Composable (item: T, index: Int, modifier: Modifier) -> Unit,
) {
    TileGrid(items, modifier, gap, card)
}

@Composable
private fun StatusChip(status: JobCardStatus, roles: AccentRoles) {
    val (bg, fg) = when (status) {
        is JobCardStatus.Done, is JobCardStatus.Idle -> cs.surfaceContainerLowest to roles.onContainer
        is JobCardStatus.NotCopied -> cs.surfaceContainerLowest to cs.error
        is JobCardStatus.Running -> roles.accent to roles.onAccent
        is JobCardStatus.Conflicts, is JobCardStatus.Failed -> cs.error to cs.onError
        is JobCardStatus.ChoicesToApply -> AllSyncTheme.storage.warning.let { it.accent to it.onAccent }
    }
    val icon = when (status) {
        is JobCardStatus.Done -> Sym.Check
        is JobCardStatus.Conflicts, is JobCardStatus.NotCopied -> Sym.Warning
        is JobCardStatus.Failed -> Sym.Error
        // « 2 choix à appliquer » ne tient pas à côté d'une icône dans une demi-largeur : l'orange suffit.
        is JobCardStatus.Running, is JobCardStatus.Idle, is JobCardStatus.ChoicesToApply -> null
    }
    val style = rf(12, 16, 600)
    BadgeRow(bg) {
        if (icon != null) Symbol(icon, size = 16.dp, filled = true, tint = fg, description = null)
        when (status) {
            is JobCardStatus.Done -> ChipText(status.label, fg)
            is JobCardStatus.Idle -> ChipText(status.label, fg)
            is JobCardStatus.Failed -> ChipText(status.label, fg)
            is JobCardStatus.Conflicts ->
                ChipText(pluralStringResource(R.plurals.contenu_conflicts, status.count, status.count), fg)
            is JobCardStatus.ChoicesToApply ->
                ChipText(pluralStringResource(R.plurals.dash_alert_choices, status.count, formatCount(status.count)), fg)
            is JobCardStatus.NotCopied ->
                ChipText(pluralStringResource(R.plurals.dash_not_copied_short, status.count, status.count), fg)
            // Seuls les chiffres qui changent roulent : RollingText apparie les caractères depuis la droite.
            is JobCardStatus.Running ->
                RollingText(
                    stringResource(if (status.paused) R.string.contenu_job_paused else R.string.contenu_job_running, status.percent),
                    style = style, color = fg,
                )
        }
    }
}

@Composable
private fun ChipText(text: String, color: Color) =
    Text(text, style = rf(12, 16, 600), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis)
