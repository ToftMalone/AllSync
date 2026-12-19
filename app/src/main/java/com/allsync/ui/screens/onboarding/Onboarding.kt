// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.screens.onboarding

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.allsync.MainViewModel
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.ui.pages.fadeThrough
import com.allsync.ui.screens.config.AjoutStockageScreen
import kotlinx.coroutines.launch

/** Les actions du parcours d'accueil offertes à ses 4 écrans. */
interface OnboardingFlow {
    /** Écran suivant : Bienvenue → Autorisations → Premier stockage. */
    fun next()

    /** Écran précédent (bouton Retour de l'en-tête). */
    fun back()

    /** Ouvre « Ajouter un stockage » par-dessus Premier stockage, pré-rempli (appareil trouvé, tuile de type). */
    fun addStorage(preset: StorageType? = null, host: String? = null)

    /** « Passer pour l’instant » : Prêt, sans stockage. */
    fun skipStorage()

    /**
     * Termine l'accueil (enregistré dans les réglages) : l'app s'ouvre sur l'Accueil, ou sur [then] (« Créer un job
     * vide » ou une idée de premier job : `Screen.Nouveau1()` après avoir préparé le brouillon).
     */
    fun finish(then: Screen? = null)
}

/**
 * Le parcours d'accueil, hors de la pile de navigation (SPEC §4.3) : 4 écrans dans un pager qu'on ne fait pas glisser
 * au doigt, déroulé par les boutons (`animateScrollToPage`) ; « Ajouter un stockage » s'affiche par-dessus Premier
 * stockage en fondu enchaîné, et « Enregistrer » mène à Prêt.
 */
@Composable
fun Onboarding(vm: MainViewModel) {
    val pager = rememberPagerState { PAGES }
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf<Screen.AjoutStockage?>(null) }
    var addedStorageId by remember { mutableStateOf<Long?>(null) }

    fun go(page: Int) {
        scope.launch { pager.animateScrollToPage(page.coerceIn(0, PAGES - 1)) }
    }

    val flow = remember {
        object : OnboardingFlow {
            override fun next() = go(pager.currentPage + 1)
            override fun back() = go(pager.currentPage - 1)
            override fun addStorage(preset: StorageType?, host: String?) {
                adding = Screen.AjoutStockage(preset = preset, host = host)
            }
            override fun skipStorage() {
                addedStorageId = null
                go(PRET)
            }
            override fun finish(then: Screen?) = vm.finishOnboarding(then)
        }
    }

    // Retour système : ferme l'ajout de stockage, sinon recule d'un écran ; sur Bienvenue, quitte l'app.
    BackHandler(enabled = adding != null || pager.currentPage > 0) {
        if (adding != null) adding = null else flow.back()
    }

    AnimatedContent(adding, Modifier.fillMaxSize(), transitionSpec = { fadeThrough() }, label = "onboardingAdd") { add ->
        if (add != null) {
            AjoutStockageScreen(add, vm, onClose = { savedId ->
                adding = null
                if (savedId != null) {
                    addedStorageId = savedId
                    go(PRET)
                }
            })
        } else {
            HorizontalPager(pager, Modifier.fillMaxSize(), userScrollEnabled = false, beyondViewportPageCount = 0) { page ->
                when (page) {
                    0 -> BienvenueScreen(vm, flow)
                    1 -> PermissionsScreen(vm, flow)
                    2 -> PremierStockageScreen(vm, flow)
                    else -> PretScreen(addedStorageId, vm, flow)
                }
            }
        }
    }
}

private const val PAGES = 4
private const val PRET = 3
