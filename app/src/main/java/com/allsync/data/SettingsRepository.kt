// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.data

import android.content.Context
import android.util.Log
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen

private val BackgroundSyncKey = booleanPreferencesKey("background_sync")

/**
 * Les réglages quand leur fichier est illisible : ceux d'une installation neuve, mais sans synchro en arrière-plan (elle
 * est activée par défaut, et l'utilisateur l'avait peut-être coupée).
 */
internal fun unreadableSettings(): Preferences = preferencesOf(BackgroundSyncKey to false)

/** Un fichier de réglages abîmé est remplacé, au lieu de faire planter l'app à chaque ouverture. */
internal val ResetCorruptSettings = ReplaceFileCorruptionHandler {
    Log.w("AllSync", "Réglages illisibles, remis à zéro", it)
    unreadableSettings()
}

private val Context.store: DataStore<Preferences> by preferencesDataStore("settings", corruptionHandler = ResetCorruptSettings)

/**
 * Une erreur de lecture passagère est réessayée sans fin, au lieu d'arrêter l'app : après [quickRetries] essais rapprochés,
 * les réglages prudents ([unreadableSettings]) servent en attendant.
 */
internal fun Flow<Preferences>.survivingReadErrors(
    quickRetries: Long = 3,
    quickDelayMs: Long = 200,
    slowDelayMs: Long = 30_000,
): Flow<Preferences> = retryWhen { cause, attempt ->
    if (cause !is IOException) return@retryWhen false
    if (attempt == quickRetries) {
        Log.w("AllSync", "Réglages illisibles pour l'instant", cause)
        emit(unreadableSettings())
    }
    delay(if (attempt < quickRetries) quickDelayMs else slowDelayMs)
    true
}

/** Réglages de l'app dans DataStore « settings ». */
class SettingsRepository(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val onboarding = booleanPreferencesKey("onboarding_done")
        val backgroundSync = BackgroundSyncKey
        val mobileData = stringPreferencesKey("mobile_data")
        val notifyIssues = booleanPreferencesKey("notify_issues")
    }

    val settings: Flow<AppSettings> = context.store.data.survivingReadErrors().map { p ->
        val d = AppSettings()
        AppSettings(
            theme = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,
            dynamicColor = p[K.dynamicColor] ?: d.dynamicColor,
            onboardingDone = p[K.onboarding] ?: d.onboardingDone,
            backgroundSync = p[K.backgroundSync] ?: d.backgroundSync,
            mobileData = p[K.mobileData]?.let(MobileDataUse::named) ?: d.mobileData,
            notifyIssues = p[K.notifyIssues] ?: d.notifyIssues,
        )
    }

    suspend fun setTheme(v: ThemeMode) = context.store.edit { it[K.theme] = v.name }
    suspend fun setDynamicColor(v: Boolean) = context.store.edit { it[K.dynamicColor] = v }
    suspend fun setOnboardingDone(done: Boolean = true) = context.store.edit { it[K.onboarding] = done }
    suspend fun setBackgroundSync(v: Boolean) = context.store.edit { it[K.backgroundSync] = v }

    /** L'inverse de ce qui est écrit (tuile des réglages rapides) : deux appuis rapprochés s'annulent. */
    suspend fun toggleBackgroundSync() = context.store.edit { it[K.backgroundSync] = !(it[K.backgroundSync] ?: AppSettings().backgroundSync) }

    suspend fun setMobileData(v: MobileDataUse) = context.store.edit { it[K.mobileData] = v.name }
    suspend fun setNotifyIssues(v: Boolean) = context.store.edit { it[K.notifyIssues] = v }
}
