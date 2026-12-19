package com.allsync

import android.app.Application
import com.allsync.data.AllSyncRepository
import com.allsync.data.SettingsRepository
import com.allsync.data.fake.FakeRepository
import com.allsync.util.Res
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Point d'entrée du processus : porte les dépôts partagés par toute l'app. */
open class AllSyncApplication : Application() {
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
