package com.allsync.exec

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.content.edit
import com.allsync.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * La tuile « Synchro auto » des réglages rapides : le même réglage que Réglages › Synchronisation › En arrière-plan, lu et
 * écrit au même endroit. Elle suit le réglage tant que le volet est ouvert, et marche aussi sur l'écran verrouillé (elle ne
 * montre rien de privé). Un appui long ouvre les Réglages de l'app (MainActivity).
 */
class QuickTileService : TileService() {
    private val scope: CoroutineScope = MainScope()
    private var watching: Job? = null

    override fun onStartListening() {
        QuickTile.setAdded(this, true)
        watching?.cancel()
        watching = scope.launch(Dispatchers.Main.immediate) {
            applicationContext.appContainer.settings.settings.map { it.backgroundSync }.distinctUntilChanged().collect(::show)
        }
    }

    override fun onStopListening() {
        watching?.cancel()
        watching = null
    }

    override fun onClick() {
        val c = applicationContext.appContainer
        // Dans la portée de l'app : fermer le volet ne laisse pas les planifications à moitié changées.
        applicationContext.appScope.launch {
            try {
                c.settings.toggleBackgroundSync()
                c.scheduler.rescheduleAll()
            } catch (e: Exception) {
                Log.w(SyncExecution.TAG, "Tuile « Synchro auto »", e)
            }
        }
    }

    override fun onTileAdded() = QuickTile.setAdded(this, true)

    override fun onTileRemoved() = QuickTile.setAdded(this, false)

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun show(on: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.exec_tile_label)
        tile.subtitle = getString(if (on) R.string.exec_tile_on else R.string.exec_tile_off)
        tile.updateTile()
    }
}

/** La tuile est-elle dans les réglages rapides (Android le dit au service quand elle y est mise ou retirée) ; l'y ajouter. */
object QuickTile {
    private fun prefs(context: Context) = context.getSharedPreferences("allsync_quick_tile", Context.MODE_PRIVATE)

    fun isAdded(context: Context): Boolean = prefs(context).getBoolean("added", false)

    internal fun setAdded(context: Context, added: Boolean) {
        if (isAdded(context) != added) prefs(context).edit { putBoolean("added", added) }
    }

    /** Demande à Android (13 et plus) d'ajouter la tuile : il pose lui-même la question. [onResult] reçoit [isAdded] après. */
    @RequiresApi(33)
    fun requestAdd(context: Context, onResult: (Boolean) -> Unit) {
        val bar = context.getSystemService(StatusBarManager::class.java) ?: return
        bar.requestAddTileService(
            ComponentName(context, QuickTileService::class.java),
            context.getString(R.string.exec_tile_label),
            Icon.createWithResource(context, R.drawable.ic_stat_sync),
            context.mainExecutor,
        ) { result ->
            when (result) {
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED,
                -> setAdded(context, true)
                StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> setAdded(context, false)
            }
            onResult(isAdded(context))
        }
    }
}
