package com.allsync

import android.app.Application
import com.allsync.data.SettingsRepository
import com.allsync.util.Res

/** Point d'entrée du processus : porte les dépôts partagés par toute l'app. */
open class AllSyncApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Res.context = this
    }

    open val settings by lazy { SettingsRepository(this) }
}
