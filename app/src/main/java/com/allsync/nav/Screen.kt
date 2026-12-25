package com.allsync.nav

import com.allsync.data.model.Side
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType

/**
 * Les 18 écrans d'AllSync et leurs arguments.
 *
 * - Les 4 écrans d'accueil ([Bienvenue], [Permissions], [PremierStockage], [Pret]) vivent hors de la pile, dans le
 *   parcours d'accueil (onboarding).
 * - [TableauDeBord] (onglet Accueil), [Jobs], [Historique] et [Stockages] sont les racines des 4 onglets du dock
 *   ([Tab], maquettes `docs/design/A2`).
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

    /** Onglet Accueil (maison) : le tableau de bord, « tout va bien » ou « N choses à vérifier ». */
    data object TableauDeBord : Screen

    /** Onglet Jobs : la grille des jobs (l'ancien Accueil de la Direction A, sans sa carte « en cours »). */
    data object Jobs : Screen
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
    data class Nouveau1(val editJobId: Long? = null, val recreate: Boolean = false) : Screen

    /**
     * Nouveau job, étape 2 (méthode, quand synchroniser). [recreate] : « Recréer » d'un job v0.1, qui passe par cette
     * étape (méthode et avertissement de suppression visibles) avant d'être enregistré.
     */
    data class Nouveau2(val editJobId: Long? = null, val recreate: Boolean = false) : Screen

    /** Nouveau job, étape 3 (filtres, options). */
    data class Nouveau3(val editJobId: Long? = null) : Screen

    /** Choix d'un dossier pour un côté du job en cours de création ; le résultat va dans le brouillon du job. */
    data class Dossier(val side: Side) : Screen

    /**
     * Ajouter un stockage, pré-rempli avec [preset] et [host] (appareil trouvé sur le réseau, tuile de type), et le
     * [port], le chemin WebDAV [path] et le chiffrement [secure] annoncés par l'appareil ; [editStorageId] non nul :
     * modification d'un stockage existant.
     */
    data class AjoutStockage(
        val preset: StorageType? = null,
        val host: String? = null,
        val editStorageId: Long? = null,
        val port: Int? = null,
        val path: String? = null,
        val secure: Boolean = false,
        /** Nom annoncé par l'appareil trouvé sur le réseau (proposé comme nom du stockage). */
        val deviceName: String? = null,
    ) : Screen {
        companion object {
            /** « Ajouter un stockage » pré-rempli d'après un appareil trouvé sur le réseau local. */
            fun forDevice(d: DiscoveredDevice) = AjoutStockage(
                preset = d.type, host = d.host, port = d.port, path = d.path, secure = d.secure, deviceName = d.name,
            )
        }
    }

    data object Reglages : Screen

    companion object {
        /** Ordre du parcours d'accueil. */
        val onboarding: List<Screen> = listOf(Bienvenue, Permissions, PremierStockage, Pret())
    }
}

/** Les onglets du dock et leur écran racine. */
enum class Tab(val root: Screen) {
    /** Accueil (maison) : le tableau de bord. */
    Home(Screen.TableauDeBord),
    Jobs(Screen.Jobs),
    History(Screen.Historique),
    Storages(Screen.Stockages),
}

/** Les écrans de l'assistant « Nouveau job », retirés ensemble quand on le ferme. */
val Screen.isWizard: Boolean
    get() = this is Screen.Nouveau1 || this is Screen.Nouveau2 || this is Screen.Nouveau3 || this is Screen.Dossier

/** Les pages où l'on saisit quelque chose (assistant de job, formulaire de stockage) : jamais fermées sans question. */
val Screen.holdsInput: Boolean get() = isWizard || this is Screen.AjoutStockage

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
