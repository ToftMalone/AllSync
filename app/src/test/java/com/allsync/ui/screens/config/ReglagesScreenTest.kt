package com.allsync.ui.screens.config

import android.app.NotificationManager
import android.provider.Settings
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.allsync.nav.Screen
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf

class ReglagesScreenTest : ScreenTest() {
    private val blocked = "Notifications refusées par Android"

    private fun allowNotifications(allowed: Boolean) =
        shadowOf(rule.activity.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(allowed)

    private fun openSettings() {
        vm.nav.open(Screen.Reglages)
        showShell()
    }

    /** « Conflits et erreurs » allumé alors qu'Android bloque tout : la ligne le dit et ouvre le réglage d'Android. */
    @Test
    fun blocked_notifications_are_said_and_lead_to_android() {
        allowNotifications(false)
        openSettings()
        rule.onNodeWithText(blocked).performSemanticsAction(SemanticsActions.OnClick)
        pass()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(rule.activity).nextStartedActivity.action)
        // L'interrupteur d'AllSync reste utilisable à part.
        rule.onNodeWithContentDescription("Conflits et erreurs").assertExists()
    }

    @Test
    fun allowed_notifications_say_nothing_more() {
        allowNotifications(true)
        openSettings()
        rule.onNodeWithText("Pas de notification si tout va bien").assertExists()
        rule.onNodeWithText(blocked).assertDoesNotExist()
    }
}
