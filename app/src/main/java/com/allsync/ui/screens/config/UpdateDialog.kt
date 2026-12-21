package com.allsync.ui.screens.config

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.BuildConfig
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.ui.components.Symbol
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.update.UpdateInfo
import com.allsync.update.UpdateState
import com.allsync.util.formatBytes
import kotlinx.coroutines.launch

/**
 * La fenêtre de mise à jour, comme celle d'All Radio Tools : au démarrage, si GitHub a une version plus récente,
 * « Version X disponible » avec ses nouveautés, « Installer » et « Plus tard ». « Installer » garde la même fenêtre :
 * elle suit le téléchargement, l'autorisation d'installer des apps, l'installation, et un éventuel échec.
 */
@Composable
fun UpdateDialog(vm: MainViewModel) {
    val open by vm.updateDialog.collectAsStateWithLifecycle()
    if (!open) return
    val updater = vm.container.updater
    val state by updater.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // De retour de l'écran Android « Installer des applis inconnues » : on reprend l'installation.
    DisposableEffect(lifecycle, state) {
        val observer = LifecycleEventObserver { _, e ->
            val s = state
            if (e == Lifecycle.Event.ON_RESUME && s is UpdateState.NeedsPermission && updater.canInstall()) {
                scope.launch { updater.install(s.info) }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    val hide = { vm.hideUpdateDialog() }
    when (val s = state) {
        is UpdateState.Available -> AlertDialog(
            onDismissRequest = hide,
            icon = { Symbol(Sym.Download, size = 28.dp, tint = cs.primary, description = null) },
            title = { Text(stringResource(R.string.update_dialog_title, s.info.version)) },
            text = { AvailableContent(s.info) },
            confirmButton = {
                TextButton({ scope.launch { updater.download(s.info) } }) { Text(stringResource(R.string.update_dialog_install)) }
            },
            dismissButton = { TextButton(hide) { Text(stringResource(R.string.update_dialog_later)) } },
        )
        is UpdateState.Downloading -> AlertDialog(
            onDismissRequest = hide,
            icon = { Symbol(Sym.Download, size = 28.dp, tint = cs.primary, description = null) },
            title = { Text(stringResource(R.string.update_dialog_downloading_title, s.info.version)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(R.string.update_dialog_downloading, (s.progress * 100).toInt().coerceIn(0, 100)),
                        style = rf(14, 20), color = cs.onSurfaceVariant,
                    )
                    LinearProgressIndicator(progress = { s.progress }, Modifier.fillMaxWidth())
                }
            },
            confirmButton = { TextButton(hide) { Text(stringResource(R.string.update_dialog_hide)) } },
        )
        is UpdateState.NeedsPermission -> AlertDialog(
            onDismissRequest = hide,
            icon = { Symbol(Sym.Lock, size = 28.dp, tint = cs.primary, description = null) },
            title = { Text(stringResource(R.string.update_dialog_permission_title)) },
            text = {
                Text(stringResource(R.string.update_dialog_permission, s.info.version), style = rf(14, 20), color = cs.onSurfaceVariant)
            },
            confirmButton = {
                TextButton({
                    runCatching {
                        context.startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }) { Text(stringResource(R.string.update_dialog_open_setting)) }
            },
            dismissButton = { TextButton(hide) { Text(stringResource(R.string.update_dialog_later)) } },
        )
        is UpdateState.Installing -> AlertDialog(
            onDismissRequest = hide,
            icon = { Symbol(Sym.Download, size = 28.dp, tint = cs.primary, description = null) },
            title = { Text(stringResource(R.string.update_dialog_installing_title, s.info.version)) },
            text = { Text(stringResource(R.string.update_dialog_installing), style = rf(14, 20), color = cs.onSurfaceVariant) },
            confirmButton = { TextButton(hide) { Text(stringResource(R.string.update_dialog_hide)) } },
        )
        is UpdateState.Failed -> AlertDialog(
            onDismissRequest = { updater.dismiss(); hide() },
            icon = { Symbol(Sym.Error, size = 28.dp, tint = cs.error, description = null) },
            title = { Text(stringResource(R.string.update_dialog_failed_title)) },
            text = { Text(s.message, style = rf(14, 20), color = cs.onSurfaceVariant) },
            confirmButton = {
                val info = s.info
                if (info != null) TextButton({ scope.launch { updater.download(info) } }) { Text(stringResource(R.string.update_dialog_retry)) }
            },
            dismissButton = { TextButton({ updater.dismiss(); hide() }) { Text(stringResource(R.string.update_dialog_close)) } },
        )
        // Rien à proposer (à jour, installée) : la fenêtre se ferme d'elle-même.
        else -> Unit
    }
}

@Composable
internal fun AvailableContent(info: UpdateInfo) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val size = if (info.sizeBytes > 0) " " + stringResource(R.string.update_dialog_size, formatBytes(info.sizeBytes)) else ""
        Text(
            stringResource(R.string.update_dialog_current, BuildConfig.VERSION_NAME) + size,
            style = rf(14, 20), color = cs.onSurfaceVariant,
        )
        Text(stringResource(R.string.update_dialog_whats_new), style = rf(14, 20, 600))
        Column(
            Modifier.fillMaxWidth().heightIn(max = 320.dp).clip(RoundedCornerShape(16.dp)).background(cs.surfaceContainerLowest)
                .verticalScroll(rememberScrollState()).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (changelogSections(info.notes).isEmpty()) {
                Text(stringResource(R.string.update_dialog_no_notes), style = rf(13, 18), color = cs.onSurfaceVariant)
            } else {
                ChangelogList(info.notes, 13)
            }
        }
    }
}

/** Un point des notes ; [sub] pour un point imbriqué sous le précédent. */
internal data class ChangelogItem(val text: String, val sub: Boolean = false)

/** Une partie des notes sous son titre (« ✨ Nouveautés », « 🐛 Résolutions de bugs »…), ou sans titre. */
internal data class ChangelogSection(val title: String?, val items: List<ChangelogItem>)

/** Les notes de version coupées à leurs titres Markdown, chaque partie en puces (les imbriquées marquées) ou paragraphes. */
internal fun changelogSections(notes: String): List<ChangelogSection> {
    val out = ArrayList<ChangelogSection>()
    var title: String? = null
    var items = ArrayList<ChangelogItem>()
    fun close() {
        if (items.isNotEmpty() || title != null) out += ChangelogSection(title, items)
        items = ArrayList()
    }
    fun isBullet(t: String) = t.startsWith("- ") || t.startsWith("* ") || t.startsWith("• ")
    val raw = notes.replace("\r", "").lines()
    val anyBullet = raw.any { isBullet(it.trim()) }
    for (line in raw) {
        val t = line.trim()
        if (t.isEmpty()) continue
        if (t.startsWith("#")) {
            close()
            title = t.trimStart('#').trim().ifEmpty { null }
            continue
        }
        val bullet = isBullet(t)
        val text = (if (bullet) t.substring(2) else t).replace("**", "").replace("`", "").trim()
        if (text.isEmpty()) continue
        val indent = line.length - line.trimStart().length
        // Une ligne de suite d'une puce prolonge cette puce.
        if (!bullet && anyBullet && items.isNotEmpty()) items[items.size - 1] = items.last().copy(text = items.last().text + " " + text)
        else items += ChangelogItem(text, bullet && indent >= 2)
    }
    close()
    return out.filter { it.items.isNotEmpty() }
}

/** Les notes en liste sous leurs titres de partie. */
@Composable
internal fun ChangelogList(notes: String, size: Int = 14) {
    val sections = changelogSections(notes)
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        sections.forEachIndexed { i, sec ->
            sec.title?.let {
                Text(it, Modifier.padding(top = if (i == 0) 0.dp else 6.dp), style = rf(size + 1, size + 7, 700), color = cs.primary)
            }
            sec.items.forEach { item ->
                Row(Modifier.padding(start = if (item.sub) 18.dp else 0.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (item.sub) "◦" else "•", style = rf(size, size + 6, 700), color = cs.primary)
                    Text(item.text, Modifier.weight(1f), style = rf(size, size + 6))
                }
            }
        }
    }
}
