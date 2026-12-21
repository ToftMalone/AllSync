package com.allsync.update

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Une release GitHub plus récente que la version installée. */
data class UpdateInfo(
    val version: String,
    val tag: String,
    val notes: String,
    val apkUrl: String,
    val sizeBytes: Long,
    /** SHA-256 hexadécimal annoncé par GitHub pour l'APK, s'il existe. */
    val sha256: String?,
)

/** États de la mise à jour, comme All Radio Tools (`update/AppUpdater.kt`). */
sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class UpToDate(val checkedAtMs: Long) : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo, val progress: Float) : UpdateState
    data class NeedsPermission(val info: UpdateInfo) : UpdateState
    data class Installing(val info: UpdateInfo) : UpdateState
    data class Failed(val message: String, val info: UpdateInfo? = null) : UpdateState
}

/**
 * Mise à jour dans l'app depuis les releases GitHub de ToftMalone/AllSync (lot D : portage de
 * `ART/update/AppUpdater.kt`, docs/spec/etape2.md §10).
 */
interface AppUpdater {
    val state: StateFlow<UpdateState>

    /** Heure de la dernière vérification réussie (époque, en ms), 0 si aucune. */
    val lastCheckMs: Long get() = 0L

    /** Cherche une release plus récente (« Vérifier »). */
    suspend fun check()

    /** Télécharge l'APK de [info] et vérifie son SHA-256. */
    suspend fun download(info: UpdateInfo)

    /** Confie l'APK téléchargé à l'installateur du système. */
    suspend fun install(info: UpdateInfo)

    /** Android autorise-t-il AllSync à installer des apps ? */
    fun canInstall(): Boolean = true

    /** Oublie l'échec d'une vérification faite sans que l'utilisateur la demande : hors ligne, rien à signaler. */
    fun forgetFailedCheck() {}

    /** Referme un échec ou un « à jour » affiché. */
    fun dismiss() {}

    /** Aucune mise à jour (tests, banc). */
    object None : AppUpdater {
        private val flow = MutableStateFlow<UpdateState>(UpdateState.Idle)
        override val state: StateFlow<UpdateState> = flow.asStateFlow()
        override suspend fun check() {}
        override suspend fun download(info: UpdateInfo) {}
        override suspend fun install(info: UpdateInfo) {}
    }
}
