package com.allsync.ui.screens.sync

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import com.allsync.data.MobileDataUse
import com.allsync.data.fake.FakeIds
import com.allsync.data.model.Triggers
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import kotlinx.coroutines.runBlocking
import org.junit.Test

class JobScreenTest : ScreenTest() {
    private fun openPhotos(triggers: Triggers) {
        runBlocking { repo.saveJob(checkNotNull(repo.job(FakeIds.JOB_PHOTOS)).copy(triggers = triggers)) }
        vm.nav.open(Screen.Job(FakeIds.JOB_PHOTOS))
        showShell()
    }

    /** « Wi-Fi uniquement » coupé ne suffit pas : Réglages › Données mobiles vaut « Jamais » par défaut. */
    @Test
    fun a_job_without_wifi_only_says_when_settings_forbid_mobile_data() {
        openPhotos(Triggers(wifiOnly = false))
        rule.onNodeWithText("Données mobiles désactivées dans Réglages").assertIsDisplayed()
        rule.onNodeWithText("Sans condition").assertDoesNotExist()
    }

    @Test
    fun a_job_without_condition_says_so_when_mobile_data_is_allowed() {
        settings = settings.copy(mobileData = MobileDataUse.Always)
        openPhotos(Triggers(wifiOnly = false))
        rule.onNodeWithText("Sans condition").assertIsDisplayed()
    }

    /** Lancé à la main, un job prend le réseau qu'il y a. */
    @Test
    fun a_manual_job_has_no_condition() {
        openPhotos(Triggers(scheduled = false, wifiOnly = false))
        rule.onNodeWithText("Sans condition").assertIsDisplayed()
    }
}
