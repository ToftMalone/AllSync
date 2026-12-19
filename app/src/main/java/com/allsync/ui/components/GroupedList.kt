// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.components

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * Les coins d'une ligne d'un groupe (« liste segmentée ») : arrondis [outer] en haut de la première ligne et en bas de
 * la dernière, [inner] partout ailleurs.
 */
fun groupShape(index: Int, count: Int, outer: Dp = 24.dp, inner: Dp = 8.dp): Shape = when {
    count == 1 -> RoundedCornerShape(outer)
    index == 0 -> RoundedCornerShape(outer, outer, inner, inner)
    index == count - 1 -> RoundedCornerShape(inner, inner, outer, outer)
    else -> RoundedCornerShape(inner)
}

/**
 * Un groupe de lignes espacées de 2 dp. [containered] : posé dans un conteneur `surfaceContainer` arrondi à 28 dp
 * avec 4 dp de marge (Réglages, Nouveau job, Détail du job) ; sinon les lignes sont nues (Historique, Dossier…).
 */
@Composable
fun GroupedList(
    modifier: Modifier = Modifier,
    containered: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val container = if (containered) {
        Modifier.clip(RoundedCornerShape(28.dp)).background(cs.surfaceContainer).padding(4.dp)
    } else Modifier
    Column(modifier.fillMaxWidth().then(container), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
}

/**
 * Une ligne d'un groupe : icône, titre et sous-titre, élément de fin. Valeurs par défaut = ligne de réglage blanche
 * 24/8 de hauteur 64. Lignes nues : `bg = cs.surfaceContainerLow, outer = 20.dp, inner = 6.dp`.
 *
 * Le texte prend [contentColor], le sous-titre [subtitleColor] ; [leading] et [trailing] héritent de [contentColor]
 * par `LocalContentColor`.
 */
@Composable
fun GroupedRow(
    index: Int,
    count: Int,
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    height: Dp = 64.dp,
    bg: Color = cs.surfaceContainerLowest,
    contentColor: Color = cs.onSurface,
    subtitleColor: Color = cs.onSurfaceVariant,
    outer: Dp = 24.dp,
    inner: Dp = 8.dp,
    contentPadding: PaddingValues = PaddingValues(start = 16.dp, end = 12.dp),
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
) {
    RowFrame(
        modifier
            .clip(groupShape(index, count, outer, inner))
            .background(bg)
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier),
        height, contentColor, contentPadding,
    ) {
        if (leading != null) leading()
        RowTexts(title, subtitle, subtitleColor, Modifier.weight(1f))
        if (trailing != null) trailing()
    }
}

/** Icône de début d'une ligne de réglage : 24 dp, `primary`. */
@Composable
fun GroupedRowIcon(name: String, tint: Color = cs.primary) = Symbol(name, size = 24.dp, tint = tint, description = null)

/** Chevron de fin d'une ligne qui ouvre une page. */
@Composable
fun RowChevron() = Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant, description = null)

/** Valeur de fin d'une ligne (« Système », « Jamais »). */
@Composable
fun RowValue(text: String) = Text(text, style = rf(13, 18), color = cs.onSurfaceVariant, maxLines = 1)

/** Ligne à interrupteur : toute la ligne bascule, l'interrupteur M3 par défaut suit. */
@Composable
fun GroupedSwitchRow(
    index: Int,
    count: Int,
    icon: String,
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    height: Dp = 64.dp,
    enabled: Boolean = true,
) {
    val haptics = AllSyncTheme.haptics
    RowFrame(
        modifier
            .clip(groupShape(index, count))
            .background(cs.surfaceContainerLowest)
            .toggleable(checked, enabled, Role.Switch) { haptics.segment(); onCheckedChange(it) },
        height, cs.onSurface, PaddingValues(start = 16.dp, end = 12.dp),
    ) {
        GroupedRowIcon(icon)
        RowTexts(title, subtitle, cs.onSurfaceVariant, Modifier.weight(1f))
        // La ligne porte l'action et sa sémantique : l'interrupteur n'est qu'un témoin.
        Switch(checked, onCheckedChange = null, enabled = enabled)
    }
}

/**
 * Ligne d'un choix exclusif (Nouveau job 2, « Mode ») : sélectionnée, fond `primaryContainer` et textes
 * `onPrimaryContainer` (sous-titre compris), anneau `primary` et point de 10 dp ; sinon blanche, anneau
 * `onSurfaceVariant`. Les couleurs passent en 250 ms emphasized.
 */
@Composable
fun GroupedRadioRow(
    index: Int,
    count: Int,
    icon: String,
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    height: Dp = 64.dp,
) {
    val haptics = AllSyncTheme.haptics
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (selected) cs.primaryContainer else cs.surfaceContainerLowest, spec, label = "radioBg")
    val fg by animateColorAsState(if (selected) cs.onPrimaryContainer else cs.onSurface, spec, label = "radioFg")
    val sub by animateColorAsState(if (selected) cs.onPrimaryContainer else cs.onSurfaceVariant, spec, label = "radioSub")
    val iconTint by animateColorAsState(if (selected) cs.onPrimaryContainer else cs.primary, spec, label = "radioIcon")
    val ring by animateColorAsState(if (selected) cs.primary else cs.onSurfaceVariant, spec, label = "radioRing")
    val dot by animateDpAsState(if (selected) 10.dp else 0.dp, Motion.standard(), label = "radioDot")
    RowFrame(
        modifier
            .clip(groupShape(index, count))
            .background(bg)
            .selectable(selected, role = Role.RadioButton) {
                if (!selected) haptics.segment()
                onSelect()
            },
        height, fg, PaddingValues(horizontal = 16.dp),
    ) {
        GroupedRowIcon(icon, iconTint)
        RowTexts(title, subtitle, sub, Modifier.weight(1f))
        Box(Modifier.size(20.dp).border(2.dp, ring, CircleShape), contentAlignment = Alignment.Center) {
            Box(Modifier.size(dot).clip(CircleShape).background(cs.primary))
        }
    }
}

@Composable
private fun RowFrame(
    modifier: Modifier,
    height: Dp,
    contentColor: Color,
    contentPadding: PaddingValues,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Row(
            modifier.fillMaxWidth().heightIn(min = height).padding(contentPadding),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            content = content,
        )
    }
}

@Composable
private fun RowTexts(title: String, subtitle: String?, subtitleColor: Color, modifier: Modifier) {
    Column(modifier.padding(vertical = 8.dp)) {
        Text(title, style = rf(14, 20, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (subtitle != null) {
            Text(subtitle, style = rf(12, 16), color = subtitleColor, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
