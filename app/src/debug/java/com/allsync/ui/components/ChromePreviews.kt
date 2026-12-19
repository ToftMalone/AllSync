package com.allsync.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.allsync.data.AppSettings
import com.allsync.data.model.StorageType
import com.allsync.nav.Tab
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs

// Aperçus des composants « chrome », avec les textes et valeurs des maquettes. Ils vivent dans le jeu de sources
// debug : ui-tooling (et donc @Preview) n'y est disponible qu'en debugImplementation.

@Composable
private fun Frame(content: @Composable () -> Unit) {
    AllSyncTheme(AppSettings(dynamicColor = false)) {
        Box(Modifier.background(cs.background).padding(16.dp)) { content() }
    }
}

@Preview(name = "Dock + FAB (Accueil)", widthDp = 390, heightDp = 240)
@Composable
private fun DockLayerPreview() {
    var tab by remember { mutableStateOf(Tab.Jobs) }
    AllSyncTheme(AppSettings(dynamicColor = false)) {
        Box(Modifier.fillMaxSize().background(cs.background)) {
            DockLayer(
                visible = true, tab = tab, showFab = tab == Tab.Jobs,
                onTab = { tab = it }, onHome = { tab = Tab.Jobs }, onNewJob = {},
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }
}

@Preview(name = "Dock (Historique)", widthDp = 390)
@Composable
private fun FloatingDockPreview() = Frame { FloatingDock(Tab.History, onTab = {}, onHome = {}) }

@Preview(name = "Barre d'actions (Détail du job)", widthDp = 390, heightDp = 200)
@Composable
private fun FloatingActionBarJobPreview() {
    AllSyncTheme(AppSettings(dynamicColor = false)) {
        Box(Modifier.fillMaxSize().background(cs.background)) {
            FloatingActionBar(Modifier.align(Alignment.BottomCenter)) {
                IconActionButton(Sym.Home, onClick = {})
                BarButton("Analyser", onClick = {}, Modifier.weight(1f), icon = Sym.Search, tonal = true)
                BarButton("Synchroniser", onClick = {}, Modifier.weight(1.3f), icon = Sym.Sync)
            }
        }
    }
}

@Preview(name = "Barre d'actions (Synchro en cours, Dossier)", widthDp = 390)
@Composable
private fun FloatingActionBarOthersPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        FloatingActionBar {
            IconActionButton(Sym.Home, onClick = {})
            BarButton("Mettre en pause", onClick = {}, Modifier.weight(1f), icon = Sym.Pause, large = true)
            IconActionButton(Sym.Schedule, onClick = {}, label = "Historique")
        }
        FloatingActionBar(
            contentPadding = androidx.compose.foundation.layout.PaddingValues(start = 20.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
            spacing = 12.dp,
        ) {
            BarCaption("Dossier choisi", "/photos/Pixel", Modifier.weight(1f))
            BarButton("Choisir", onClick = {})
        }
        BottomActions {
            PillButton("Annuler", onClick = {}, Modifier.weight(1f), style = PillStyle.Outlined)
            PillButton("Suivant", onClick = {}, Modifier.weight(2f), icon = Sym.ArrowForward, iconAfter = true)
        }
    }
}

@Preview(name = "En-têtes d'étapes", widthDp = 390)
@Composable
private fun StepHeaderPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        StepHeader.Onboarding(step = 1, onBack = {})
        StepDots(step = 0, Modifier.align(Alignment.CenterHorizontally))
        StepHeader.Wizard(step = 2, onClose = {})
    }
}

@Preview(name = "En-têtes de page", widthDp = 390)
@Composable
private fun PageHeaderPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PageHeader.Tab("AllSync", subtitle = "Bonsoir\u00A0! 3 jobs à jour, 1 en cours") {
            IconCircleButton(Sym.Tune, onClick = {})
        }
        PageHeader.Detail("Photos", onBack = {}) {
            IconActionButton(Sym.Edit, onClick = {}, label = "Modifier le job")
            IconActionButton(Sym.MoreVert, onClick = {})
        }
        PageHeader.DetailSub("Analyse · Photos", onBack = {}, subtitle = "4\u202F145 fichiers comparés en 6\u00A0s")
        PageHeader.Close("Documents", onClose = {})
    }
}

@Preview(name = "Boutons, pastilles, tuile, chemin", widthDp = 390)
@Composable
private fun BasicsPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PillButton("Commencer", onClick = {}, Modifier.fillMaxWidth(), icon = Sym.ArrowForward, iconAfter = true, cta = true)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton("Voir le journal", onClick = {}, Modifier.weight(1f), style = PillStyle.Tonal)
            PillButton("Terminé", onClick = {}, Modifier.weight(1f))
        }
        PillButton("Continuer", onClick = {}, Modifier.fillMaxWidth(), enabled = false)
        TextPillButton("Chercher sur le réseau local", onClick = {}, icon = Sym.Wifi)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatusBadge("En ligne", dot = AllSyncTheme.storage.smb.accent)
            StatusBadge("Hors ligne", offline = true)
            StatusBadge("il y a 8\u00A0min", icon = Sym.Check)
            StatusBadge("À trancher", bg = cs.errorContainer, fg = cs.onErrorContainer)
        }
        DashedAddTile("Ajouter un stockage", "NAS, serveur SFTP, WebDAV, FTP…", onClick = {})
        Breadcrumb(
            rootIcon = Sym.Dns, rootLabel = "Racine du NAS", rootTint = AllSyncTheme.storage.smb.accent,
            path = listOf("photos", "Pixel"), onNavigate = {},
        )
    }
}

@Preview(name = "Puces", widthDp = 390)
@Composable
private fun ChipsPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var filter by remember { mutableStateOf("Tous") }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            listOf("Tous", "Réussies", "Conflits", "Erreurs").forEach {
                AllSyncFilterChip(it, selected = it == filter, onClick = { filter = it })
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StorageChip("Téléphone", StorageType.PHONE, selected = false, onClick = {})
            StorageChip("NAS · SMB", StorageType.SMB, selected = true, onClick = {})
            StorageChip("Serveur", StorageType.SFTP, selected = false, onClick = {})
        }
        ChipBox {
            listOf("*.jpg", "*.heic", "*.mp4").forEach { AllSyncInputChip(it, onRemove = {}) }
            AddChip(onClick = {})
        }
    }
}

@Preview(name = "Champs", widthDp = 390)
@Composable
private fun FieldsPreview() = Frame {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        var name by remember { mutableStateOf("Photos") }
        FilledField(name, { name = it }, label = "Nom du job", size = FieldSize.Large)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledField("192.168.1.20", {}, Modifier.weight(1f), label = "Adresse")
            FilledField("445", {}, Modifier.width(96.dp), label = "Port")
        }
        var pass by remember { mutableStateOf("") }
        PasswordField(pass, { pass = it }, label = "Mot de passe", placeholder = "Chiffré sur l’appareil")
    }
}

@Preview(name = "Message court", widthDp = 390, heightDp = 160)
@Composable
private fun SnackbarPreview() {
    val toaster = remember { Toaster().apply { show("Job « Photos » créé") } }
    AllSyncTheme(AppSettings(dynamicColor = false)) {
        Box(Modifier.fillMaxSize().background(cs.background)) {
            Snackbar(toaster, Modifier.align(Alignment.BottomCenter), bottom = 16.dp)
        }
    }
}
