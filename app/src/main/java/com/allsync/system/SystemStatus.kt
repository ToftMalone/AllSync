package com.allsync.system

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import com.allsync.data.model.PermissionState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Les autorisations de l'app, pour le tableau de bord, Réglages et le moteur (relues à chaque retour dans l'app). */
interface SystemStatus {
    val permissions: StateFlow<PermissionState>

    /** Relit les autorisations (appelé par l'activité à chaque `onResume`, et par le moteur avant une synchro). */
    fun refresh()

    /** Valeurs fixes (tests, banc de captures). */
    class Fixed(state: PermissionState = PermissionState()) : SystemStatus {
        private val flow = MutableStateFlow(state)
        override val permissions: StateFlow<PermissionState> = flow.asStateFlow()
        override fun refresh() {}
        fun set(state: PermissionState) { flow.value = state }
    }
}

/** Lecture réelle sur le téléphone. */
class AndroidSystemStatus(private val context: Context) : SystemStatus {
    private val flow = MutableStateFlow(read())
    override val permissions: StateFlow<PermissionState> = flow.asStateFlow()

    override fun refresh() {
        flow.value = read()
    }

    private fun granted(permission: String) =
        context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private fun read(): PermissionState {
        val power = context.getSystemService(PowerManager::class.java)
        return PermissionState(
            allFilesAccess = Environment.isExternalStorageManager(),
            // Avant Android 17, l'accès au réseau local va avec INTERNET.
            localNetwork = Build.VERSION.SDK_INT < 37 || granted(LOCAL_NETWORK),
            notifications = Build.VERSION.SDK_INT < 33 || granted(Manifest.permission.POST_NOTIFICATIONS),
            batteryOptimized = power?.isIgnoringBatteryOptimizations(context.packageName) == false,
        )
    }

    companion object {
        /** `Manifest.permission.ACCESS_LOCAL_NETWORK` (API 37). */
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
    }
}
