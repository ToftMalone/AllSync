package com.allsync.nav

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Où en est la navigation : l'onglet du dock et la pile des pages ouvertes par-dessus.
 *
 * @property origin clé de la carte ou de la ligne d'où la première page de la pile a été ouverte (transformation de
 *   conteneur, voir `Modifier.navOrigin`), gardée après la fermeture pour que la page se referme dans sa carte.
 */
data class NavState(
    val tab: Tab = Tab.Home,
    val stack: List<Screen> = emptyList(),
    val origin: Any? = null,
) {
    /** L'écran affiché : le haut de la pile, sinon la racine de l'onglet. */
    val current: Screen get() = stack.lastOrNull() ?: tab.root

    /** Une page est ouverte par-dessus les onglets (le dock est alors caché). */
    val pageOpen: Boolean get() = stack.isNotEmpty()

    /** Un assistant de job ou un formulaire de stockage est ouvert : ce qui y est saisi ne doit pas être jeté sans question. */
    val hasUnsavedWork: Boolean get() = stack.any { it.holdsInput }

    /**
     * Combien d'assistants de job sont ouverts, chacun avec son brouillon : deux quand « Modifier » est touché sur un
     * Détail du job posé par-dessus une saisie (notification).
     */
    val wizards: Int get() = stack.indices.count { stack[it].isWizard && (it == 0 || !stack[it - 1].isWizard) }

    /** Le retour referme la feuille et ramène aux onglets (retour prédictif « vers l'Accueil »). */
    val backClosesPages: Boolean get() = stack.size == 1 && stack[0].parentPage == null

    /**
     * L'état où l'on revient à la saisie recouverte par une notification touchée ([Navigator.push]) : le haut de la pile
     * est la dernière page de saisie. Null quand il n'y a pas de saisie, ou quand elle est la page affichée (la fermer
     * est alors ce qu'on demande).
     */
    internal fun backToInput(): NavState? {
        val i = stack.indexOfLast { it.holdsInput }
        return if (i in 0 until stack.lastIndex) copy(stack = stack.take(i + 1)) else null
    }
}

/**
 * La page où ramène le retour quand rien n'a été ouvert avant celle-ci (SPEC §4.1, `parentPage` d'ART) : l'Analyse
 * ouverte depuis une carte de job ou l'Historique revient au Détail du job. Null : retour aux onglets.
 */
val Screen.parentPage: Screen?
    get() = when (this) {
        is Screen.Analyse -> Screen.Job(jobId)
        else -> null
    }

/**
 * La navigation de l'app, sans bibliothèque (comme All Radio Tools) : une pile de [Screen] par-dessus l'onglet
 * courant. Toutes les actions passent par ici ; l'état vit dans le ViewModel (la mort du processus ramène à
 * l'Accueil, le tableau de bord).
 */
class Navigator(initial: NavState = NavState()) {
    private val _state = MutableStateFlow(initial)
    val state: StateFlow<NavState> = _state.asStateFlow()

    val current: Screen get() = _state.value.current

    /**
     * Ouvre [screen] par-dessus la page courante. Une racine d'onglet change d'onglet ; un écran déjà dans la pile y
     * ramène en retirant ce qui a été ouvert après lui. [origin] : clé de la carte touchée (transformation de
     * conteneur), seulement utile pour la première page de la pile. Le choix de dossier d'un assistant recouvert par un
     * autre ne compte pas : y ramener fermerait celui du dessus.
     */
    fun open(screen: Screen, origin: Any? = null) {
        Tab.entries.firstOrNull { it.root == screen }?.let { selectTab(it); return }
        _state.update { s ->
            val own = if (screen is Screen.Dossier) s.stack.indexOfLast { !it.holdsInput } + 1 else 0
            val i = s.stack.lastIndexOf(screen).takeIf { it >= own } ?: -1
            when {
                i >= 0 -> s.copy(stack = s.stack.subList(0, i + 1))
                s.stack.isEmpty() -> s.copy(stack = listOf(screen), origin = origin)
                else -> s.copy(stack = (s.stack + screen).takeLast(MAX_DEPTH))
            }
        }
    }

    /**
     * Pose [screen] tout en haut sans rien retirer dessous, même si la page est déjà plus bas dans la pile
     * (notification touchée pendant une saisie : le retour y ramène).
     */
    fun push(screen: Screen) {
        _state.update { s -> if (s.current == screen) s else s.copy(stack = s.stack + screen) }
    }

    /** Remplace la page du haut par [screen] (on ne revient pas sur celle qu'elle remplace). */
    fun replaceTop(screen: Screen) {
        _state.update { s -> if (s.stack.isEmpty()) s.copy(stack = listOf(screen)) else s.copy(stack = s.stack.dropLast(1) + screen) }
    }

    /**
     * Retour : retire la page du haut (seule dans la pile, elle laisse place à sa [parentPage] s'il y en a une) ; sur
     * une racine d'onglet autre que l'Accueil (tableau de bord), revient à l'Accueil. Faux quand il n'y a plus rien à
     * faire (le système quitte alors l'app).
     */
    fun back(): Boolean {
        val s = _state.value
        return when {
            s.stack.size == 1 && s.stack[0].parentPage != null -> {
                _state.value = s.copy(stack = listOfNotNull(s.stack[0].parentPage))
                true
            }
            s.stack.isNotEmpty() -> { _state.value = s.copy(stack = s.stack.dropLast(1)); true }
            s.tab != Tab.Home -> { _state.value = s.copy(tab = Tab.Home); true }
            else -> false
        }
    }

    /**
     * Ferme toutes les pages ouvertes et reste sur l'onglet courant, celui d'où elles ont été ouvertes (les pages
     * s'ouvrent par-dessus un onglet, et changer d'onglet les ferme) : « Fermer » et « Terminé » de Synchro terminée.
     * Comme [home] et [selectTab], ramène d'abord à une saisie que ces pages recouvrent : seule elle demande s'il faut
     * l'abandonner.
     */
    fun closePages() = _state.update { it.backToInput() ?: it.copy(stack = emptyList()) }

    /** Bouton Accueil (maison des barres d'actions) : onglet Accueil, le tableau de bord, sans page ouverte. */
    fun home() = _state.update { it.backToInput() ?: it.copy(tab = Tab.Home, stack = emptyList()) }

    /** Onglet du dock, ou « Voir le journal » d'une page ; ferme les pages ouvertes. */
    fun selectTab(tab: Tab) = _state.update { it.backToInput() ?: it.copy(tab = tab, stack = emptyList()) }

    /** Ferme l'assistant « Nouveau job » (X, Annuler) : retire ses étapes et le choix de dossier du haut de la pile. */
    fun closeWizard() = _state.update { s -> s.copy(stack = s.stack.dropLastWhile { it.isWizard }) }

    /**
     * Fin de l'assistant (« Créer le job ») : retire ses étapes et ouvre le Détail du job créé à leur place, pour que
     * le retour ne repasse pas par l'assistant.
     */
    fun finishWizard(jobId: Long) {
        // En une seule mise à jour : la pile ne passe jamais par vide (la feuille de page se refermerait).
        _state.update { s ->
            val rest = s.stack.dropLastWhile { it.isWizard }
            val i = rest.indexOf(Screen.Job(jobId))
            s.copy(stack = if (i >= 0) rest.subList(0, i + 1) else (rest + Screen.Job(jobId)).takeLast(MAX_DEPTH))
        }
    }

    /**
     * Ferme l'assistant n° [rank] en partant du bas ([NavState.wizards]) : celui du dessus comme [closeWizard] ou
     * [finishWizard], un autre sans toucher aux pages ouvertes par-dessus. [created] prend sa place.
     */
    fun closeWizard(rank: Int, created: Screen.Job?) {
        val s = _state.value
        val from = s.stack.indices.filter { s.stack[it].isWizard && (it == 0 || !s.stack[it - 1].isWizard) }.getOrNull(rank - 1)
            ?: return
        val above = s.stack.drop(from).dropWhile { it.isWizard }
        when {
            above.isNotEmpty() -> {
                val stack = s.stack.take(from) + listOfNotNull(created) + above
                _state.value = s.copy(stack = stack.filterIndexed { i, page -> i == 0 || page != stack[i - 1] })
            }
            created != null -> finishWizard(created.jobId)
            else -> closeWizard()
        }
    }

    /**
     * Une synchro s'est terminée : chaque « Synchro en cours » de [jobId] dans la pile devient « Synchro terminée »
     * ([runId]) à la même place ; on ne revient pas sur une synchro finie.
     */
    fun onSyncFinished(jobId: Long, runId: Long) {
        _state.update { s ->
            if (s.stack.none { it == Screen.EnCours(jobId) }) return@update s
            // Une seule page de ce bilan. Les autres restent à leur place, même en double : elles séparent deux saisies.
            val done = Screen.Termine(runId)
            val stack = s.stack.map { if (it == Screen.EnCours(jobId)) done else it }
            s.copy(stack = stack.filterIndexed { i, page -> page != done || stack.indexOf(done) == i })
        }
    }

    /** Repart de zéro (fin de l'accueil). */
    fun reset(state: NavState = NavState()) {
        _state.value = state
    }

    private companion object {
        /** Profondeur maximale de la pile (ART : 30 pages dans sa piste). */
        const val MAX_DEPTH = 30
    }
}
