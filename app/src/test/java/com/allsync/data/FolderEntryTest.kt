package com.allsync.data

import com.allsync.data.model.FolderEntry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderEntryTest {
    @Test
    fun `les noms en point sont caches`() {
        assertTrue(FolderEntry(".nomedia", isDirectory = false).isHidden)
        assertTrue(FolderEntry(".thumbnails", isDirectory = true).isHidden)
        assertFalse(FolderEntry("Captures", isDirectory = true).isHidden)
        assertFalse(FolderEntry("photo.2026.jpg", isDirectory = false).isHidden)
    }
}
