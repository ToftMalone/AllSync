package com.allsync.ui.screens.sync

import android.app.Application
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.Triggers
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Les résumés d'intervalle, en français (Détail du job, cartes, Planifier). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "fr-rFR")
class IntervalTextTest {
    @Test
    fun `resumes en francais`() {
        val res = RuntimeEnvironment.getApplication().resources
        val nbsp = '\u00A0'
        fun t(minutes: Long) = res.intervalText(SyncInterval(minutes)).replace(nbsp, ' ')
        assertEquals("Toutes les 15 min", t(15))
        assertEquals("Toutes les 45 min", t(45))
        assertEquals("Toutes les heures", t(60))
        assertEquals("Toutes les 1 h 30", t(90))
        assertEquals("Toutes les 2 h", t(120))
        assertEquals("Toutes les 2 h 05", t(125))
        assertEquals("Toutes les 6 h", t(360))
        assertEquals("Chaque jour", t(1440))
        assertEquals("Toutes les 36 h", t(2160))
        assertEquals("Tous les 3 jours", t(4320))
        assertEquals("Tous les 30 jours", t(43_200))
    }

    @Test
    fun `heure fixe`() {
        val res = RuntimeEnvironment.getApplication().resources
        assertEquals("Chaque jour à 03:00", res.scheduleText(Triggers(dailyAt = 180)))
        assertEquals("Chaque jour à 23:59", res.scheduleText(Triggers(dailyAt = 1439)))
        assertEquals("Toutes les heures", res.scheduleText(Triggers()))
    }
}
