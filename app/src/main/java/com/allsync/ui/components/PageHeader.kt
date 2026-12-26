package com.allsync.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.gs
import com.allsync.ui.theme.rf

/**
 * Les en-têtes de page des maquettes (pas la barre de 64 dp d'ART). Le bouton Retour est un chevron (`chevron_left`)
 * rond tonal de 48 dp ; les [actions] se placent à droite (boutons ronds de 48). Les hauteurs sont des minimums : un grand
 * texte système (réglage d'accessibilité) agrandit l'en-tête au lieu d'être rogné.
 */
object PageHeader {

    /**
     * Racine d'onglet (Accueil, Historique, Stockages) : 64 dp, écart 12 ; titre `gs(32,40,500,−0,3)`, sous-titre
     * 4 dp dessous en 14/20 `onSurfaceVariant`, jamais coupé (les phrases de l'Accueil ont leur chute à la fin).
     */
    @Composable
    fun Tab(
        title: String,
        modifier: Modifier = Modifier,
        subtitle: String? = null,
        actions: @Composable RowScope.() -> Unit = {},
    ) {
        Row(
            modifier.fillMaxWidth().heightIn(min = 64.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    title, Modifier.semantics { heading() },
                    style = gs(32, 40, 500, -0.3f), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle, Modifier.padding(top = 4.dp),
                        style = rf(14, 20), color = cs.onSurfaceVariant,
                    )
                }
            }
            // Un sous-titre sur deux lignes ne fait pas descendre les boutons.
            Row(
                Modifier.heightIn(min = 64.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                content = actions,
            )
        }
    }

    /** Page de détail (Détail du job, Synchro en cours, Réglages) : 48 dp, écart 8 ; titre `gs(24,32,500)` à 4 dp. */
    @Composable
    fun Detail(
        title: String,
        onBack: () -> Unit,
        modifier: Modifier = Modifier,
        actions: @Composable RowScope.() -> Unit = {},
    ) {
        Row(
            modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconCircleButton(Sym.ChevronLeft, onClick = onBack)
            Text(
                title, Modifier.padding(start = 4.dp).weight(1f).semantics { heading() },
                style = gs(24, 32, 500), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            actions()
        }
    }

    /**
     * Page de détail avec sous-titre (Analyse, Choisir un dossier, Ajouter un stockage) : 56 dp, écart 12 ; titre
     * `gs(22,28,500)`, sous-titre 2 dp dessous en 13/18 `onSurfaceVariant`.
     */
    @Composable
    fun DetailSub(
        title: String,
        onBack: () -> Unit,
        modifier: Modifier = Modifier,
        subtitle: String? = null,
        actions: @Composable RowScope.() -> Unit = {},
    ) {
        Row(
            modifier.fillMaxWidth().heightIn(min = 56.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            IconCircleButton(Sym.ChevronLeft, onClick = onBack)
            Column(Modifier.weight(1f)) {
                Text(
                    title, Modifier.semantics { heading() },
                    style = gs(22, 28, 500), color = cs.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (subtitle != null) {
                    Text(
                        subtitle, Modifier.padding(top = 2.dp),
                        style = rf(13, 18), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            actions()
        }
    }

    /**
     * Fin d'un parcours (Synchro terminée) : 48 dp, écart 8 ; bouton Fermer rond tonal (`close`), puis le nom du job en
     * 16/24/600 `onSurfaceVariant` à 4 dp.
     */
    @Composable
    fun Close(title: String, onClose: () -> Unit, modifier: Modifier = Modifier) {
        Row(
            modifier.fillMaxWidth().heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconCircleButton(Sym.Close, onClick = onClose)
            Text(
                title, Modifier.padding(start = 4.dp).weight(1f),
                style = rf(16, 24, 600), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
