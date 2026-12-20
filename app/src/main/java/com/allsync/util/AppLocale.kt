package com.allsync.util

import android.content.Context
import android.content.res.Configuration
import android.os.LocaleList
import java.util.Locale

/**
 * La langue de l'app : le français, quelle que soit celle du téléphone. Les textes n'existent qu'en français, mais
 * Android accorde les pluriels selon la langue de la configuration : un téléphone en anglais afficherait « 0 conflits ».
 */
val AppLocale: Locale = Locale.FRANCE

/**
 * Ce contexte avec la configuration en [AppLocale] (pluriels, formats, sens de lecture). À appliquer dans
 * `attachBaseContext` de l'application et de chaque activité : fonctionne dès l'API 31, sans AppCompat.
 */
fun Context.inAppLocale(): Context {
    val config = Configuration(resources.configuration)
    config.setLocales(LocaleList(AppLocale))
    return createConfigurationContext(config)
}
