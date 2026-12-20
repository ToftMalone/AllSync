package com.allsync.util

import android.app.Application
import android.content.Context
import com.allsync.R
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Un téléphone en anglais : sans forcer le français, Android accorderait « 0 conflits ». */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "en-rUS", application = Application::class)
class AppLocaleTest {
    private val phone: Context = RuntimeEnvironment.getApplication()

    @Test
    fun `la langue du telephone accorde a l'anglaise`() {
        assertEquals("0\u00A0conflits", phone.resources.getQuantityString(R.plurals.contenu_conflicts, 0, 0))
    }

    @Test
    fun `l'app accorde en francais`() {
        val app = phone.inAppLocale()
        assertEquals(AppLocale, app.resources.configuration.locales[0])
        assertEquals("0\u00A0conflit", app.resources.getQuantityString(R.plurals.contenu_conflicts, 0, 0))
        assertEquals("1\u00A0conflit", app.resources.getQuantityString(R.plurals.contenu_conflicts, 1, 1))
        assertEquals("2\u00A0conflits", app.resources.getQuantityString(R.plurals.contenu_conflicts, 2, 2))
    }
}
