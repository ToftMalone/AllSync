package com.allsync.ui

import com.allsync.ui.screens.sync.stoppable
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EnCoursRulesTest {
    @Test
    fun `une synchro en attente de commencer peut etre arretee`() {
        assertTrue(stoppable(live = false, shownBefore = false)) // dans la file, ou en attente du réseau
        assertTrue(stoppable(live = true, shownBefore = true))
        assertFalse(stoppable(live = false, shownBefore = true)) // finie pendant la sortie de l'écran
    }
}
