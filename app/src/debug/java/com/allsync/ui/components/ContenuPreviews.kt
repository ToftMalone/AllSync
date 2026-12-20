package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.allsync.data.AppSettings
import com.allsync.data.model.Conflict
import com.allsync.data.model.ConflictChoice
import com.allsync.data.model.ConflictReason
import com.allsync.data.model.FileVersion
import com.allsync.data.model.StorageType
import com.allsync.data.model.SyncRun
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import java.time.Duration
import java.time.LocalDateTime

// Aperçus des composants « contenu » (ShapedIcon, JobCard, EndpointPair, GroupedList, StatTile, ConflictCard,
// SyncProgress) avec les valeurs des maquettes. Ils vivent dans le jeu de sources debug : ui-tooling (et donc
// @Preview) n'y est disponible qu'en debugImplementation.

@Preview(showBackground = true)
@Composable
private fun ShapedIconPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    Surface {
        Row(Modifier.padding(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StorageType.entries.forEach { StorageShapedIcon(it, 56.dp, spinning = true) }
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun JobCardPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    data class Sample(val name: String, val description: String, val type: StorageType, val status: JobCardStatus)
    val jobs = listOf(
        Sample("Photos", "Téléphone → NAS\nEnvoyer uniquement · SMB", StorageType.SMB, JobCardStatus.Done("il y a 8 min")),
        Sample("Documents", "Téléphone ⇄ Nextcloud\nÀ double sens · WebDAV", StorageType.WEBDAV, JobCardStatus.Running(62)),
        Sample("Musique", "Serveur → Téléphone\nRéception miroir · SFTP", StorageType.SFTP, JobCardStatus.Done("hier, 23:10")),
        Sample("Sauvegardes", "Documents → Serveur FTP\nChaque nuit", StorageType.FTP, JobCardStatus.Conflicts(2)),
    )
    Surface {
        JobGrid(jobs, Modifier.padding(16.dp)) { job, _, mod ->
            JobCard(job.name, job.description, job.type, job.status, onClick = {}, modifier = mod)
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun EndpointPairPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    Surface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            EndpointPair(
                remote = EndpointInfo(StorageType.SMB, "NAS · SMB", "/photos/Pixel"),
                local = EndpointInfo(StorageType.PHONE, "Téléphone", "/DCIM/Camera"),
                direction = PairDirection.Send, layout = PairLayout.Horizontal,
            )
            EndpointPair(
                remote = EndpointInfo(StorageType.WEBDAV, "Nextcloud", "/Documents", "WebDAV · 3,3 Go"),
                local = EndpointInfo(StorageType.PHONE, "Téléphone", "/Documents", "1 248 fichiers · 3,4 Go"),
                direction = PairDirection.TwoWay, layout = PairLayout.Horizontal,
            )
            EndpointPair(
                remote = EndpointInfo(StorageType.SMB, "NAS · SMB", "/photos/Pixel"),
                local = null,
                direction = PairDirection.Send, layout = PairLayout.Vertical, onBrowse = {},
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun GroupedListPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    Surface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            GroupedList {
                GroupedRow(0, 3, "Envoyer uniquement", subtitle = "Copie du téléphone vers le distant, rien n’est supprimé",
                    leading = { GroupedRowIcon(Sym.Download) }, trailing = { RowChevron() }, onClick = {})
                GroupedRow(1, 3, "Toutes les heures", subtitle = "Wi-Fi uniquement · en charge",
                    leading = { GroupedRowIcon(Sym.Schedule) }, trailing = { RowChevron() }, onClick = {})
                GroupedRow(2, 3, "Thème", leading = { GroupedRowIcon(Sym.Contrast) }, trailing = { RowValue("Système") })
            }
            var mode by remember { mutableIntStateOf(2) }
            GroupedList {
                listOf(
                    Triple(Sym.Flip, "Envoi miroir", "Le distant devient une copie exacte du téléphone"),
                    Triple(Sym.SyncAlt, "À double sens", "Les changements vont dans les deux sens"),
                    Triple(Sym.Upload, "Envoyer uniquement", "Copie du téléphone vers le distant, rien n’est supprimé"),
                ).forEachIndexed { i, (icon, title, sub) ->
                    GroupedRadioRow(i, 3, icon, title, selected = mode == i, onSelect = { mode = i }, subtitle = sub)
                }
            }
            var wifi by remember { mutableStateOf(true) }
            GroupedList {
                GroupedSwitchRow(0, 1, Sym.Wifi, "Wi-Fi uniquement", wifi, { wifi = it }, subtitle = "Jamais en données mobiles")
            }
            GroupedList(containered = false) {
                repeat(2) {
                    GroupedRow(it, 2, "Photos · 21:12", subtitle = "38 fichiers · 214 Mo · automatique",
                        bg = cs.surfaceContainerLow, outer = 20.dp, inner = 6.dp, onClick = {})
                }
            }
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun StatTilePreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    val storage = AllSyncTheme.storage
    Surface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(24.dp)) {
            StatGrid(
                listOf(
                    StatTileData("128", "à copier vers le NAS", storage[StorageType.PHONE].container, storage[StorageType.PHONE].onContainer),
                    StatTileData("2", "conflits à trancher", cs.errorContainer, cs.onErrorContainer),
                    StatTileData("5", "ignorés par les filtres", cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant),
                    StatTileData("4 010", "déjà identiques", storage[StorageType.SMB].container, storage[StorageType.SMB].onContainer),
                ),
            )
            StatGrid(
                listOf(
                    StatTileData("152", "envoyés · 312 Mo", storage[StorageType.PHONE].container, storage[StorageType.PHONE].onContainer),
                    StatTileData("144", "reçus · 96 Mo", storage[StorageType.WEBDAV].container, storage[StorageType.WEBDAV].onContainer),
                    StatTileData("0", "conflit, aucune erreur", storage[StorageType.SMB].container, storage[StorageType.SMB].onContainer),
                    StatTileData("952", "fichiers inchangés", cs.surfaceContainerHigh, cs.onSurface, cs.onSurfaceVariant),
                ),
                size = StatTileSize.Medium,
            )
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun ConflictCardPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    val phone = ConflictSide("Téléphone", AllSyncTheme.storage[StorageType.PHONE].accent)
    val nas = ConflictSide("NAS", AllSyncTheme.storage[StorageType.SMB].accent)
    var photo by remember {
        mutableStateOf(
            Conflict(
                1, "PXL_20261218_1402.jpg", ConflictReason.ModifiedBothSides,
                FileVersion(LocalDateTime.of(2026, 12, 18, 14, 2), 4_200_000),
                FileVersion(LocalDateTime.of(2026, 12, 18, 13, 40), 4_100_000),
                ConflictChoice.Local,
            ),
        )
    }
    var open by remember { mutableStateOf(true) }
    val video = Conflict(
        2, "PXL_20261214_vid.mp4", ConflictReason.RenamedOnDestination,
        FileVersion(LocalDateTime.of(2026, 12, 14, 9, 12), 48_000_000),
        FileVersion(LocalDateTime.of(2026, 12, 14, 9, 12), 48_000_000),
    )
    Surface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            ConflictCard(photo, phone, nas, open, { open = !open }, { photo = photo.copy(choice = it) })
            ConflictCard(video, phone, nas, expanded = false, onToggle = {}, onChoose = {})
        }
    }
}

@Preview(showBackground = true, widthDp = 390)
@Composable
private fun SyncProgressPreview() = AllSyncTheme(AppSettings(dynamicColor = false)) {
    val run = SyncRun(
        runId = 200, jobId = 2, startedAt = LocalDateTime.of(2026, 12, 18, 21, 22),
        totalFiles = 296, doneFiles = 184, sentFiles = 96, receivedFiles = 88, conflicts = 0,
        bytesPerSecond = 12_400_000, sourceFiles = 1248, sourceBytes = 3_400_000_000, destinationBytes = 3_300_000_000,
    )
    Surface {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Box(Modifier.clip(RoundedCornerShape(28.dp)).background(cs.primaryContainer).padding(20.dp)) {
                SyncProgress(0.62f)
            }
            SyncProgressCard(run, remaining = Duration.ofSeconds(50))
        }
    }
}
