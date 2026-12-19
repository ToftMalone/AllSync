package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.nav.Screen
import com.allsync.ui.screens.PlaceholderLink
import com.allsync.ui.screens.PlaceholderScreen

/**
 * Ajouter (ou modifier) un stockage (maquette `AjoutStockage.dc.html`), pré-rempli d'après [args]. Sert dans l'app
 * (pile de pages) et dans le parcours d'accueil : [onClose] reçoit l'id du stockage enregistré, ou null pour Retour.
 */
@Composable
fun AjoutStockageScreen(args: Screen.AjoutStockage, vm: MainViewModel, onClose: (savedStorageId: Long?) -> Unit) {
    PlaceholderScreen(
        title = stringResource(R.string.screen_ajout_stockage),
        details = listOfNotNull(args.preset?.name, args.host, args.editStorageId?.let { "editStorageId = $it" })
            .joinToString(" · ").ifEmpty { null },
        links = listOf(
            PlaceholderLink(stringResource(R.string.action_back)) { onClose(null) },
            PlaceholderLink(stringResource(R.string.action_save)) { onClose(2L) },
        ),
    )
}
