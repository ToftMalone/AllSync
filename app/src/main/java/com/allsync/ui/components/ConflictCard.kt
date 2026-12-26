// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileKind
import com.allsync.data.model.FileVersion
import com.allsync.data.model.Side
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import com.allsync.util.formatBytes
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Nom et couleur d'accent d'un côté du job, tels que les montre une carte de conflit (« Téléphone », #3A5BA9). */
data class ConflictSide(val name: String, val accent: Color)

/**
 * Un conflit à trancher (Analyse). Replié : ligne de 64 dp avec la puce « À trancher ». Déplié : les deux versions
 * côte à côte et le groupe connecté « Version à garder » (source, destination, les deux). Le dépliage reprend
 * `AppearSection` d'ART (expandVertically + fondu).
 *
 * @param onToggle touche la carte : la déplie ou la replie.
 */
@Composable
fun ConflictCard(
    conflict: Conflict,
    source: ConflictSide,
    destination: ConflictSide,
    expanded: Boolean,
    onToggle: () -> Unit,
    onChoose: (ConflictChoice) -> Unit,
    modifier: Modifier = Modifier,
) {
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (expanded) cs.surfaceContainer else cs.surfaceContainerLow, spec, label = "conflictBg")
    val radius by animateDpAsState(if (expanded) 28.dp else 20.dp, Motion.standard(), label = "conflictRadius")
    val pad by animateDpAsState(if (expanded) 16.dp else 12.dp, Motion.standard(), label = "conflictPad")
    val thumb by animateDpAsState(if (expanded) 44.dp else 40.dp, Motion.standard(), label = "conflictThumb")
    val thumbRadius by animateDpAsState(if (expanded) 14.dp else 12.dp, Motion.standard(), label = "conflictThumbR")
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .clickable(onClick = onToggle)
            .padding(pad),
    ) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = 40.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(
                Modifier.size(thumb).clip(RoundedCornerShape(thumbRadius)).background(cs.errorContainer),
                contentAlignment = Alignment.Center,
            ) { Symbol(conflict.kind.icon(), size = if (expanded) 24.dp else 20.dp, filled = true, tint = cs.onErrorContainer, description = null) }
            Column(Modifier.weight(1f)) {
                Text(
                    conflict.fileName, style = if (expanded) rf(15, 20, 600) else rf(14, 20, 600),
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    reasonText(conflict.reason, destination.name), style = rf(12, 16), color = cs.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
            AnimatedVisibility(!expanded, enter = fadeIn(), exit = fadeOut()) { StateChip(conflict, source, destination) }
        }
        AnimatedVisibility(expanded, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column {
                Row(
                    Modifier.padding(top = 12.dp).height(IntrinsicSize.Min),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val newer = conflict.newerSide
                    val date = versionDateFormat(conflict, AppClock.now())
                    VersionCard(source, conflict.local, date, newer == Side.Local, Modifier.weight(1f).fillMaxHeight())
                    VersionCard(destination, conflict.remote, date, newer == Side.Remote, Modifier.weight(1f).fillMaxHeight())
                }
                ChoiceGroup(conflict, source.name, destination.name, onChoose, Modifier.padding(top = 12.dp))
            }
        }
    }
}

private val VersionDate = DateTimeFormatter.ofPattern("d MMM, HH:mm", Locale.FRENCH)
private val VersionDateYear = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm", Locale.FRENCH)

/** « 18 déc., 14:02 », ou « 18 déc. 2025, 14:02 » sur les deux versions dès que l'une n'est pas de cette année. */
internal fun versionDateFormat(conflict: Conflict, now: LocalDateTime): DateTimeFormatter =
    if (listOfNotNull(conflict.local, conflict.remote).all { it.modifiedAt.year == now.year }) VersionDate else VersionDateYear

private fun FileKind.icon(): String = when (this) {
    FileKind.Image -> Sym.Image
    FileKind.Video -> Sym.Videocam
    FileKind.Audio -> Sym.MusicNote
    FileKind.Document -> Sym.Description
    FileKind.Other -> Sym.Draft
}

@Composable
private fun reasonText(reason: ConflictReason, destinationName: String): String = when (reason) {
    ConflictReason.ModifiedBothSides -> stringResource(R.string.contenu_conflict_modified_both)
    ConflictReason.RenamedOnDestination -> stringResource(R.string.contenu_conflict_renamed, storageRef(destinationName))
    ConflictReason.DeletedOnOneSide -> stringResource(R.string.contenu_conflict_deleted)
}

/** « À trancher » tant que rien n'est choisi, puis la version gardée, ou « Supprimer » si c'est celle qui n'existe plus. */
@Composable
private fun StateChip(conflict: Conflict, source: ConflictSide, destination: ConflictSide) {
    val choice = conflict.choice
    val (text, bg, fg) = if (conflict.deletesWith(choice)) {
        Triple(stringResource(R.string.contenu_conflict_delete), cs.errorContainer, cs.onErrorContainer)
    } else when (choice) {
        null -> Triple(stringResource(R.string.contenu_conflict_unresolved), cs.errorContainer, cs.onErrorContainer)
        ConflictChoice.Local -> Triple(source.name, cs.surfaceContainerLowest, cs.onSurface)
        ConflictChoice.Remote -> Triple(destination.name, cs.surfaceContainerLowest, cs.onSurface)
        ConflictChoice.Both -> Triple(stringResource(R.string.contenu_conflict_keep_both), cs.surfaceContainerLowest, cs.onSurface)
    }
    StatusBadge(text, icon = if (choice != null) Sym.Check else null, bg = bg, fg = fg)
}

@Composable
private fun VersionCard(side: ConflictSide, version: FileVersion?, date: DateTimeFormatter, newer: Boolean, modifier: Modifier) {
    Column(
        modifier
            .clip(RoundedCornerShape(16.dp))
            .background(cs.surfaceContainerLowest)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(side.name, style = rf(12, 16, 700), color = side.accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (version == null) {
            Text(stringResource(R.string.contenu_conflict_missing), style = rf(13, 18), color = cs.onSurface)
        } else {
            Text(version.modifiedAt.format(date), style = rf(13, 18), color = cs.onSurface)
            val size = formatBytes(version.sizeBytes)
            Text(
                if (newer) stringResource(R.string.contenu_conflict_newer, size) else size,
                style = rf(13, 18), color = cs.onSurface,
            )
        }
    }
}

/**
 * Groupe connecté « Version à garder » : trois boutons de 44 dp joints par 2 dp, coins 22 aux extrémités. Le côté où le
 * fichier a été supprimé s'appelle « Supprimer », en rouge : c'est ce que le choisir fait à l'autre version.
 */
@Composable
private fun ChoiceGroup(
    conflict: Conflict,
    sourceName: String,
    destinationName: String,
    onChoose: (ConflictChoice) -> Unit,
    modifier: Modifier,
) {
    val groupLabel = stringResource(R.string.contenu_conflict_choice_group)
    Row(
        modifier.fillMaxWidth().selectableGroup().semantics { contentDescription = groupLabel },
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        val options = listOf(
            ConflictChoice.Local to sourceName,
            ConflictChoice.Remote to destinationName,
            ConflictChoice.Both to stringResource(R.string.contenu_conflict_keep_both),
        )
        options.forEachIndexed { i, (option, label) ->
            val deletes = conflict.deletesWith(option)
            ChoiceButton(
                if (deletes) stringResource(R.string.contenu_conflict_delete) else label,
                conflict.choice == option, deletes, connectedShape(i, options.size), Modifier.weight(1f),
            ) { onChoose(option) }
        }
    }
}

private fun connectedShape(index: Int, count: Int): Shape = when (index) {
    0 -> RoundedCornerShape(22.dp, 6.dp, 6.dp, 22.dp)
    count - 1 -> RoundedCornerShape(6.dp, 22.dp, 22.dp, 6.dp)
    else -> RoundedCornerShape(6.dp)
}

@Composable
private fun ChoiceButton(label: String, selected: Boolean, deletes: Boolean, shape: Shape, modifier: Modifier, onClick: () -> Unit) {
    val haptics = AllSyncTheme.haptics
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (!selected) cs.surfaceContainerLowest else if (deletes) cs.error else cs.primary, spec, label = "choiceBg")
    val fg by animateColorAsState(
        when {
            deletes -> if (selected) cs.onError else cs.error
            selected -> cs.onPrimary
            else -> cs.onSurface
        },
        spec, label = "choiceFg",
    )
    Box(
        modifier
            .height(44.dp)
            .clip(shape)
            .background(bg)
            .selectable(selected, role = Role.RadioButton) {
                if (!selected) haptics.segment()
                onClick()
            }
            .padding(horizontal = 8.dp),
        contentAlignment = Alignment.Center,
    ) { Text(label, style = rf(13, 18, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis) }
}
