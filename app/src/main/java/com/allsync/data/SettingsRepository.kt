// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.store: DataStore<Preferences> by preferencesDataStore("settings")

/** Réglages de l'app dans DataStore « settings ». */
class SettingsRepository(private val context: Context) {
    private object K {
        val theme = stringPreferencesKey("theme")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val haptics = booleanPreferencesKey("haptics")
        val onboarding = booleanPreferencesKey("onboarding_done")
        val backgroundSync = booleanPreferencesKey("background_sync")
        val mobileData = stringPreferencesKey("mobile_data")
        val notifyIssues = booleanPreferencesKey("notify_issues")
    }

    val settings: Flow<AppSettings> = context.store.data.map { p ->
        val d = AppSettings()
        AppSettings(
            theme = p[K.theme]?.let { runCatching { ThemeMode.valueOf(it) }.getOrNull() } ?: d.theme,
            dynamicColor = p[K.dynamicColor] ?: d.dynamicColor,
            haptics = p[K.haptics] ?: d.haptics,
            onboardingDone = p[K.onboarding] ?: d.onboardingDone,
            backgroundSync = p[K.backgroundSync] ?: d.backgroundSync,
            mobileData = p[K.mobileData]?.let { runCatching { MobileDataUse.valueOf(it) }.getOrNull() } ?: d.mobileData,
            notifyIssues = p[K.notifyIssues] ?: d.notifyIssues,
        )
    }

    suspend fun setTheme(v: ThemeMode) = context.store.edit { it[K.theme] = v.name }
    suspend fun setDynamicColor(v: Boolean) = context.store.edit { it[K.dynamicColor] = v }
    suspend fun setHaptics(v: Boolean) = context.store.edit { it[K.haptics] = v }
    suspend fun setOnboardingDone(done: Boolean = true) = context.store.edit { it[K.onboarding] = done }
    suspend fun setBackgroundSync(v: Boolean) = context.store.edit { it[K.backgroundSync] = v }
    suspend fun setMobileData(v: MobileDataUse) = context.store.edit { it[K.mobileData] = v.name }
    suspend fun setNotifyIssues(v: Boolean) = context.store.edit { it[K.notifyIssues] = v }
}
