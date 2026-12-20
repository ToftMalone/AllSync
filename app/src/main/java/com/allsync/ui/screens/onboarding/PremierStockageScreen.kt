package com.allsync.ui.screens.onboarding

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.rememberLocalNetworkReady
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.PillStyle
import com.allsync.ui.components.StepHeader
import com.allsync.ui.components.StorageShapedIcon
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.TileGrid
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.rise
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/** Les 4 tuiles de type (SPEC 10.A, Q2 : clé USB et carte SD retirées, FTP ajouté), dans l'ordre des stockages. */
private val TypeTiles = listOf(
    Triple(StorageType.SMB, R.string.onb_type_nas, R.string.onb_type_nas_sub),
    Triple(StorageType.SFTP, R.string.onb_type_server, R.string.onb_type_server_sub),
    Triple(StorageType.WEBDAV, R.string.onb_type_cloud, R.string.onb_type_cloud_sub),
    Triple(StorageType.FTP, R.string.onb_type_ftp, R.string.onb_type_ftp_sub),
)

/**
 * Premier stockage (maquette `PremierStockage.dc.html`) : les appareils trouvés sur le réseau local arrivent au fil
 * de la recherche (`discoverDevices`) ; un appareil ou une tuile de type ouvre « Ajouter un stockage » pré-rempli ;
 * « Passer pour l’instant » → Prêt sans stockage.
 *
 * Recherche : la section « Trouvés sur ton Wi-Fi » montre l'indicateur tant qu'elle dure ; finie sans résultat, la
 * section disparaît (état non dessiné, choix prudent).
 */
@Composable
fun PremierStockageScreen(vm: MainViewModel, flow: OnboardingFlow) {
    val haptics = AllSyncTheme.haptics
    var devices by remember { mutableStateOf(emptyList<DiscoveredDevice>()) }
    var searching by remember { mutableStateOf(true) }
    val networkReady = rememberLocalNetworkReady()
    LaunchedEffect(networkReady) {
        if (!networkReady) return@LaunchedEffect
        vm.repository.discoverDevices().collect { devices = it }
        searching = false
    }

    Box(Modifier.fillMaxSize()) {
        OnboardingColumn {
            StepHeader.Onboarding(step = 2, onBack = flow::back)
            StepTitle(stringResource(R.string.onb_storage_title), stringResource(R.string.onb_storage_body))

            AnimatedVisibility(
                visible = searching || devices.isNotEmpty(),
                enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut(),
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SectionLabel(stringResource(R.string.onb_storage_found), Modifier.weight(1f))
                        val searchingLabel = stringResource(R.string.onb_storage_searching)
                        AnimatedVisibility(searching, enter = fadeIn(), exit = fadeOut()) {
                            CircularProgressIndicator(
                                Modifier.size(18.dp).padding(1.5.dp).semantics { contentDescription = searchingLabel },
                                color = cs.primary, strokeWidth = 1.5.dp, trackColor = Color.Transparent,
                            )
                        }
                    }
                    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        devices.forEachIndexed { i, device ->
                            key(device.host) {
                                DeviceRow(device, i, devices.size, Modifier.rise(0)) {
                                    haptics.confirm()
                                    flow.addStorage(device.type, device)
                                }
                            }
                        }
                    }
                }
            }

            SectionLabel(
                stringResource(R.string.onb_storage_or_type),
                Modifier.padding(start = 4.dp, end = 4.dp, top = 20.dp),
            )
            TileGrid(TypeTiles, Modifier.padding(top = 8.dp)) { (type, title, subtitle), i, cell ->
                TypeTile(type, stringResource(title), stringResource(subtitle), cell.rise(i)) {
                    haptics.confirm()
                    flow.addStorage(type)
                }
            }
        }
        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            PillButton(
                stringResource(R.string.onb_skip), onClick = flow::skipStorage, modifier = Modifier.weight(1f),
                style = PillStyle.Outlined,
            )
        }
    }
}

/**
 * Un appareil trouvé : 64 dp, padding 0 12, écart 12, aux couleurs de son type (container / onContainer), groupe
 * 24 / 6 ; badge 40 du type (icône 20), nom 15/20/600, « SMB · 192.168.1.20 » 12/16, `add` 20 en fin.
 */
@Composable
private fun DeviceRow(device: DiscoveredDevice, index: Int, count: Int, modifier: Modifier, onClick: () -> Unit) {
    val roles = AllSyncTheme.storage[device.type]
    CompositionLocalProvider(LocalContentColor provides roles.onContainer) {
        Row(
            modifier
                .fillMaxWidth()
                .height(64.dp)
                .clip(groupShape(index, count, outer = 24.dp, inner = 6.dp))
                .background(roles.container)
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            StorageShapedIcon(device.type, 40.dp, iconSize = 20.dp, optical = false)
            Column(Modifier.weight(1f)) {
                Text(
                    device.name, style = rf(15, 20, 600), color = roles.onContainer,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stringResource(R.string.onb_storage_device_sub, protocolLabel(device.type), device.host),
                    style = rf(12, 16), color = roles.onContainer, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Symbol(Sym.Add, size = 20.dp, tint = roles.onContainer, description = null)
        }
    }
}

/**
 * Une tuile de type : 80 dp, rayon 24, `surfaceContainer`, padding 0 14, écart 12 ; icône 24 de la couleur du type
 * (sans fond), titre 14/20/600, sous-titre 12/16 `onSurfaceVariant`.
 */
@Composable
private fun TypeTile(type: StorageType, title: String, subtitle: String, modifier: Modifier, onClick: () -> Unit) {
    Row(
        modifier
            .height(80.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(cs.surfaceContainer)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Symbol(type.shapeSpec().icon, size = 24.dp, tint = AllSyncTheme.storage[type].accent, description = null)
        Column {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun protocolLabel(type: StorageType): String = stringResource(
    when (type) {
        StorageType.SMB -> R.string.onb_protocol_smb
        StorageType.SFTP -> R.string.onb_protocol_sftp
        StorageType.WEBDAV -> R.string.onb_protocol_webdav
        StorageType.FTP, StorageType.PHONE -> R.string.onb_protocol_ftp
    },
)
