// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.FlowRowScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.StorageType
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * Puce de filtre (ART `AntFilterChip`, mesures de la maquette) : 36 dp, rayon 10, 13/600. Éteinte : bord 1 dp
 * `outlineVariant`, texte `onSurfaceVariant`, padding 14. Allumée : fond [color] / [onColor] (par défaut
 * `primaryContainer`), coche 18 à 6 dp du texte, padding 10 / 14. Le fond change en 200 ms.
 */
@Composable
fun AllSyncFilterChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = cs.primaryContainer,
    onColor: Color = cs.onPrimaryContainer,
) = SelectableChip(text, selected, onClick, modifier, color, onColor, height = 36.dp, radius = 10.dp)

/**
 * Puce d'un stockage (Dossier) : 40 dp, rayon 20, sinon comme [AllSyncFilterChip] ; allumée, elle prend le
 * container de la couleur du [type] (vert pour le NAS…).
 */
@Composable
fun StorageChip(
    text: String,
    type: StorageType,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val roles = AllSyncTheme.storage[type]
    SelectableChip(text, selected, onClick, modifier, roles.container, roles.onContainer, height = 40.dp, radius = 20.dp)
}

@Composable
private fun SelectableChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    color: Color,
    onColor: Color,
    height: Dp,
    radius: Dp,
) {
    val haptics = AllSyncTheme.haptics
    val shape = RoundedCornerShape(radius)
    val spec = tween<Color>(200, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (selected) color else color.copy(alpha = 0f), spec, label = "chipBg")
    val edge by animateColorAsState(if (selected) cs.outlineVariant.copy(alpha = 0f) else cs.outlineVariant, spec, label = "chipEdge")
    val fg = if (selected) onColor else cs.onSurfaceVariant
    Row(
        modifier
            .height(height)
            .clip(shape)
            .background(bg)
            .border(1.dp, edge, shape)
            .selectable(selected = selected, role = Role.Checkbox) { haptics.tick(); onClick() }
            .padding(start = if (selected) 10.dp else 14.dp, end = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (selected) Symbol(Sym.Check, size = 18.dp, tint = onColor, description = null)
        Text(text, style = rf(13, 18, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/**
 * Puce d'un motif (Nouveau job 3) : 36 dp, rayon 10, `surfaceContainerLowest`, 13/600, padding 12 / 6, suivie à 2 dp
 * de son bouton « Retirer » (rond de 28, `close` 16 `onSurfaceVariant`). [selected] : un filtre en cours (« Job : X » de
 * l'Historique), aux couleurs d'une [AllSyncFilterChip] allumée.
 */
@Composable
fun AllSyncInputChip(text: String, onRemove: () -> Unit, modifier: Modifier = Modifier, selected: Boolean = false) {
    val haptics = AllSyncTheme.haptics
    Row(
        modifier
            .height(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) cs.primaryContainer else cs.surfaceContainerLowest)
            .padding(start = 12.dp, end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(
            text, style = rf(13, 18, 600), color = if (selected) cs.onPrimaryContainer else cs.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        Box(
            Modifier.size(28.dp).clip(CircleShape).clickable(role = Role.Button) { haptics.tick(); onRemove() },
            contentAlignment = Alignment.Center,
        ) {
            Symbol(
                Sym.Close, size = 16.dp, tint = if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant,
                description = stringResource(R.string.chrome_remove_item, text),
            )
        }
    }
}

/** Puce « Ajouter » d'une boîte de motifs : 36 dp, rayon 10, transparente, `add` 18 à 4 dp, 13/600 `primary`. */
@Composable
fun AddChip(onClick: () -> Unit, modifier: Modifier = Modifier, text: String = stringResource(R.string.action_add)) {
    val haptics = AllSyncTheme.haptics
    Row(
        modifier
            .height(36.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(role = Role.Button) { haptics.tick(); onClick() }
            .padding(start = 8.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Symbol(Sym.Add, size = 18.dp, tint = cs.primary, description = null)
        Text(text, style = rf(13, 18, 600), color = cs.primary, maxLines = 1)
    }
}

/** Boîte qui range des puces sur plusieurs lignes : rayon 20, `surfaceContainer`, padding 10, écart 6. */
@Composable
fun ChipBox(modifier: Modifier = Modifier, content: @Composable FlowRowScope.() -> Unit) {
    FlowRow(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(cs.surfaceContainer)
            .padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}
