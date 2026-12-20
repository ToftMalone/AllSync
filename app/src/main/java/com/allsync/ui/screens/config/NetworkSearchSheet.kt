package com.allsync.ui.screens.config

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.rememberLocalNetworkReady
import com.allsync.data.model.DiscoveredDevice
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.RowChevron
import com.allsync.ui.components.StorageShapedIcon
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.components.rise
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * « Chercher sur le réseau local » (SPEC §10 Q35) : feuille M3 qui liste les appareils au fil de la recherche, sous
 * un titre 13/20/600 `primary` et sa roue de 18 dp (comme Premier stockage, SPEC 10.A Q22). Les appareils sont des
 * lignes aux couleurs de leur type (coins 24/6, 64 dp) qui montent avec `rise` ; toucher une ligne remplit le
 * formulaire. Sans résultat : un message et « Chercher à nouveau ».
 */
@Composable
internal fun NetworkSearchSheet(vm: MainViewModel, onPick: (DiscoveredDevice) -> Unit, onDismiss: () -> Unit) {
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    var round by remember { mutableIntStateOf(0) }
    var devices by remember { mutableStateOf(emptyList<DiscoveredDevice>()) }
    var running by remember { mutableStateOf(true) }
    val haptics = AllSyncTheme.haptics
    val networkReady = rememberLocalNetworkReady()
    LaunchedEffect(round, networkReady) {
        if (!networkReady) return@LaunchedEffect
        running = true
        devices = emptyList()
        vm.repository.discoverDevices().collect { devices = it }
        running = false
    }
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surface) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
            val runningLabel = stringResource(R.string.cfg_search_running)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConfigSectionTitle(stringResource(R.string.cfg_search_title), cs.primary, top = 0.dp, start = 4.dp)
                if (running) {
                    CircularProgressIndicator(
                        Modifier.size(18.dp).semantics { contentDescription = runningLabel },
                        color = cs.primary, strokeWidth = 2.dp,
                    )
                }
            }
            if (devices.isNotEmpty()) {
                Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    devices.forEachIndexed { i, d ->
                        key(d.host, d.type) {
                            val roles = AllSyncTheme.storage[d.type]
                            GroupedRow(
                                index = i,
                                count = devices.size,
                                title = d.name,
                                subtitle = stringResource(R.string.cfg_search_device_detail, protocolLabel(d.type, d.secure), d.host),
                                modifier = Modifier.rise(i),
                                bg = roles.container,
                                contentColor = roles.onContainer,
                                subtitleColor = roles.onContainer,
                                inner = 6.dp,
                                leading = { StorageShapedIcon(d.type, 40.dp, iconSize = 20.dp) },
                                trailing = { RowChevron() },
                                onClick = { haptics.tick(); onPick(d) },
                            )
                        }
                    }
                }
            } else if (!running) {
                Text(
                    stringResource(R.string.cfg_search_empty),
                    Modifier.fillMaxWidth().padding(top = 16.dp),
                    style = rf(16, 24, 600), color = cs.onSurface, textAlign = TextAlign.Center,
                )
                Text(
                    stringResource(R.string.cfg_search_empty_hint),
                    Modifier.fillMaxWidth().padding(top = 4.dp, start = 8.dp, end = 8.dp),
                    style = rf(14, 20), color = cs.onSurfaceVariant, textAlign = TextAlign.Center,
                )
            }
            if (!running) {
                TextPillButton(
                    stringResource(R.string.cfg_search_again),
                    onClick = { haptics.tick(); round++ },
                    modifier = Modifier.padding(top = 12.dp).align(Alignment.CenterHorizontally),
                    icon = Sym.Refresh,
                )
            }
        }
    }
}
