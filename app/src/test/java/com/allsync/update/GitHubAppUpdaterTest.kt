package com.allsync.update

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class GitHubAppUpdaterTest {
    private val repo = "ToftMalone/AllSync"

    private fun release(tag: String, url: String = "https://github.com/$repo/releases/download/$tag/AllSync-$tag.apk", extra: String = "") = """
        {"tag_name":"$tag","draft":false,"prerelease":false,$extra
         "body":"Fixes.\n<!-- fr\nCorrections.\n-->",
         "assets":[{"name":"notes.txt","browser_download_url":"x"},
                   {"name":"AllSync-$tag.apk","browser_download_url":"$url","size":1234,"digest":"sha256:abcd"}]}
    """.trimIndent()

    @Test
    fun newer_release_with_apk_is_offered_with_french_notes_and_sha() {
        val info = parseRelease(release("v0.2"), repo, "0.1")!!
        assertEquals("0.2", info.version)
        assertEquals("Corrections.", info.notes)
        assertEquals("abcd", info.sha256)
        assertEquals(1234L, info.sizeBytes)
    }

    @Test
    fun same_or_older_version_draft_or_foreign_url_is_ignored() {
        assertNull(parseRelease(release("v0.1"), repo, "0.1"))
        assertNull(parseRelease(release("v0.2", extra = "\"draft\":true,"), repo, "0.1"))
        assertNull(parseRelease(release("v0.2", url = "https://evil.example/AllSync.apk"), repo, "0.1"))
    }

    @Test
    fun versions_compare_numerically() {
        assertTrue(isNewerVersion("v0.10", "0.9"))
        assertFalse(isNewerVersion("0.9", "0.10"))
        assertFalse(isNewerVersion("v1.0-beta", "1.0"))
        assertTrue(isNewerVersion("1.0.1", "1.0"))
    }

    @Test
    fun notes_without_french_block_are_the_visible_body() {
        assertEquals("Hello", localizedNotes("Hello\n<!-- de\nHallo\n-->"))
    }
}
