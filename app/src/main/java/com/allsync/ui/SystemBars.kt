package com.allsync.ui

import android.content.res.Configuration
import android.graphics.Color
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import com.allsync.MainViewModel
import com.allsync.data.ThemeMode

/**
 * App bord à bord, avec une heure, une batterie et une navigation lisibles sur le thème de l'app (Réglages › Thème), qui
 * n'est pas forcément celui du téléphone. À rappeler quand le thème change (AllSyncApp) ; après un changement de
 * configuration, c'est le premier appel qui est rejoué : le thème est donc relu à chaque fois.
 */
fun ComponentActivity.edgeToEdge(vm: MainViewModel) {
    val style = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { resources ->
        when (vm.settings.value?.theme) {
            ThemeMode.Light -> false
            ThemeMode.Dark -> true
            ThemeMode.System, null ->
                resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        }
    }
    enableEdgeToEdge(style, style)
}
