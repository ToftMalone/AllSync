package com.allsync.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/** Un bouton d'écran provisoire vers un écran ou une action. */
data class PlaceholderLink(val label: String, val onClick: () -> Unit)

/**
 * Écran provisoire de l'étape 1 : le titre de l'écran, ses arguments et un bouton vers chaque écran où il mène
 * (graphe SPEC §4.4). Chaque écran le remplace par son vrai contenu.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlaceholderScreen(title: String, links: List<PlaceholderLink>, details: String? = null) {
    PageColumn {
        Spacer(Modifier.height(24.dp))
        Text(title, style = gs(32, 40, 500, tracking = -0.3f))
        Text(
            listOfNotNull(stringResource(R.string.placeholder_note), details).joinToString(" · "),
            Modifier.padding(top = 4.dp),
            style = rf(14, 20),
            color = cs.onSurfaceVariant,
        )
        FlowRow(
            Modifier.padding(top = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            links.forEach { link -> FilledTonalButton(onClick = link.onClick) { Text(link.label) } }
        }
    }
}
