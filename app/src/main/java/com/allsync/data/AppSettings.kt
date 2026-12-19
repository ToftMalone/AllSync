package com.allsync.data

/** Thème choisi dans Réglages : Système, Clair ou Sombre. */
enum class ThemeMode { System, Light, Dark }

/** Usage des données mobiles par les synchros (Réglages › Données mobiles). */
enum class MobileDataUse { Never, SmallFiles, Always }

/** Réglages de l'app, gardés dans DataStore (voir [SettingsRepository]). */
data class AppSettings(
    val theme: ThemeMode = ThemeMode.System,
    /** Couleurs tirées du fond d'écran (Material You), activées par défaut. */
    val dynamicColor: Boolean = true,
    /** Retours haptiques ; pas de réglage visible pour l'instant (absent de la maquette). */
    val haptics: Boolean = true,
    val onboardingDone: Boolean = false,
    /** Synchronisation en arrière-plan (Réglages › Synchronisation). */
    val backgroundSync: Boolean = true,
    val mobileData: MobileDataUse = MobileDataUse.Never,
    /** Notification des conflits et des erreurs. */
    val notifyIssues: Boolean = true,
)
