package com.allsync.ui.screens.create

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.lifecycle.Lifecycle
import com.allsync.data.AllSyncRepository
import com.allsync.data.fake.FakeRepository
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.Side
import com.allsync.nav.Screen
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.ui.ScreenTest
import org.junit.Assert.assertEquals
import org.junit.Test

class DossierScreenTest : ScreenTest() {
    private var allowed = false
    private var reads = 0

    override fun repository(fake: FakeRepository): AllSyncRepository = object : AllSyncRepository by fake {
        override suspend fun listFolder(storageId: Long, path: String): List<FolderEntry> {
            reads++
            if (!allowed) throw StorageException(StorageError.AllFilesAccessMissing)
            return listOf(FolderEntry("DCIM", isDirectory = true))
        }
    }

    private fun leaveAndComeBack() {
        rule.activityRule.scenario.moveToState(Lifecycle.State.STARTED)
        pass()
        rule.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        pass(1_000)
    }

    /** « Autoriser » mène aux réglages d'Android : au retour, le dossier se relit tout seul. */
    @Test
    fun the_folder_is_read_again_after_android_settings() {
        vm.nav.open(Screen.Dossier(Side.Local))
        showShell()
        rule.onNodeWithText("Autoriser").assertExists()
        allowed = true
        leaveAndComeBack()
        rule.onNodeWithText("DCIM").assertIsDisplayed()

        // Rien ne manquait plus : revenir une autre fois ne relit pas.
        val before = reads
        leaveAndComeBack()
        assertEquals(before, reads)
    }
}
