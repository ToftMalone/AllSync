package com.allsync

import android.app.Application
import android.content.Context
import com.allsync.data.AllSyncRepository
import com.allsync.data.SettingsRepository
import com.allsync.di.AppContainer
import com.allsync.di.DefaultAppContainer
import com.allsync.util.AppLocale
import com.allsync.util.Res
import com.allsync.util.inAppLocale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.util.Locale

/** Point d'entrée du processus : porte les dépôts partagés par toute l'app. */
open class AllSyncApplication : Application() {
    // Les textes construits hors des écrans (Res) suivent aussi le français, et les formats par défaut avec eux.
    override fun attachBaseContext(base: Context) {
        Locale.setDefault(AppLocale)
        super.attachBaseContext(base.inAppLocale())
    }

    override fun onCreate() {
        super.onCreate()
        Res.context = this
    }

    /** Portée des travaux qui survivent aux écrans (synchros, analyses, tests de joignabilité). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** Les objets partagés (docs/spec/etape2.md §2.2) ; le banc de captures et les tests le remplacent. */
    open val container: AppContainer by lazy { DefaultAppContainer(this, appScope) }

    open val settings: SettingsRepository get() = container.settings

    /** Room + moteur dans l'app ; FakeRepository (valeurs des maquettes) dans le banc de captures. */
    open val repository: AllSyncRepository get() = container.repository
}
