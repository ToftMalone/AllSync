package com.allsync.data

import android.app.Application
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import java.io.File
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Un fichier de réglages illisible n'empêche jamais l'app de s'ouvrir. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SettingsRepositoryTest {
    @Test
    fun `le choix des petits fichiers, retire, se lit Jamais`() {
        assertEquals(MobileDataUse.Never, MobileDataUse.named("SmallFiles"))
        assertEquals(MobileDataUse.Always, MobileDataUse.named("Always"))
        assertEquals(null, MobileDataUse.named("autre"))
    }

    @Test
    fun `un fichier abime est remis a zero, sans synchro en arriere-plan`() = runBlocking {
        val file = File(RuntimeEnvironment.getApplication().filesDir, "abime.preferences_pb")
        file.writeBytes(ByteArray(64) { 0xFF.toByte() })
        val store = PreferenceDataStoreFactory.create(corruptionHandler = ResetCorruptSettings) { file }
        val p = withTimeout(5_000) { store.data.first() }
        assertEquals(preferencesOf(booleanPreferencesKey("background_sync") to false), p)
    }

    @Test
    fun `une erreur de lecture passagere se reessaie`() = runBlocking {
        val key = booleanPreferencesKey("background_sync")
        var reads = 0
        val data = flow<Preferences> {
            if (++reads < 6) throw IOException("disque")
            emit(preferencesOf(key to true))
        }
        val values = withTimeout(5_000) { data.survivingReadErrors(quickDelayMs = 1, slowDelayMs = 1).take(2).toList() }
        assertEquals(listOf(false, true), values.map { it[key] })
    }
}
