package com.allsync.nav

import com.allsync.data.model.Side
import com.allsync.data.model.StorageType

/**
 * Les 17 écrans d'AllSync et leurs arguments.
 *
 * - Les 4 écrans d'accueil ([Bienvenue], [Permissions], [PremierStockage], [Pret]) vivent hors de la pile, dans le
 *   parcours d'accueil (onboarding).
 * - [Accueil], [Historique] et [Stockages] sont les racines des 3 onglets du dock ([Tab]).
 * - Les autres s'empilent par-dessus l'onglet courant, dans la feuille de page.
 */
sealed interface Screen {
    // ---- Parcours d'accueil (hors pile) ----------------------------------------------------------------------------

    data object Bienvenue : Screen
    data object Permissions : Screen
    data object PremierStockage : Screen

    /** Fin de l'accueil ; [storageId] = stockage ajouté juste avant, null après « Passer pour l’instant ». */
    data class Pret(val storageId: Long? = null) : Screen

    // ---- Racines des onglets ---------------------------------------------------------------------------------------

    data object Accueil : Screen
    data object Historique : Screen
    data object Stockages : Screen

    // ---- Pages empilées --------------------------------------------------------------------------------------------

    /** Détail du job. */
    data class Job(val jobId: Long) : Screen

    /** Analyse (comparaison à blanc) d'un job. */
    data class Analyse(val jobId: Long) : Screen

    /** Synchro en cours d'un job. */
    data class EnCours(val jobId: Long) : Screen

    /** Synchro terminée : résultat de l'exécution [runId] (= id de la ligne d'historique). */
    data class Termine(val runId: Long) : Screen

    /**
     * Nouveau job, étape 1 (nom, source, destination). [editJobId] non nul : modification d'un job existant, l'étape
     * ouverte seule depuis le Détail du job (barre « Annuler » / « Enregistrer »).
     */
    data class Nouveau1(val editJobId: Long? = null) : Screen

    /** Nouveau job, étape 2 (mode, quand synchroniser). */
    data class Nouveau2(val editJobId: Long? = null) : Screen

    /** Nouveau job, étape 3 (filtres, options). */
    data class Nouveau3(val editJobId: Long? = null) : Screen

    /** Choix d'un dossier pour un côté du job en cours de création ; le résultat va dans le brouillon du job. */
    data class Dossier(val side: Side) : Screen

    /**
     * Ajouter un stockage, pré-rempli avec [preset] et [host] (appareil trouvé sur le réseau, tuile de type) ;
     * [editStorageId] non nul : modification d'un stockage existant.
     */
    data class AjoutStockage(
        val preset: StorageType? = null,
        val host: String? = null,
        val editStorageId: Long? = null,
    ) : Screen

    data object Reglages : Screen

    companion object {
        /** Ordre du parcours d'accueil. */
        val onboarding: List<Screen> = listOf(Bienvenue, Permissions, PremierStockage, Pret())
    }
}

/** Les onglets du dock et leur écran racine. */
enum class Tab(val root: Screen) {
    Jobs(Screen.Accueil),
    History(Screen.Historique),
    Storages(Screen.Stockages),
}

/** Les écrans de l'assistant « Nouveau job », retirés ensemble quand on le ferme. */
val Screen.isWizard: Boolean
    get() = this is Screen.Nouveau1 || this is Screen.Nouveau2 || this is Screen.Nouveau3 || this is Screen.Dossier

/** Racine d'onglet ? */
val Screen.isTabRoot: Boolean get() = Tab.entries.any { it.root == this }

/**
 * Comment la feuille de page s'ouvre au-dessus des onglets (SPEC 10.A, Q12) : transformation de conteneur depuis la
 * carte touchée, ou glissé « Réglages » d'ART (25 % de la largeur + fondu).
 */
enum class SheetEntrance { ContainerTransform, Slide }

val Screen.sheetEntrance: SheetEntrance
    get() = when (this) {
        Screen.Reglages, is Screen.Nouveau1, is Screen.AjoutStockage -> SheetEntrance.Slide
        else -> SheetEntrance.ContainerTransform
    }
