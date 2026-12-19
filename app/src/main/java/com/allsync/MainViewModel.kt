package com.allsync

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.allsync.data.AppSettings
import com.allsync.data.SettingsRepository
import com.allsync.nav.NavState
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** État de l'app partagé par tous les écrans : réglages, navigation. */
class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val g = app as AllSyncApplication

    /** Null tant que DataStore n'a pas répondu (rien n'est dessiné avant, pour ne pas flasher l'accueil). */
    val settings: StateFlow<AppSettings?> = g.settings.settings.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val nav = Navigator()

    /** Modifie les réglages (DataStore), hors du fil principal. */
    fun updateSettings(block: suspend SettingsRepository.() -> Unit) {
        viewModelScope.launch { g.settings.block() }
    }

    /**
     * Fin du parcours d'accueil : l'app s'ouvre sur l'Accueil, ou directement sur [then] (« Créer un job vide », idée de
     * premier job).
     */
    fun finishOnboarding(then: Screen? = null) {
        nav.reset(NavState())
        if (then != null) nav.open(then)
        updateSettings { setOnboardingDone() }
    }
}
