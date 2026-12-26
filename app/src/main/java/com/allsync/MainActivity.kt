// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), GPL-3.0, modifié pour AllSync, 2026-12
package com.allsync

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.quicksettings.TileService
import android.view.SurfaceView
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.window.SplashScreenView
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import com.allsync.notify.UpdateNotifier
import com.allsync.ui.AllSyncApp
import com.allsync.ui.edgeToEdge
import com.allsync.util.inAppLocale

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    // L'app est en français seul, pluriels compris, quelle que soit la langue du téléphone.
    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(newBase.inAppLocale())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // L'écran de lancement s'efface en fondu sur l'app (themes.xml pour son contenu).
        splashScreen.setOnExitAnimationListener { leaveSplashScreen(it, window.decorView) }
        edgeToEdge(vm)
        setContent { AllSyncApp(vm) }
        if (savedInstanceState == null && !intent.isReplayed) openFrom(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openFrom(intent)
    }

    // Autorisations, batterie, Wi-Fi : relus à chaque retour dans l'app (l'utilisateur a pu les changer dans Réglages).
    override fun onResume() {
        super.onResume()
        vm.container.systemStatus.refresh()
        vm.rearmDaily()
        // De retour de l'écran Android « Installer des applis inconnues » : l'installation reprend.
        vm.resumeUpdateInstall()
    }

    /** Toucher une notification de synchro : ouvre Synchro en cours ou le bilan de l'exécution (notify/SyncNotifications). */
    private fun openFrom(intent: Intent?) {
        // Notification « Version X disponible » : la fenêtre de mise à jour s'ouvre.
        if (intent?.action == UpdateNotifier.ACTION_OPEN_UPDATE) {
            vm.showUpdateDialog()
            return
        }
        if (intent?.action == TileService.ACTION_QS_TILE_PREFERENCES) {
            vm.openSettings()
            return
        }
        val jobId = intent?.getLongExtra(EXTRA_JOB_ID, -1L)?.takeIf { it > 0 } ?: return
        when (intent.action) {
            ACTION_OPEN_RUN -> vm.openRun(jobId)
            ACTION_OPEN_RESULT -> vm.openResult(jobId, intent.getLongExtra(EXTRA_RUN_ID, -1L))
        }
    }

    private companion object {
        // Mêmes valeurs que SyncNotifications.
        const val ACTION_OPEN_RUN = "com.allsync.action.OPEN_RUN"
        const val ACTION_OPEN_RESULT = "com.allsync.action.OPEN_RESULT"
        const val EXTRA_JOB_ID = "com.allsync.extra.JOB_ID"
        const val EXTRA_RUN_ID = "com.allsync.extra.RUN_ID"
    }
}

/**
 * Vrai pour l'app rouverte depuis les applications récentes : Android rejoue l'intent qui l'avait lancée, et la
 * notification touchée la veille rouvrirait son bilan.
 */
internal val Intent.isReplayed: Boolean get() = flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0

/**
 * Sortie de l'écran de lancement (ART) : l'icône finit son animation (attente plafonnée), puis elle grandit un peu
 * pendant que l'écran s'efface. Une fois sa sortie écoutée, le système ne retire plus l'écran lui-même : `remove()`
 * est garanti, erreurs comprises.
 */
internal fun leaveSplashScreen(splash: SplashScreenView, host: View) {
    val start = splash.iconAnimationStart
    val duration = splash.iconAnimationDuration
    val remaining = if (start != null && duration != null) {
        (start.toEpochMilli() + duration.toMillis() - System.currentTimeMillis()).coerceIn(0L, SPLASH_MAX_WAIT_MS)
    } else 0L
    val icon = splash.iconView
    val exit = ValueAnimator.ofFloat(0f, 1f).apply {
        this.duration = SPLASH_EXIT_MS
        interpolator = AccelerateDecelerateInterpolator()
        addUpdateListener { anim ->
            val f = anim.animatedValue as Float
            runCatching {
                splash.alpha = 1f - f
                // Une icône animée est une SurfaceView, qui ne suit pas l'opacité de ses parents d'elle-même.
                if (icon is SurfaceView) icon.alpha = 1f - f
                icon?.scaleX = 1f + SPLASH_ICON_GROWTH * f
                icon?.scaleY = 1f + SPLASH_ICON_GROWTH * f
            }.onFailure { anim.cancel() }
        }
        // Appelé aussi après une annulation.
        addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                splash.remove()
            }
        })
    }
    host.postDelayed({ runCatching { exit.start() }.onFailure { splash.remove() } }, remaining)
}

/** Attente maximale de la fin de l'animation de l'icône (1 000 ms, plus une marge). */
private const val SPLASH_MAX_WAIT_MS = 1_200L

/** Durée du fondu de l'écran de lancement. */
internal const val SPLASH_EXIT_MS = 280L

/** L'icône grandit de 15 % pendant le fondu. */
internal const val SPLASH_ICON_GROWTH = 0.15f
