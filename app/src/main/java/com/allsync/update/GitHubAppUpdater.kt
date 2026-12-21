// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), `update/AppUpdater.kt`, GPL-3.0,
// modifié pour AllSync, 2026-12.
package com.allsync.update

import android.app.Activity
import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.allsync.AllSyncApplication
import com.allsync.R
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject

private val NotesBlock = Regex("""<!--\s*([A-Za-z]{2,3}(?:-[A-Za-z0-9]+)?)[ \t]*\r?\n(.*?)-->""", RegexOption.DOT_MATCHES_ALL)

/**
 * Notes de version en français : le corps d'une release peut cacher chaque traduction dans un commentaire HTML que
 * GitHub n'affiche pas (`<!-- fr` seul sur sa ligne, les notes, puis `-->`) ; sans bloc `fr`, le corps visible.
 */
fun localizedNotes(body: String, language: String = "fr"): String {
    NotesBlock.findAll(body).firstOrNull { it.groupValues[1].substringBefore('-').equals(language, true) }
        ?.let { return it.groupValues[2].trim() }
    return body.replace(NotesBlock, "").trim()
}

/** Compare des versions pointées (« 0.10 » > « 0.9 ») ; le « v » de tête et tout suffixe après « - » sont ignorés. */
fun isNewerVersion(remote: String, local: String): Boolean {
    fun parts(v: String) =
        v.trim().removePrefix("v").removePrefix("V").substringBefore('-').split('.').map { it.filter(Char::isDigit).toIntOrNull() ?: 0 }
    val a = parts(remote)
    val b = parts(local)
    for (i in 0 until maxOf(a.size, b.size)) {
        val x = a.getOrElse(i) { 0 }
        val y = b.getOrElse(i) { 0 }
        if (x != y) return x > y
    }
    return false
}

/**
 * Lit le JSON de `releases/latest` ; null si c'est un brouillon, une préversion, s'il n'a pas d'APK, si l'APK ne
 * vient pas des releases de [repo], ou si la version n'est pas plus récente que [currentVersion].
 */
fun parseRelease(json: String, repo: String, currentVersion: String): UpdateInfo? {
    val o = JSONObject(json)
    if (o.optBoolean("draft") || o.optBoolean("prerelease")) return null
    val tag = o.getString("tag_name")
    val assets = o.optJSONArray("assets") ?: return null
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name").endsWith(".apk", true) } ?: return null
    val url = apk.getString("browser_download_url")
    // Seulement depuis les releases de ce dépôt.
    if (!url.startsWith("https://github.com/$repo/releases/download/")) return null
    return UpdateInfo(
        version = tag.removePrefix("v"), tag = tag, notes = localizedNotes(o.optString("body")), apkUrl = url,
        sizeBytes = apk.optLong("size"),
        sha256 = apk.optString("digest").takeIf { it.startsWith("sha256:") }?.removePrefix("sha256:"),
    ).takeIf { isNewerVersion(tag, currentVersion) }
}

/**
 * Mise à jour dans l'app depuis les releases GitHub de ToftMalone/AllSync (docs/spec/etape2.md §10.1), comme All Radio
 * Tools : « Vérifier » → [check] ; « Mettre à jour » → [download] (SHA-256 vérifié), qui enchaîne sur [install] ;
 * après avoir autorisé l'installation d'apps ([installPermissionIntent]), rappeler [install].
 */
class GitHubAppUpdater(
    private val context: Context,
    private val currentVersion: String,
    private val repo: String = "ToftMalone/AllSync",
    private val apiBase: String = "https://api.github.com",
) : AppUpdater {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    override val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Release plus récente trouvée par la dernière vérification (gardée après « Plus tard »). */
    private val _latest = MutableStateFlow<UpdateInfo?>(null)
    val latest: StateFlow<UpdateInfo?> = _latest.asStateFlow()

    override val lastCheckMs: Long get() = prefs.getLong("last_check", 0L)

    @Volatile private var downloaded: Pair<File, UpdateInfo>? = null

    private val userAgent get() = "AllSync/$currentVersion"

    // ---- Vérification -----------------------------------------------------------------------------------------------

    private val fetchLock = Mutex()
    private var fetches = 0
    private var lastFetch: Result<UpdateInfo?> = Result.success(null)

    /** Demande à GitHub ; un appel arrivé pendant une requête en cours attend et partage son résultat. */
    private suspend fun fetchLatest(): Result<UpdateInfo?> {
        val before = fetches
        return fetchLock.withLock {
            if (fetches != before) return@withLock lastFetch
            val result = try {
                Result.success(requestLatest())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            result.onSuccess {
                prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
                _latest.value = it
            }
            lastFetch = result
            fetches++
            result
        }
    }

    private suspend fun requestLatest(): UpdateInfo? = withContext(Dispatchers.IO) {
        dropLeftovers()
        val c = URL("$apiBase/repos/$repo/releases/latest").openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", userAgent)
        try {
            when (c.responseCode) {
                404 -> null // aucune release publiée
                200 -> parseRelease(c.inputStream.bufferedReader().readText(), repo, currentVersion)
                else -> throw IOException(context.getString(R.string.update_github_answered, c.responseCode))
            }
        } finally {
            c.disconnect()
        }
    }

    override suspend fun check() {
        // Un téléchargement, une autorisation ou une installation en cours passe avant.
        if (!enter(UpdateState.Checking) { !it.inProgress }) return
        val result = try {
            fetchLatest()
        } catch (e: CancellationException) {
            _state.update { if (it is UpdateState.Checking) restState() else it }
            throw e
        }
        _state.update { cur ->
            if (cur.inProgress) cur else result.fold(::found) { e ->
                UpdateState.Failed(
                    context.getString(R.string.update_check_failed, e.message ?: context.getString(R.string.update_network_unavailable)),
                )
            }
        }
    }

    override suspend fun refresh(): Result<UpdateInfo?> {
        val result = fetchLatest()
        result.onSuccess { info ->
            _state.update { cur ->
                // « Vérification… » appartient à celui qui l'a demandée, un échec affiché à l'utilisateur.
                if (cur is UpdateState.Idle || cur is UpdateState.UpToDate || cur is UpdateState.Available) found(info) else cur
            }
        }
        return result
    }

    private fun found(info: UpdateInfo?): UpdateState =
        if (info == null) UpdateState.UpToDate(System.currentTimeMillis()) else UpdateState.Available(info)

    /** Une étape demandée par l'utilisateur est en cours : aucune vérification ne doit la remplacer. */
    private val UpdateState.inProgress: Boolean
        get() = this is UpdateState.Downloading || this is UpdateState.NeedsPermission || this is UpdateState.Installing

    /** L'état quand plus rien n'est en cours : la release déjà trouvée reste proposée. */
    private fun restState(): UpdateState = _latest.value?.let { UpdateState.Available(it) } ?: UpdateState.Idle

    /** Passe à [next] si l'état actuel le permet ; faux (et rien de changé) sinon. */
    private inline fun enter(next: UpdateState, allowed: (UpdateState) -> Boolean): Boolean {
        while (true) {
            val cur = _state.value
            if (!allowed(cur)) return false
            if (_state.compareAndSet(cur, next)) return true
        }
    }

    // ---- Téléchargement --------------------------------------------------------------------------------------------

    override suspend fun download(info: UpdateInfo) {
        // Déjà téléchargé et vérifié (confirmation d'Android laissée sans réponse, installation annulée) : on installe.
        if (downloadedFile(info) != null) return install(info)
        if (!enter(UpdateState.Downloading(info, 0f)) { it !is UpdateState.Downloading && it !is UpdateState.Installing }) return
        val file = try {
            fetchApk(info)
        } catch (e: CancellationException) {
            _state.value = UpdateState.Available(info)
            throw e
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(
                context.getString(R.string.update_download_failed, e.message ?: context.getString(R.string.update_network_error)),
                info,
            )
            return
        }
        downloaded = file to info
        install(info)
    }

    private suspend fun fetchApk(info: UpdateInfo): File = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, APK_DIR).apply { deleteRecursively(); mkdirs() }
        val out = File(dir, "AllSync-${info.tag}.apk")
        val c = URL(info.apkUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", userAgent)
        val digest = MessageDigest.getInstance("SHA-256")
        try {
            if (c.responseCode != 200) throw IOException(context.getString(R.string.update_download_refused, c.responseCode))
            val total = c.contentLengthLong.takeIf { it > 0 } ?: info.sizeBytes
            c.inputStream.use { input ->
                out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    var done = 0L
                    var lastEmit = 0L
                    while (true) {
                        ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        o.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        done += n
                        // Un APK bien plus gros qu'annoncé n'est pas la release : on s'arrête avant de remplir le téléphone.
                        if (done > MAX_APK_BYTES) throw IOException(context.getString(R.string.update_bad_checksum))
                        val now = System.nanoTime()
                        if (total > 0 && now - lastEmit > 100_000_000L) {
                            lastEmit = now
                            _state.value = UpdateState.Downloading(info, (done.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        val hex = digest.digest().joinToString("") { "%02x".format(it) }
        if (info.sha256 != null && !info.sha256.equals(hex, true)) {
            out.delete()
            throw IOException(context.getString(R.string.update_bad_checksum))
        }
        out
    }

    private fun downloadedFile(info: UpdateInfo): File? =
        downloaded?.takeIf { it.second.tag == info.tag && it.first.isFile }?.first

    // ---- Installation ----------------------------------------------------------------------------------------------

    private val installer get() = context.packageManager.packageInstaller

    /** Session d'installation confiée à Android, et sa demande de confirmation si elle est arrivée. Fil principal ou [state]. */
    @Volatile private var sessionId: Int? = null
    @Volatile private var confirmation: Intent? = null
    @Volatile private var confirmationShown = false
    @Volatile private var resumed = false
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    init {
        (context.applicationContext as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            // « Post » : vu même si l'updater est créé pendant le tout premier onResume.
            override fun onActivityPostResumed(activity: Activity) = onAppResumed()
            override fun onActivityResumed(activity: Activity) {}
            override fun onActivityPaused(activity: Activity) { resumed = false }
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
            override fun onActivityStarted(activity: Activity) {}
            override fun onActivityStopped(activity: Activity) {}
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
            override fun onActivityDestroyed(activity: Activity) {}
        })
    }

    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** L'écran système où l'utilisateur autorise AllSync à installer des apps. */
    fun installPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override suspend fun install(info: UpdateInfo) {
        val file = downloadedFile(info) ?: run {
            _state.update { if (it is UpdateState.Installing) it else UpdateState.Failed(context.getString(R.string.update_not_downloaded), info) }
            return
        }
        if (!canInstall()) {
            enter(UpdateState.NeedsPermission(info)) { it !is UpdateState.Installing }
            return
        }
        if (!enter(UpdateState.Installing(info)) { it !is UpdateState.Installing }) return
        if (reopenConfirmation()) return
        var created: Int? = null
        var committed = false
        try {
            withContext(Dispatchers.IO) {
                sessionId?.let { old -> runCatching { installer.abandonSession(old) } }
                sessionId = null
                confirmation = null
                confirmationShown = false
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                    setSize(file.length())
                }
                val id = installer.createSession(params)
                created = id
                installer.openSession(id).use { session ->
                    file.inputStream().use { input ->
                        session.openWrite("update.apk", 0, file.length()).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    ensureActive()
                    val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                    val pi = PendingIntent.getBroadcast(
                        context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    sessionId = id
                    session.commit(pi.intentSender)
                    // Confiée à Android : elle n'est plus à abandonner ici.
                    committed = true
                }
            }
        } catch (e: CancellationException) {
            if (!committed) {
                abandon(created)
                _state.value = UpdateState.Available(info)
            }
            throw e
        } catch (e: Exception) {
            if (!committed) abandon(created)
            _state.value = UpdateState.Failed(context.getString(R.string.update_install_failed, e.message.orEmpty()), info)
        }
    }

    /** Abandonne une session jamais confiée à Android, pour rendre la place qu'elle occupe. */
    private fun abandon(id: Int?) {
        if (id == null) return
        sessionId = null
        runCatching { installer.abandonSession(id) }
    }

    /** Android demande la confirmation de l'utilisateur pour la session [id]. */
    internal fun onConfirmationNeeded(id: Int, confirm: Intent) {
        if (id != sessionId) return
        confirmation = confirm
        confirmationShown = false
        // En arrière-plan, Android ignorerait l'ouverture sans le dire : elle attend le retour dans l'app.
        if (resumed) showConfirmation()
    }

    private fun showConfirmation(): Boolean {
        val confirm = confirmation ?: return false
        confirmationShown = true
        return runCatching { context.startActivity(Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    /** « Installer » alors qu'Android attend encore la réponse : on la redemande, sans tout recommencer. */
    private fun reopenConfirmation(): Boolean {
        val id = sessionId ?: return false
        if (confirmation == null || runCatching { installer.getSessionInfo(id) }.getOrNull() == null) return false
        return showConfirmation()
    }

    internal fun onAppResumed() {
        resumed = true
        if (_state.value !is UpdateState.Installing || confirmation == null) return
        if (!confirmationShown) {
            showConfirmation()
            return
        }
        // Revenu de la confirmation : si Android ne dit rien (fermée sans répondre), « Installer » redevient possible. Elle
        // n'est pas rouverte d'office, ou la refuser tournerait en rond.
        val waiting = sessionId
        handler.postDelayed({
            if (resumed && sessionId == waiting) {
                _state.update { if (it is UpdateState.Installing) UpdateState.Available(it.info) else it }
            }
        }, CONFIRM_GRACE_MS)
    }

    /** Résultat de la session [id] ; celui d'une session oubliée (remplacée, processus d'avant) ne dit plus rien. */
    internal fun onInstallStatus(id: Int, status: Int, message: String?) {
        if (id != sessionId) return
        sessionId = null
        confirmation = null
        val info = downloaded?.second
        // Un refus de l'utilisateur garde l'APK ; toute autre erreur peut venir de lui : le prochain essai le retélécharge.
        if (status != PackageInstaller.STATUS_FAILURE_ABORTED) downloaded = null
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateState.Failed(context.getString(R.string.update_install_cancelled), info)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                UpdateState.Failed(context.getString(R.string.update_signature_differs), info)
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateState.Failed(context.getString(R.string.update_no_space), info)
            else -> UpdateState.Failed(message ?: context.getString(R.string.update_install_failed_code, status), info)
        }
    }

    private val leftoversDropped = AtomicBoolean(false)

    /**
     * Une fois par processus, avant tout téléchargement : ce qu'un processus d'avant a laissé (sessions jamais confiées à
     * Android, ou confiées il y a longtemps, et APK). Une confirmation récente peut être encore à l'écran : on n'y touche pas.
     */
    private fun dropLeftovers() {
        if (!leftoversDropped.compareAndSet(false, true) || _state.value.inProgress || downloaded != null) return
        runCatching {
            val old = System.currentTimeMillis() - OLD_SESSION_MS
            installer.mySessions.filter { !it.isCommitted || it.createdMillis < old }
                .forEach { runCatching { installer.abandonSession(it.sessionId) } }
        }
        runCatching { File(context.cacheDir, APK_DIR).deleteRecursively() }
    }

    /** Une vérification en échec (hors ligne…) sans release à réessayer repasse à « rien » : pas de message au démarrage. */
    override fun forgetFailedCheck() {
        val s = _state.value
        if (s is UpdateState.Failed && s.info == null) _state.compareAndSet(s, restState())
    }

    override fun dismiss() {
        _state.update { if (it is UpdateState.Failed || it is UpdateState.UpToDate) restState() else it }
    }

    companion object {
        const val MAX_APK_BYTES = 400L * 1024 * 1024
        private const val APK_DIR = "updates"

        /** Temps laissé à Android pour dire la réponse de l'utilisateur, une fois revenu dans l'app. */
        private const val CONFIRM_GRACE_MS = 2_000L
        private const val OLD_SESSION_MS = 3_600_000L
    }
}

/** Reçoit l'avancement de l'installateur : montre la confirmation du système si besoin, rapporte le résultat. */
class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val updater = (context.applicationContext as? AllSyncApplication)?.container?.updater as? GitHubAppUpdater ?: return
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            confirm?.let { updater.onConfirmationNeeded(id, it) }
            return
        }
        updater.onInstallStatus(id, status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE))
    }
}
