package com.allsync.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class StoragePathsTest {
    @Test
    fun `normalise les chemins`() {
        assertEquals("/", StoragePaths.normalize(""))
        assertEquals("/", StoragePaths.normalize("/"))
        assertEquals("/DCIM/Camera", StoragePaths.normalize("DCIM//Camera/"))
        assertEquals("/a/b", StoragePaths.normalize("\\a\\.\\b"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `refuse les remontees`() {
        StoragePaths.normalize("/a/../b")
    }

    @Test
    fun `joint, coupe et relativise`() {
        assertEquals("/DCIM/2026", StoragePaths.join("/DCIM", "2026/"))
        assertEquals("/x", StoragePaths.join("/", "x"))
        assertEquals("/", StoragePaths.parent("/x"))
        assertEquals("/a", StoragePaths.parent("/a/b"))
        assertEquals("b.jpg", StoragePaths.name("/a/b.jpg"))
        assertEquals("2026/a.jpg", StoragePaths.relativize("/DCIM", "/DCIM/2026/a.jpg"))
        assertEquals("", StoragePaths.relativize("/DCIM", "/DCIM"))
        assertEquals("a", StoragePaths.relativize("/", "/a"))
        assertNull(StoragePaths.relativize("/DCIM", "/DCIMX/a"))
    }

    @Test
    fun `cle de comparaison NFC et casse`() {
        val nfd = "e\u0301te\u0301.txt"
        assertEquals("\u00E9t\u00E9.txt", StoragePaths.matchKey(nfd, caseInsensitive = false))
        assertEquals("photo.jpg", StoragePaths.matchKey("Photo.JPG", caseInsensitive = true))
    }
}
