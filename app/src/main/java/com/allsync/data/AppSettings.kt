package com.allsync.data

/** Thème choisi dans Réglages : Système, Clair ou Sombre. */
enum class ThemeMode { System, Light, Dark }

/** Usage des données mobiles par les synchros (Réglages › Données mobiles). */
enum class MobileDataUse {
    Never, Always;

    companion object {
        /**
         * Le choix nommé [name], gardé sur le téléphone ou lu dans un export ; null s'il est inconnu. « Fichiers de moins
         * de 10 Mo » (`SmallFiles`, jusqu'à la v0.6) n'a jamais rien laissé partir en données mobiles : c'est [Never].
         */
        fun named(name: String): MobileDataUse? =
            if (name == "SmallFiles") Never else entries.firstOrNull { it.name == name }
    }
}

/** Réglages de l'app, gardés dans DataStore (voir [SettingsRepository]). */
data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Couleurs tirées du fond d'écran (Material You), activées par défaut. */
    val dynamicColor: Boolean = true,
    val onboardingDone: Boolean = false,
    /** Synchronisation en arrière-plan (Réglages › Synchronisation). */
    val backgroundSync: Boolean = true,
    val mobileData: MobileDataUse = MobileDataUse.Never,
    /** Notification des conflits et des erreurs. */
    val notifyIssues: Boolean = true,
)
