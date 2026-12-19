package com.allsync.ui.screens.config

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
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
            PlaceholderLink(stringResource(R.string.action_save)) {
                val existing = args.editStorageId?.let(vm.repository::storage)
                val type = args.preset ?: StorageType.SMB
                val storage = existing ?: Storage(id = 0, type = type, name = args.host ?: type.name, host = args.host)
                onClose(vm.repository.saveStorage(storage))
            },
        ),
    )
}
