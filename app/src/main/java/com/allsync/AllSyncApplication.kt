package com.allsync

import android.app.Application
import android.content.Context
import com.allsync.data.AllSyncRepository
import com.allsync.data.SettingsRepository
import com.allsync.data.fake.FakeRepository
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

    /** Portée des travaux qui survivent aux écrans (synchros simulées). */
    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    open val settings by lazy { SettingsRepository(this) }

    /** Étape 1 : données fictives des maquettes ; le moteur réel la remplacera. */
    open val repository: AllSyncRepository by lazy { FakeRepository(appScope) }
}
