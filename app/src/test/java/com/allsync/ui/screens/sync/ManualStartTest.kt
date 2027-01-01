package com.allsync.ui.screens.sync

import com.allsync.data.model.SyncMethod
import com.allsync.data.model.SyncRun
import android.net.NetworkCapabilities.TRANSPORT_CELLULAR
import android.net.NetworkCapabilities.TRANSPORT_ETHERNET
import android.net.NetworkCapabilities.TRANSPORT_VPN
import android.net.NetworkCapabilities.TRANSPORT_WIFI
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.data.AllSyncRepository
import com.allsync.data.MobileDataUse
import com.allsync.data.fake.FakeIds
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.Analysis
import com.allsync.nav.Screen
import com.allsync.nav.Tab
import com.allsync.testing.setActiveNetwork
import com.allsync.ui.MainShell
import com.allsync.ui.ScreenTest
import com.allsync.ui.components.LocalToaster
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.util.AppClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Duration

/** Une synchro prévue pour le Wi-Fi, lancée à la main en données mobiles, demande d'abord. */
class ManualStartTest : ScreenTest() {
    private val title = "Tu es en données mobiles"
    private val photos = FakeIds.JOB_PHOTOS

    /** Ce que l'app a lancé : l'id du job et « depuis l'Analyse » ; « Tout lancer » vaut 0. */
    private val started = mutableListOf<Pair<Long, Boolean>>()
    private val analyses = MutableStateFlow<Map<Long, Analysis>>(emptyMap())

    private val runs = MutableStateFlow<Map<Long, SyncRun>>(emptyMap())
    private var resumed = 0

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override val runs = this@ManualStartTest.runs
        override fun resumeSync(jobId: Long) { resumed++ }
        override val analyses = this@ManualStartTest.analyses
        override fun startSync(jobId: Long, fromAnalysis: Boolean): Long {
            started += jobId to fromAnalysis
            return 0
        }
        override fun startAll() { started += 0L to false }
    }

    private fun mobileData() = rule.activity.setActiveNetwork(TRANSPORT_CELLULAR, metered = true)

    private fun wifiOnly(on: Boolean) {
        val job = checkNotNull(repo.job(photos))
        runBlocking { repo.saveJob(job.copy(triggers = job.triggers.copy(wifiOnly = on))) }
    }

    private fun openPhotos() {
        vm.nav.open(Screen.Job(photos))
        showShell()
    }

    private fun tap(text: String) {
        rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    private fun answer(text: String) {
        rule.onNode(hasText(text) and hasAnyAncestor(isDialog())).performSemanticsAction(SemanticsActions.OnClick)
        pass(1_000)
    }

    private fun analysis(secondsAgo: Long = 0) = Analysis(
        jobId = photos, method = SyncMethod.SendOnly, comparedFiles = 3, duration = Duration.ofSeconds(1), conflicts = emptyList(),
        plannedFiles = 3, identical = 0, createdAt = AppClock.now().minusSeconds(secondsAgo),
    )

    @Test
    fun only_a_metered_network_counts_and_mobile_data_is_named_only_when_it_is_used() {
        val phone = rule.activity
        fun on(vararg transports: Int, metered: Boolean) =
            phone.apply { setActiveNetwork(*transports, metered = metered) }.meteredNetwork()
        assertEquals(MeteredNetwork.MobileData, on(TRANSPORT_CELLULAR, metered = true))
        assertEquals(MeteredNetwork.MobileData, on(TRANSPORT_CELLULAR, TRANSPORT_VPN, metered = true))
        assertNull(on(TRANSPORT_CELLULAR, metered = false))
        assertNull(on(TRANSPORT_WIFI, metered = false))
        assertNull(on(TRANSPORT_ETHERNET, metered = false))
        assertEquals(MeteredNetwork.Other, on(TRANSPORT_WIFI, metered = true))
        // Un VPN est « facturé » par défaut, même sur le Wi-Fi de la maison.
        assertNull(on(TRANSPORT_WIFI, TRANSPORT_VPN, metered = true))
        assertNull(on(TRANSPORT_VPN, metered = true))
        assertNull(on(metered = false))
    }

    @Test
    fun a_wifi_only_job_asks_and_cancel_starts_nothing() {
        settings = settings.copy(mobileData = MobileDataUse.Always)
        wifiOnly(true)
        mobileData()
        openPhotos()
        tap("Synchroniser")
        rule.onNodeWithText(title).assertExists()
        assertEquals(emptyList<Any>(), started)
        answer("Annuler")
        rule.onNodeWithText(title).assertDoesNotExist()
        assertEquals(emptyList<Any>(), started)
        assertEquals(Screen.Job(photos), vm.nav.current)

        tap("Synchroniser")
        answer("Synchroniser")
        assertEquals(listOf(photos to false), started)
        assertEquals(Screen.EnCours(photos), vm.nav.current)
    }

    @Test
    fun the_setting_alone_makes_the_job_ask() {
        wifiOnly(false)
        mobileData()
        openPhotos()
        tap("Synchroniser")
        rule.onNodeWithText(title).assertExists()
    }

    @Test
    fun nothing_is_asked_when_mobile_data_is_allowed() {
        settings = settings.copy(mobileData = MobileDataUse.Always)
        wifiOnly(false)
        mobileData()
        openPhotos()
        tap("Synchroniser")
        assertEquals(listOf(photos to false), started)
    }

    @Test
    fun nothing_is_asked_on_wifi() {
        rule.activity.setActiveNetwork(TRANSPORT_WIFI)
        openPhotos()
        tap("Synchroniser")
        assertEquals(listOf(photos to false), started)
    }

    @Test
    fun nothing_is_asked_offline() {
        rule.activity.setActiveNetwork()
        openPhotos()
        tap("Synchroniser")
        assertEquals(listOf(photos to false), started)
    }

    @Test
    fun a_metered_wifi_asks_without_claiming_mobile_data() {
        rule.activity.setActiveNetwork(TRANSPORT_WIFI, metered = true)
        openPhotos()
        tap("Synchroniser")
        rule.onNodeWithText("Ce réseau est facturé à l’usage").assertExists()
        rule.onNodeWithText(title).assertDoesNotExist()
        assertEquals(emptyList<Any>(), started)
    }

    @Test
    fun start_all_asks_once_for_all() {
        mobileData()
        vm.nav.selectTab(Tab.Jobs)
        showShell()
        tap("Tout lancer")
        rule.onNodeWithText("Des synchros", substring = true).assertExists()
        answer("Annuler")
        assertEquals(emptyList<Any>(), started)
        tap("Tout lancer")
        answer("Synchroniser")
        assertEquals(listOf(0L to false), started)
        rule.onNodeWithText(title).assertDoesNotExist()
    }

    /** Un seul des jobs lancés est réservé au Wi-Fi : la question ne parle que de lui. */
    @Test
    fun start_all_counts_only_the_jobs_meant_for_wifi() {
        settings = settings.copy(mobileData = MobileDataUse.Always)
        runBlocking { repo.jobs.value.forEach { repo.saveJob(it.copy(triggers = it.triggers.copy(wifiOnly = it.id == photos))) } }
        mobileData()
        vm.nav.selectTab(Tab.Jobs)
        showShell()
        tap("Tout lancer")
        rule.onNodeWithText("Une synchro prévue pour le Wi-Fi va partir. Elle peut utiliser ton forfait.").assertExists()
    }

    /** La question survit à une rotation, et la réponse lance bien le plan confirmé dans l'Analyse. */
    @Test
    fun the_question_survives_a_rotation_and_keeps_the_confirmed_plan() {
        analyses.value = mapOf(photos to analysis())
        mobileData()
        vm.nav.open(Screen.Analyse(photos))
        val tester = StateRestorationTester(rule)
        tester.setContent {
            AllSyncTheme(settings) { CompositionLocalProvider(LocalToaster provides toaster) { MainShell(vm) } }
        }
        pass(1_000)
        tap("Synchroniser 3 fichiers")
        rule.onNodeWithText(title).assertExists()
        // L'horloge arrêtée, l'ancien écran ne serait jamais détruit : la question resterait sans avoir été gardée.
        rule.mainClock.autoAdvance = true
        tester.emulateSavedInstanceStateRestore()
        rule.mainClock.autoAdvance = false
        pass(1_000)
        rule.onNodeWithText(title).assertExists()
        assertEquals(emptyList<Any>(), started)
        answer("Synchroniser")
        assertEquals(listOf(photos to true), started)
        assertEquals(Screen.EnCours(photos), vm.nav.current)
    }

    /** L'analyse montrée est remplacée pendant la question : ce qui partirait n'a pas été relu. */
    @Test
    fun the_question_closes_when_the_analysis_is_replaced() {
        analyses.value = mapOf(photos to analysis(secondsAgo = 60))
        mobileData()
        vm.nav.open(Screen.Analyse(photos))
        showShell()
        tap("Synchroniser 3 fichiers")
        rule.onNodeWithText(title).assertExists()
        analyses.value = mapOf(photos to analysis())
        pass()
        rule.onNodeWithText(title).assertDoesNotExist()
        assertEquals(emptyList<Any>(), started)
    }

    /** « Reprendre » une synchro qu'Android a arrêtée la relance : même question. Encore en cours, elle continue. */
    @Test
    fun resuming_a_sync_stopped_by_android_asks_too() {
        wifiOnly(true)
        mobileData()
        val paused = repo.runs.value.values.first().copy(jobId = photos, paused = true)
        runs.value = mapOf(photos to paused)
        vm.nav.open(Screen.EnCours(photos))
        showShell()
        tap("Reprendre")
        assertEquals(1, resumed)

        runs.value = mapOf(photos to paused.copy(atRest = true))
        pass()
        tap("Reprendre")
        rule.onNodeWithText(title).assertExists()
        assertEquals(1, resumed)
        answer("Synchroniser")
        assertEquals(2, resumed)
    }
}
