package com.allsync.ui.screens.config

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.DashedAddTile
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StatusBadge
import com.allsync.ui.components.StorageShapedIcon
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.rise
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.formatBytes
import com.allsync.util.formatCount

/**
 * Stockages, onglet (maquette `Stockages.dc.html`) : en-tête « N connexions · M joignables » et bouton « Ajouter »,
 * puis une carte par stockage aux couleurs de son type (badge à forme qui tourne, SPEC 10.A Q5), barre de capacité
 * quand l'espace libre est connu, pastille d'état. Toucher une carte réseau ouvre sa modification.
 */
@Composable
fun StockagesScreen(vm: MainViewModel, nav: Navigator) {
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val haptics = AllSyncTheme.haptics
    val reachable = storages.count { it.status == StorageStatus.Online }
    val sep = stringResource(R.string.cfg_separator)
    // À l'ouverture : joignabilité des stockages réseau et espace libre du téléphone (au plus une fois par minute).
    LaunchedEffect(Unit) { vm.refreshStorages() }

    PageColumn {
        PageHeader.Tab(
            title = stringResource(R.string.screen_stockages),
            subtitle = pluralStringResource(R.plurals.cfg_storages_count, storages.size, formatCount(storages.size)) +
                sep + pluralStringResource(R.plurals.cfg_storages_reachable, reachable, formatCount(reachable)),
        ) {
            AddButton { haptics.tick(); nav.open(Screen.AjoutStockage()) }
        }

        Column(Modifier.padding(top = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            storages.forEachIndexed { i, storage ->
                key(storage.id) {
                    StorageCard(
                        storage,
                        Modifier.rise(i),
                        onClick = if (storage.isPhone) null else {
                            { nav.open(Screen.AjoutStockage(editStorageId = storage.id)) }
                        },
                    )
                }
            }
            // État vide : seul le téléphone est là.
            if (storages.none { it.type.isRemote }) {
                DashedAddTile(
                    title = stringResource(R.string.cfg_storages_add_tile),
                    subtitle = stringResource(R.string.cfg_storages_add_tile_hint),
                    onClick = { nav.open(Screen.AjoutStockage()) },
                    modifier = Modifier.rise(storages.size),
                )
            }
        }
    }
}

/** Bouton plein « Ajouter » de l'en-tête : 48 dp, padding 12 / 18, rayon 24, `add` 20 à 6 dp d'un texte 14/600. */
@Composable
private fun AddButton(onClick: () -> Unit) {
    Row(
        Modifier
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.primary)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(start = 12.dp, end = 18.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Symbol(Sym.Add, size = 20.dp, tint = cs.onPrimary, description = null)
        Text(stringResource(R.string.cfg_storages_add), style = rf(14, 20, 600), color = cs.onPrimary, maxLines = 1)
    }
}

/**
 * Carte d'un stockage : padding 14 / 16, rayon 28, écart 14, fond = container de son type ; hors ligne, elle passe
 * en neutre (`surfaceContainerHigh`, forme `outlineVariant`, icône et détail `onSurfaceVariant`) comme la carte
 * « Débranchée » de la maquette.
 */
@Composable
private fun StorageCard(storage: Storage, modifier: Modifier, onClick: (() -> Unit)?) {
    val roles = AllSyncTheme.storage[storage.type]
    val offline = storage.status == StorageStatus.Offline
    val bg = if (offline) cs.surfaceContainerHigh else roles.container
    val fg = if (offline) cs.onSurface else roles.onContainer
    val editLabel = stringResource(R.string.cfg_storages_edit, storage.name)
    CompositionLocalProvider(LocalContentColor provides fg) {
        Row(
            modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .background(bg)
                .then(
                    if (onClick != null) {
                        Modifier
                            .clickable(role = Role.Button, onClick = onClick)
                            .semantics { contentDescription = editLabel }
                    } else Modifier,
                )
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (offline) {
                StorageShapedIcon(
                    storage.type, 48.dp, spinning = false,
                    color = cs.outlineVariant, iconColor = cs.onSurfaceVariant,
                )
            } else {
                StorageShapedIcon(storage.type, 48.dp, spinning = true)
            }
            Column(Modifier.weight(1f)) {
                Text(storage.name, style = rf(16, 22, 600), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    storageDetail(storage),
                    style = rf(12, 16),
                    color = if (offline) cs.onSurfaceVariant else fg,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val used = storage.usedFraction
                if (used != null && !offline) CapacityBar(used, roles.track, roles.accent)
            }
            when {
                storage.isPhone -> Unit
                storage.status == StorageStatus.Online ->
                    StatusBadge(stringResource(R.string.cfg_storages_online), dot = AllSyncTheme.storage.good)
                offline -> StatusBadge(stringResource(R.string.cfg_storages_offline), offline = true)
                storage.status == StorageStatus.AuthError ->
                    StatusBadge(stringResource(R.string.dash_auth_error), dot = cs.error)
                storage.status == StorageStatus.IdentityUnknown ->
                    StatusBadge(stringResource(R.string.cfg_storages_identity_unknown), dot = AllSyncTheme.storage.warning.accent)
                else -> StatusBadge(stringResource(R.string.cfg_storages_unknown), offline = true)
            }
        }
    }
}

/** Barre de capacité : 6 dp sous le détail, 4 dp de haut, rayon 2 ; la part occupée suit `Motion.standard()`. */
@Composable
private fun CapacityBar(fraction: Float, track: Color, fill: Color) {
    val f by animateFloatAsState(fraction, Motion.standard(), label = "capacity")
    Box(
        Modifier
            .padding(top = 6.dp)
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(track),
    ) {
        Box(Modifier.fillMaxWidth(f).fillMaxHeight().clip(RoundedCornerShape(2.dp)).background(fill))
    }
}

/**
 * Le détail d'une carte : « Stockage interne · 41 Go libres », « SMB · 2,1 To libres », « SFTP · port 22 · clé SSH »,
 * « WebDAV · HTTPS », et hors ligne « FTPS · vu il y a 3 jours ».
 */
@Composable
private fun storageDetail(s: Storage): String {
    val sep = stringResource(R.string.cfg_separator)
    val proto = protocolLabel(s)
    val free = s.freeBytes?.let { stringResource(R.string.cfg_storages_free, formatBytes(it)) }
    val parts: List<String?> = when {
        s.status == StorageStatus.Offline -> listOf(
            proto,
            s.lastSeenAt?.let { stringResource(R.string.cfg_storages_seen, relativeAgo(it)) }
                ?: stringResource(R.string.cfg_storages_never_seen),
        )
        s.isPhone || free != null -> listOf(proto, free)
        else -> when (s.type) {
            StorageType.WEBDAV -> listOf(
                proto, stringResource(if (s.secure) R.string.cfg_storages_https else R.string.cfg_storages_http),
            )
            StorageType.SFTP -> listOf(
                proto,
                s.port?.let { stringResource(R.string.cfg_storages_port, it) },
                stringResource(if (s.auth == StorageAuth.SshKey) R.string.cfg_storages_ssh_key else R.string.cfg_storages_password),
            )
            else -> listOf(proto, s.port?.let { stringResource(R.string.cfg_storages_port, it) })
        }
    }
    return parts.filterNotNull().joinToString(sep)
}
