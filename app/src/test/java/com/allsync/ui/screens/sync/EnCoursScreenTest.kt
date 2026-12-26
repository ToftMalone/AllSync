package com.allsync.ui.screens.sync

import android.net.ConnectivityManager
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.nav.Screen
import com.allsync.sync.RunState
import com.allsync.ui.MainShell
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork

/** Une synchro qui disparaît sans résultat (arrêtée depuis la notification, interrompue) ne laisse pas sa page figée. */
class EnCoursScreenTest : ScreenTest() {
    private val job = FakeIds.JOB_DOCUMENTS
    private var endState: RunState? = null

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override suspend fun runState(runId: Long): RunState? = endState ?: fake.runState(runId)
    }

    /** Change de valeur comme une rotation : tout ce que la page gardait en mémoire est perdu. */
    private var rotation by mutableIntStateOf(0)

    private fun openRun() {
        vm.nav.open(Screen.Job(job))
        vm.nav.open(Screen.EnCours(job))
        show { key(rotation) { MainShell(vm) } }
        checkNotNull(repo.runs.value[job]) { "la synchro fictive tourne" }
    }

    @Test
    fun a_run_stopped_from_elsewhere_closes_its_page() {
        openRun()
        repo.stopSync(job)
        pass(1_000)
        assertEquals("pas avant d'être sûr qu'aucun résultat n'arrive", Screen.EnCours(job), vm.nav.current)
        assertNull(toaster.message)
        pass(1_000)
        assertEquals(Screen.Job(job), vm.nav.current)
        assertEquals("Synchro arrêtée", toaster.message)
    }

    @Test
    fun an_interrupted_run_is_said_even_after_a_rotation() {
        endState = RunState.Interrupted
        openRun()
        repo.stopSync(job)
        pass(300)
        rotation++
        pass(300)
        rule.onNodeWithText("Démarrage de la synchro…").assertDoesNotExist()
        pass(2_000)
        assertEquals(Screen.Job(job), vm.nav.current)
        assertEquals("Synchro interrompue", toaster.message)
    }

    /** « Arrêter la synchro » de la page revient déjà en arrière : pas un deuxième retour, ni de message. */
    @Test
    fun stopping_from_the_page_goes_back_once() {
        openRun()
        repo.stopSync(job)
        vm.nav.back()
        pass(3_000)
        assertEquals(Screen.Job(job), vm.nav.current)
        assertNull(toaster.message)
    }

    /** Rouverte pour une nouvelle synchro, la page ne se souvient pas de l'ancienne. */
    @Test
    fun a_new_request_starts_afresh() {
        openRun()
        repo.stopSync(job)
        pass(3_000)
        vm.nav.open(Screen.EnCours(job))
        pass(3_000)
        assertEquals(Screen.EnCours(job), vm.nav.current)
        rule.onNodeWithText("Démarrage de la synchro…").assertIsDisplayed()
    }

    /** La page avance encore pendant sa fermeture : cela ne doit pas rester en mémoire pour la synchro suivante. */
    @Test
    fun a_page_updated_while_closing_forgets_its_run() {
        openRun()
        vm.nav.back()
        repo.pauseSync(job)
        pass(1_000)
        repo.stopSync(job)
        vm.nav.open(Screen.EnCours(job))
        pass(3_000)
        assertEquals(Screen.EnCours(job), vm.nav.current)
        rule.onNodeWithText("Démarrage de la synchro…").assertIsDisplayed()
    }

    /** Sans réseau, Android ne commence pas la synchro : la page le dit, et suit le retour du réseau. */
    @Test
    fun a_missing_network_is_said_and_followed() {
        vm.nav.open(Screen.Job(FakeIds.JOB_PHOTOS))
        repo.stopSync(job)
        vm.nav.open(Screen.EnCours(FakeIds.JOB_PHOTOS))
        showShell()
        rule.onNodeWithText("Démarrage de la synchro…").assertIsDisplayed()
        pass(5_000)
        rule.onNodeWithText("En attente du réseau…").assertIsDisplayed()

        val connectivity = shadowOf(rule.activity.getSystemService(ConnectivityManager::class.java))
        val wifi = ShadowNetwork.newInstance(1)
        connectivity.networkCallbacks.forEach { it.onAvailable(wifi) }
        pass()
        rule.onNodeWithText("Démarrage de la synchro…").assertIsDisplayed()
        connectivity.networkCallbacks.forEach { it.onLost(wifi) }
        pass()
        rule.onNodeWithText("Annuler").performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
        assertEquals(Screen.Job(FakeIds.JOB_PHOTOS), vm.nav.current)
    }

    /** Derrière une autre synchro, l'attente n'a rien à voir avec le réseau. */
    @Test
    fun a_queued_run_does_not_blame_the_network() {
        vm.nav.open(Screen.EnCours(FakeIds.JOB_PHOTOS))
        showShell()
        pass(6_000)
        checkNotNull(repo.runs.value[job]) { "l'autre synchro tourne" }
        rule.onNodeWithText("En attente du réseau…").assertDoesNotExist()
    }
}
