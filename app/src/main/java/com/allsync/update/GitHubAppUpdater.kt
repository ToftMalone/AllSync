// Adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools), `update/AppUpdater.kt`, GPL-3.0,
// modifié pour AllSync, 2026-12.
package com.allsync.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import com.allsync.AllSyncApplication
import com.allsync.R
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
) : AppUpdater {
    private val prefs = context.getSharedPreferences("updates", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    override val state: StateFlow<UpdateState> = _state.asStateFlow()

    /** Release plus récente trouvée par la dernière vérification (gardée après « Plus tard »). */
    private val _latest = MutableStateFlow<UpdateInfo?>(null)
    val latest: StateFlow<UpdateInfo?> = _latest.asStateFlow()

    override val lastCheckMs: Long get() = prefs.getLong("last_check", 0L)

    private var downloaded: Pair<File, UpdateInfo>? = null

    private val userAgent get() = "AllSync/$currentVersion"

    override suspend fun check() {
        val busy = _state.value
        if (busy is UpdateState.Checking || busy is UpdateState.Downloading || busy is UpdateState.Installing) return
        _state.value = UpdateState.Checking
        val info = try {
            withContext(Dispatchers.IO) {
                val c = URL("https://api.github.com/repos/$repo/releases/latest").openConnection() as HttpURLConnection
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
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(
                context.getString(R.string.update_check_failed, e.message ?: context.getString(R.string.update_network_unavailable)),
            )
            return
        }
        prefs.edit().putLong("last_check", System.currentTimeMillis()).apply()
        _latest.value = info
        _state.value = if (info == null) UpdateState.UpToDate(System.currentTimeMillis()) else UpdateState.Available(info)
    }

    override suspend fun download(info: UpdateInfo) {
        val busy = _state.value
        if (busy is UpdateState.Downloading || busy is UpdateState.Installing) return
        _state.value = UpdateState.Downloading(info, 0f)
        val file = try {
            withContext(Dispatchers.IO) {
                val dir = File(context.cacheDir, "updates").apply { deleteRecursively(); mkdirs() }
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

    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    /** L'écran système où l'utilisateur autorise AllSync à installer des apps. */
    fun installPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    override suspend fun install(info: UpdateInfo) {
        val (file, pendingInfo) = downloaded?.takeIf { it.second.tag == info.tag && it.first.isFile } ?: run {
            _state.value = UpdateState.Failed(context.getString(R.string.update_not_downloaded), info)
            return
        }
        if (_state.value is UpdateState.Installing) return
        if (!canInstall()) {
            _state.value = UpdateState.NeedsPermission(pendingInfo)
            return
        }
        _state.value = UpdateState.Installing(pendingInfo)
        try {
            withContext(Dispatchers.IO) {
                val installer = context.packageManager.packageInstaller
                val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
                    setAppPackageName(context.packageName)
                    setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
                }
                val id = installer.createSession(params)
                installer.openSession(id).use { session ->
                    file.inputStream().use { input ->
                        session.openWrite("update.apk", 0, file.length()).use { out ->
                            input.copyTo(out)
                            session.fsync(out)
                        }
                    }
                    val intent = Intent(context, InstallResultReceiver::class.java).setPackage(context.packageName)
                    val pi = PendingIntent.getBroadcast(
                        context, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
                    )
                    session.commit(pi.intentSender)
                }
            }
        } catch (e: Exception) {
            _state.value = UpdateState.Failed(context.getString(R.string.update_install_failed, e.message.orEmpty()), pendingInfo)
        }
    }

    internal fun onInstallStatus(status: Int, message: String?) {
        val info = downloaded?.second
        _state.value = when (status) {
            PackageInstaller.STATUS_SUCCESS -> UpdateState.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> UpdateState.Failed(context.getString(R.string.update_install_cancelled), info)
            PackageInstaller.STATUS_FAILURE_CONFLICT, PackageInstaller.STATUS_FAILURE_INCOMPATIBLE ->
                UpdateState.Failed(context.getString(R.string.update_signature_differs), info)
            PackageInstaller.STATUS_FAILURE_STORAGE -> UpdateState.Failed(context.getString(R.string.update_no_space), info)
            else -> UpdateState.Failed(message ?: context.getString(R.string.update_install_failed_code, status), info)
        }
    }

    /** Une vérification en échec (hors ligne…) sans release à réessayer repasse à « rien » : pas de message au démarrage. */
    override fun forgetFailedCheck() {
        val s = _state.value
        if (s is UpdateState.Failed && s.info == null) _state.value = UpdateState.Idle
    }

    override fun dismiss() {
        if (_state.value is UpdateState.Failed || _state.value is UpdateState.UpToDate) _state.value = UpdateState.Idle
    }

    companion object {
        const val MAX_APK_BYTES = 400L * 1024 * 1024
    }
}

/** Reçoit l'avancement de l'installateur : montre la confirmation du système si besoin, rapporte le résultat. */
class InstallResultReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val app = context.applicationContext as? AllSyncApplication ?: return
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val confirm = if (Build.VERSION.SDK_INT >= 33) {
                intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
            } else {
                intent.getParcelableExtra(Intent.EXTRA_INTENT)
            }
            confirm?.let { context.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return
        }
        (app.container.updater as? GitHubAppUpdater)?.onInstallStatus(
            status, intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE),
        )
    }
}
