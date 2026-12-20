package com.allsync.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncIntervalTest {
    @Test
    fun `saisie d'un intervalle personnalise`() {
        assertEquals(IntervalInput.Valid(SyncInterval(45)), IntervalInput.parse("45", IntervalUnit.Minutes))
        assertEquals(IntervalInput.Valid(SyncInterval(90)), IntervalInput.parse(" 90 ", IntervalUnit.Minutes))
        assertEquals(IntervalInput.Valid(SyncInterval(120)), IntervalInput.parse("2", IntervalUnit.Hours))
        assertEquals(IntervalInput.Valid(SyncInterval(3 * 1440)), IntervalInput.parse("3", IntervalUnit.Days))
        assertEquals(IntervalInput.Valid(SyncInterval(15)), IntervalInput.parse("15", IntervalUnit.Minutes))
        assertEquals(IntervalInput.Valid(SyncInterval(30 * 1440)), IntervalInput.parse("30", IntervalUnit.Days))
        assertEquals(IntervalInput.Valid(SyncInterval(30 * 1440)), IntervalInput.parse("720", IntervalUnit.Hours))
        assertEquals(IntervalInput.Empty, IntervalInput.parse("", IntervalUnit.Hours))
        assertEquals(IntervalInput.TooShort, IntervalInput.parse("14", IntervalUnit.Minutes))
        assertEquals(IntervalInput.TooShort, IntervalInput.parse("0", IntervalUnit.Days))
        assertEquals(IntervalInput.TooLong, IntervalInput.parse("31", IntervalUnit.Days))
        assertEquals(IntervalInput.TooLong, IntervalInput.parse("721", IntervalUnit.Hours))
        assertEquals(IntervalInput.TooLong, IntervalInput.parse("99999999999999999999", IntervalUnit.Minutes))
        assertEquals(IntervalInput.NotInteger, IntervalInput.parse("1,5", IntervalUnit.Hours))
        assertEquals(IntervalInput.NotInteger, IntervalInput.parse("1.5", IntervalUnit.Hours))
        assertEquals(IntervalInput.NotInteger, IntervalInput.parse("-2", IntervalUnit.Hours))
        assertEquals(IntervalInput.NotInteger, IntervalInput.parse("abc", IntervalUnit.Minutes))
    }

    @Test
    fun `limites, choix rapides et unite proposee`() {
        assertEquals(SyncInterval(15), SyncInterval.of(5))
        assertEquals(SyncInterval(43_200), SyncInterval.of(100_000))
        assertNull(SyncInterval.orNull(14))
        assertNull(SyncInterval.orNull(43_201))
        assertEquals(SyncInterval(43_200), SyncInterval.orNull(43_200))
        assertEquals(listOf(15L, 60L, 360L, 1440L), SyncInterval.presets.map { it.minutes })
        assertTrue(SyncInterval.Hourly.isPreset)
        assertFalse(SyncInterval(90).isPreset)
        assertEquals(IntervalUnit.Minutes, IntervalUnit.bestFor(SyncInterval(90)))
        assertEquals(IntervalUnit.Hours, IntervalUnit.bestFor(SyncInterval(120)))
        assertEquals(IntervalUnit.Days, IntervalUnit.bestFor(SyncInterval(2880)))
    }

    @Test
    fun `forme du resume`() {
        fun w(m: Long) = IntervalWording.of(SyncInterval(m))
        assertEquals(IntervalWording.Minutes(15), w(15))
        assertEquals(IntervalWording.Minutes(45), w(45))
        assertEquals(IntervalWording.Hours(1), w(60))
        assertEquals(IntervalWording.HoursMinutes(1, 30), w(90))
        assertEquals(IntervalWording.Hours(2), w(120))
        assertEquals(IntervalWording.Hours(6), w(360))
        assertEquals(IntervalWording.Days(1), w(1440))
        assertEquals(IntervalWording.Hours(36), w(2160))
        assertEquals(IntervalWording.HoursMinutes(24, 30), w(1470))
        assertEquals(IntervalWording.Days(3), w(4320))
    }
}
