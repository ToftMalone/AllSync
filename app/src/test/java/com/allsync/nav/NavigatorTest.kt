package com.allsync.nav

import com.allsync.data.model.Side
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NavigatorTest {
    private val nav = Navigator()
    private val stack get() = nav.state.value.stack

    @Test
    fun `ouvrir puis revenir`() {
        nav.open(Screen.Job(1), origin = "card")
        nav.open(Screen.Analyse(1))
        assertEquals(listOf(Screen.Job(1), Screen.Analyse(1)), stack)
        assertEquals("card", nav.state.value.origin)
        assertTrue(nav.back())
        assertEquals(Screen.Job(1), nav.current)
        assertTrue(nav.back())
        assertEquals(Screen.TableauDeBord, nav.current)
        assertFalse(nav.back())
    }

    @Test
    fun `l analyse ouverte seule revient au detail du job puis aux onglets`() {
        nav.open(Screen.Analyse(3), origin = "card")
        assertFalse(nav.state.value.backClosesPages)
        assertTrue(nav.back())
        assertEquals(listOf(Screen.Job(3)), stack)
        assertEquals("card", nav.state.value.origin)
        assertTrue(nav.state.value.backClosesPages)
        assertTrue(nav.back())
        assertTrue(stack.isEmpty())
    }

    @Test
    fun `creer le job ne vide jamais la pile`() {
        nav.open(Screen.Nouveau1())
        nav.open(Screen.Nouveau2())
        nav.finishWizard(9)
        assertEquals(listOf(Screen.Job(9)), stack)
    }

    @Test
    fun `un ecran deja ouvert ramene a lui`() {
        nav.open(Screen.Job(1))
        nav.open(Screen.Analyse(1))
        nav.open(Screen.EnCours(1))
        nav.open(Screen.Job(1))
        assertEquals(listOf(Screen.Job(1)), stack)
    }

    @Test
    fun `une notification par dessus une saisie ne retire rien dessous`() {
        nav.open(Screen.Job(1))
        nav.open(Screen.Nouveau1(1))
        assertTrue(nav.state.value.hasUnsavedWork)
        nav.push(Screen.Job(1))
        nav.push(Screen.Job(1))
        assertEquals(listOf(Screen.Job(1), Screen.Nouveau1(1), Screen.Job(1)), stack)
        assertTrue(nav.back())
        assertEquals(Screen.Nouveau1(1), nav.current)
    }

    @Test
    fun `terminer une page ouverte par une notification ramene a la saisie qu elle recouvre`() {
        val input = listOf(Screen.Nouveau1(), Screen.Nouveau2())
        fun covered(): Navigator = Navigator().apply {
            selectTab(Tab.Jobs)
            input.forEach { open(it) }
            push(Screen.EnCours(1))
            onSyncFinished(jobId = 1, runId = 8)
            open(Screen.Analyse(1))
        }
        // « Terminé » et ✕, le bouton maison, « Voir le journal ».
        listOf<Navigator.() -> Unit>({ closePages() }, { home() }, { open(Screen.Historique) }).forEach { leave ->
            val nav = covered().apply(leave)
            assertEquals(input, nav.state.value.stack)
            assertEquals(Tab.Jobs, nav.state.value.tab)
        }
        // Une fois revenu à la saisie, la fermer est ce qu'on demande.
        assertTrue(covered().apply { closePages(); closePages() }.state.value.stack.isEmpty())
    }

    @Test
    fun `un assistant ouvert par dessus un autre compte a part`() {
        assertEquals(0, nav.state.value.wizards)
        nav.open(Screen.Nouveau1())
        nav.open(Screen.Dossier(Side.Local))
        nav.open(Screen.AjoutStockage())
        assertEquals(1, nav.state.value.wizards)
        nav.push(Screen.Job(2))
        nav.open(Screen.Nouveau2(2))
        assertEquals(2, nav.state.value.wizards)
        nav.closeWizard()
        assertEquals(1, nav.state.value.wizards)
    }

    @Test
    fun `parcourir dans un assistant ouvert par dessus un autre ne le ferme pas`() {
        nav.open(Screen.Nouveau1())
        nav.open(Screen.Dossier(Side.Remote))
        nav.push(Screen.Job(2))
        nav.open(Screen.Nouveau1(2))
        nav.open(Screen.Dossier(Side.Remote))
        nav.back()
        assertEquals(listOf(Screen.Nouveau1(), Screen.Dossier(Side.Remote), Screen.Job(2), Screen.Nouveau1(2)), stack)
        // Dans un même assistant, on ramène toujours au choix déjà ouvert.
        nav.back(); nav.back()
        nav.open(Screen.AjoutStockage())
        nav.open(Screen.Dossier(Side.Remote))
        assertEquals(listOf(Screen.Nouveau1(), Screen.Dossier(Side.Remote)), stack)
    }

    @Test
    fun `terminer une page ouverte par une notification ramene au formulaire de stockage`() {
        nav.open(Screen.Nouveau1())
        nav.open(Screen.AjoutStockage())
        nav.push(Screen.Termine(8))
        nav.closePages()
        assertEquals(listOf(Screen.Nouveau1(), Screen.AjoutStockage()), stack)
    }

    @Test
    fun `une racine d onglet change d onglet et ferme les pages`() {
        nav.open(Screen.EnCours(2))
        nav.open(Screen.Historique)
        assertEquals(Tab.History, nav.state.value.tab)
        assertTrue(stack.isEmpty())
        assertTrue(nav.back())
        assertEquals(Tab.Home, nav.state.value.tab)
    }

    @Test
    fun `l assistant se ferme d un coup et laisse le detail du job cree`() {
        nav.open(Screen.Job(1))
        nav.open(Screen.Nouveau1())
        nav.open(Screen.Dossier(Side.Local))
        nav.back()
        nav.open(Screen.Nouveau2())
        nav.open(Screen.Nouveau3())
        nav.finishWizard(7)
        assertEquals(listOf(Screen.Job(1), Screen.Job(7)), stack)
    }

    @Test
    fun `fermer l assistant revient ou il a ete ouvert`() {
        nav.open(Screen.Nouveau1())
        nav.open(Screen.Nouveau2())
        nav.closeWizard()
        assertTrue(stack.isEmpty())
    }

    @Test
    fun `une synchro terminee remplace la synchro en cours`() {
        nav.open(Screen.Job(2))
        nav.open(Screen.EnCours(2))
        nav.onSyncFinished(jobId = 2, runId = 42)
        assertEquals(listOf(Screen.Job(2), Screen.Termine(42)), stack)
        nav.back()
        assertEquals(Screen.Job(2), nav.current)
    }

    @Test
    fun `synchro terminee ouverte depuis l historique y revient en fermant`() {
        nav.selectTab(Tab.History)
        nav.open(Screen.Termine(42), origin = "row")
        nav.closePages()
        assertEquals(Tab.History, nav.state.value.tab)
        assertEquals(Screen.Historique, nav.current)
    }

    @Test
    fun `synchro terminee apres une synchro lancee de l onglet jobs revient aux jobs`() {
        nav.selectTab(Tab.Jobs)
        nav.open(Screen.Job(2), origin = "card")
        nav.open(Screen.EnCours(2))
        nav.onSyncFinished(jobId = 2, runId = 42)
        nav.closePages()
        assertEquals(Tab.Jobs, nav.state.value.tab)
        assertEquals(Screen.Jobs, nav.current)
    }

    @Test
    fun `l app s ouvre sur le tableau de bord, et le retour depuis jobs y ramene`() {
        assertEquals(Tab.Home, nav.state.value.tab)
        assertEquals(Screen.TableauDeBord, nav.current)
        nav.open(Screen.Jobs)
        assertEquals(Tab.Jobs, nav.state.value.tab)
        assertTrue(nav.back())
        assertEquals(Screen.TableauDeBord, nav.current)
        assertFalse(nav.back())
    }

    @Test
    fun `le bouton maison ferme les pages et ouvre le tableau de bord`() {
        nav.selectTab(Tab.Storages)
        nav.open(Screen.AjoutStockage())
        nav.home()
        assertEquals(Tab.Home, nav.state.value.tab)
        assertTrue(stack.isEmpty())
    }

    /** Deux saisies séparées par le Détail du même job : la fin d'une synchro ne doit pas les coller. */
    @Test
    fun a_finished_sync_keeps_two_wizards_apart() {
        val nav = Navigator(
            NavState(stack = listOf(Screen.Job(1), Screen.Nouveau1(1), Screen.Job(1), Screen.Nouveau2(1), Screen.EnCours(2), Screen.Termine(9))),
        )
        nav.onSyncFinished(2, 9)
        assertEquals(listOf(Screen.Job(1), Screen.Nouveau1(1), Screen.Job(1), Screen.Nouveau2(1), Screen.Termine(9)), nav.state.value.stack)
        assertEquals(2, nav.state.value.wizards)
    }

    @Test
    fun a_saved_wizard_closes_under_the_pages_opened_over_it() {
        val nav = Navigator(NavState(stack = listOf(Screen.Job(1), Screen.Nouveau2(1), Screen.EnCours(1))))
        nav.closeWizard(1, created = null)
        assertEquals(listOf(Screen.Job(1), Screen.EnCours(1)), nav.state.value.stack)
        val two = Navigator(NavState(stack = listOf(Screen.Nouveau1(), Screen.Nouveau2(), Screen.Job(2), Screen.Nouveau1(2))))
        two.closeWizard(1, created = Screen.Job(3))
        assertEquals(listOf(Screen.Job(3), Screen.Job(2), Screen.Nouveau1(2)), two.state.value.stack)
    }
}
