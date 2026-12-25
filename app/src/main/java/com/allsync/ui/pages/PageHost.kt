// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.ui.pages

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.ui.components.LocalCardEntrance
import com.allsync.ui.components.SideInsets
import com.allsync.ui.screens.config.AjoutStockageScreen
import com.allsync.ui.screens.config.HistoriqueScreen
import com.allsync.ui.screens.config.ReglagesScreen
import com.allsync.ui.screens.config.StockagesScreen
import com.allsync.ui.screens.create.DossierScreen
import com.allsync.ui.screens.create.Nouveau1Screen
import com.allsync.ui.screens.create.Nouveau2Screen
import com.allsync.ui.screens.create.Nouveau3Screen
import com.allsync.ui.screens.sync.JobsScreen
import com.allsync.ui.screens.dashboard.TableauDeBordScreen
import com.allsync.ui.screens.sync.AnalyseScreen
import com.allsync.ui.screens.sync.EnCoursScreen
import com.allsync.ui.screens.sync.JobScreen
import com.allsync.ui.screens.sync.TermineScreen
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.ProvideStorageAccent

/**
 * Pas de retour qu'une page fait elle-même avant de se fermer : un dossier ouvert dans Dossier, un conflit déplié…
 * Le dernier enregistré passe en premier, pour le geste retour du système comme pour le bouton Retour de l'écran.
 */
class ToolBackStack {
    val entries = mutableStateListOf<() -> Unit>()

    /** Exécute le dernier pas ; faux quand la page n'en a aucun et doit revenir elle-même en arrière. */
    fun pop(): Boolean {
        val last = entries.lastOrNull() ?: return false
        last()
        return true
    }
}

val LocalToolBack = staticCompositionLocalOf { ToolBackStack() }

/** Tant que [enabled], le retour exécute [onBack] au lieu de quitter la page. */
@Composable
fun ToolBack(enabled: Boolean, onBack: () -> Unit) {
    val stack = LocalToolBack.current
    val current by rememberUpdatedState(onBack)
    if (enabled) {
        DisposableEffect(stack) {
            val entry: () -> Unit = { current() }
            stack.entries += entry
            onDispose { stack.entries.remove(entry) }
        }
    }
}

/** Place gardée sous le contenu d'une page : 128 dp sous le dock ou une barre flottante, 24 dp sinon. */
val LocalDockSpace = staticCompositionLocalOf { 128.dp }

/**
 * Corps d'écran défilant : marges de 16 dp, sous la barre d'état, et la place du dock (ou de la barre flottante) en
 * bas. Les cartes posées dedans entrent avec `fadeUp` (LocalCardEntrance).
 */
@Composable
fun PageColumn(
    modifier: Modifier = Modifier,
    bottomSpace: Dp = LocalDockSpace.current,
    verticalArrangement: Arrangement.Vertical = Arrangement.Top,
    scroll: ScrollState = rememberScrollState(),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(scroll).padding(pagePadding(bottomSpace)),
        verticalArrangement = verticalArrangement,
    ) {
        CompositionLocalProvider(LocalCardEntrance provides true) { content() }
    }
}

/**
 * [PageColumn] pour les longues listes (contenu d'un dossier, Historique) : mêmes marges, mais seules les lignes à
 * l'écran sont composées.
 */
@Composable
fun PageLazyColumn(
    modifier: Modifier = Modifier,
    bottomSpace: Dp = LocalDockSpace.current,
    state: LazyListState = rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    CompositionLocalProvider(LocalCardEntrance provides true) {
        LazyColumn(modifier.fillMaxSize(), state = state, contentPadding = pagePadding(bottomSpace), content = content)
    }
}

/**
 * Marges d'un corps d'écran : 16 dp des bords (et de ce qui les occupe en paysage, [SideInsets]), sous la barre d'état,
 * [bottomSpace] au-dessus de la barre de navigation.
 */
@Composable
private fun pagePadding(bottomSpace: Dp): PaddingValues {
    val nav = WindowInsets.navigationBars.asPaddingValues()
    val status = WindowInsets.statusBars.asPaddingValues()
    val sides = SideInsets.asPaddingValues()
    val direction = LocalLayoutDirection.current
    return PaddingValues(
        start = 16.dp + sides.calculateStartPadding(direction), end = 16.dp + sides.calculateEndPadding(direction),
        top = status.calculateTopPadding(),
        bottom = bottomSpace + nav.calculateBottomPadding(),
    )
}

/** Fondu enchaîné d'ART (fade-through) : entrée 400 ms après 90 ms, légère montée ; sortie en 90 ms. */
fun fadeThrough(): ContentTransform =
    (fadeIn(tween(400, 90, Motion.Emphasized)) + slideInVertically(tween(400, 90, Motion.Emphasized)) { it / 60 })
        .togetherWith(fadeOut(tween(90)))

/**
 * Les racines des onglets, en fondu enchaîné de l'un à l'autre, avec la place du dock en bas. [kept] garde ce que chacun
 * retient (`rememberSaveable` : filtre, défilement) quand un autre le remplace ou qu'une page ouverte le recouvre.
 */
@Composable
fun TabHost(vm: MainViewModel, tab: Tab, kept: SaveableStateHolder, modifier: Modifier = Modifier) {
    AnimatedContent(tab, modifier, transitionSpec = { fadeThrough() }, label = "tabs") { t ->
        kept.SaveableStateProvider(t) {
            CompositionLocalProvider(LocalDockSpace provides 128.dp) { ScreenContent(vm, t.root) }
        }
    }
}

/** Les pages de la feuille, en fondu enchaîné de l'une à l'autre. */
@Composable
fun PageHostContent(vm: MainViewModel, screen: Screen, modifier: Modifier = Modifier) {
    AnimatedContent(screen, modifier.fillMaxSize(), transitionSpec = { fadeThrough() }, label = "pages") { s ->
        CompositionLocalProvider(LocalDockSpace provides 24.dp) {
            val type = pageAccentType(vm, s)
            if (type != null) ProvideStorageAccent(type) { ScreenContent(vm, s) } else ScreenContent(vm, s)
        }
    }
}

/**
 * Le stockage dont une page prend l'accent (`AllSyncTheme.accent`) : celui de la carte de job d'où elle s'ouvre
 * (stockage distant du job, SPEC 10.A Q4) pour le Détail, l'Analyse et les synchros ; aucun pour les autres pages.
 */
@Composable
private fun pageAccentType(vm: MainViewModel, screen: Screen): StorageType? {
    val jobs by vm.repository.jobs.collectAsStateWithLifecycle()
    val storages by vm.repository.storages.collectAsStateWithLifecycle()
    val jobId = when (screen) {
        is Screen.Job -> screen.jobId
        is Screen.Analyse -> screen.jobId
        is Screen.EnCours -> screen.jobId
        is Screen.Termine -> vm.repository.historyEntry(screen.runId)?.jobId
        else -> null
    } ?: return null
    val byId = storages.associateBy { it.id }
    val job = jobs.firstOrNull { it.id == jobId } ?: return null
    return byId[job.accentEndpoint.storageId]?.type
}

/** L'écran à dessiner pour [screen] (hors parcours d'accueil, qui a son propre hôte). */
@Composable
fun ScreenContent(vm: MainViewModel, screen: Screen) {
    val nav = vm.nav
    when (screen) {
        Screen.TableauDeBord -> TableauDeBordScreen(vm, nav)
        Screen.Jobs -> JobsScreen(vm, nav)
        Screen.Historique -> HistoriqueScreen(vm, nav)
        Screen.Stockages -> StockagesScreen(vm, nav)
        is Screen.Job -> JobScreen(screen.jobId, vm, nav)
        is Screen.Analyse -> AnalyseScreen(screen.jobId, vm, nav)
        is Screen.EnCours -> EnCoursScreen(screen.jobId, vm, nav)
        is Screen.Termine -> TermineScreen(screen.runId, vm, nav)
        is Screen.Nouveau1 -> Nouveau1Screen(screen.editJobId, vm, nav, screen.recreate)
        is Screen.Nouveau2 -> Nouveau2Screen(screen.editJobId, vm, nav, screen.recreate)
        is Screen.Nouveau3 -> Nouveau3Screen(screen.editJobId, vm, nav)
        is Screen.Dossier -> DossierScreen(screen.side, vm, nav)
        is Screen.AjoutStockage -> AjoutStockageScreen(screen, vm, onClose = { nav.back() })
        Screen.Reglages -> ReglagesScreen(vm, nav)
        // Le parcours d'accueil a son propre hôte (ui/screens/onboarding/Onboarding.kt).
        Screen.Bienvenue, Screen.Permissions, Screen.PremierStockage, is Screen.Pret -> Unit
    }
}
