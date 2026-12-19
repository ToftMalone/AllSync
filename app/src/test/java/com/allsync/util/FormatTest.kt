package com.allsync.util

import org.junit.Assert.assertEquals
import org.junit.Test

class FormatTest {
    @Test
    fun `milliers avec une espace fine insecable`() {
        assertEquals("4\u202F010", formatCount(4_010))
        assertEquals("126", formatCount(126))
    }

    @Test
    fun `tailles comme dans les maquettes`() {
        assertEquals("0\u00A0o", formatBytes(0))
        assertEquals("248\u00A0Ko", formatBytes(248_000))
        assertEquals("4,2\u00A0Mo", formatBytes(4_200_000))
        assertEquals("312\u00A0Mo", formatBytes(311_999_912))
        assertEquals("3,4\u00A0Go", formatBytes(3_400_000_000))
        assertEquals("2,1\u00A0To", formatBytes(2_100_000_000_000))
    }
}
