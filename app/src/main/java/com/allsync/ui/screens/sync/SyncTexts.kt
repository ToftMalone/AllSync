package com.allsync.ui.screens.sync

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.MobileDataUse
import com.allsync.data.model.FileKind
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.data.model.IntervalWording
import com.allsync.data.model.SyncInterval
import com.allsync.data.model.SyncMethod
import com.allsync.data.model.Triggers
import com.allsync.ui.components.RowChevron
import com.allsync.ui.components.Symbol
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import java.time.Duration
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlinx.coroutines.delay

// Textes et petites briques communs aux écrans du parcours « Synchroniser ».

internal val TimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.FRENCH)
internal val DayFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("d MMM", Locale.FRENCH)

/** L'heure courante, rafraîchie toutes les 30 s (« il y a 8 min », « dans 12 min »). */
@Composable
internal fun rememberNow(): LocalDateTime {
    val now by produceState(AppClock.now()) {
        while (true) {
            delay(30_000)
            value = AppClock.now()
        }
    }
    return now
}

/**
 * La dernière valeur non nulle de [value] : un écran qui se ferme (fondu enchaîné) garde ce qu'il montrait quand son
 * job ou sa synchro disparaît des données (job supprimé, synchro finie).
 */
@Composable
internal fun <T : Any> rememberLast(value: T?): T? {
    val last = remember { arrayOfNulls<Any>(1) }
    if (value != null) last[0] = value
    @Suppress("UNCHECKED_CAST")
    return last[0] as T?
}

@Composable
internal fun methodName(method: SyncMethod): String = stringResource(
    when (method) {
        SyncMethod.TwoWay -> R.string.sync_method_two_way
        SyncMethod.SendOnly -> R.string.sync_method_send_only
        SyncMethod.SendThenDelete -> R.string.sync_method_send_then_delete
        SyncMethod.SendMirror -> R.string.sync_method_send_mirror
        SyncMethod.ReceiveOnly -> R.string.sync_method_receive_only
        SyncMethod.ReceiveThenDelete -> R.string.sync_method_receive_then_delete
        SyncMethod.ReceiveMirror -> R.string.sync_method_receive_mirror
    },
)

/** L'explication d'une ligne d'une méthode (sélecteur de Nouveau job 2, Détail du job). */
@Composable
internal fun methodDetail(method: SyncMethod): String = stringResource(
    when (method) {
        SyncMethod.TwoWay -> R.string.sync_method_two_way_detail
        SyncMethod.SendOnly -> R.string.sync_method_send_only_detail
        SyncMethod.SendThenDelete -> R.string.sync_method_send_then_delete_detail
        SyncMethod.SendMirror -> R.string.sync_method_send_mirror_detail
        SyncMethod.ReceiveOnly -> R.string.sync_method_receive_only_detail
        SyncMethod.ReceiveThenDelete -> R.string.sync_method_receive_then_delete_detail
        SyncMethod.ReceiveMirror -> R.string.sync_method_receive_mirror_detail
    },
)

/**
 * Icône d'une méthode, la même dans Nouveau job 2 et le Détail du job : `sync_alt` à double sens, `upload` / `download`
 * pour une copie, `move_up` / `move_down` pour « … puis supprimer » (le fichier quitte le côté qui envoie), `flip` pour
 * un miroir (le groupe « Envoi » ou « Réception » dit le sens).
 */
internal fun methodIcon(method: SyncMethod): String = when (method) {
    SyncMethod.TwoWay -> Sym.SyncAlt
    SyncMethod.SendOnly -> Sym.Upload
    SyncMethod.SendThenDelete -> Sym.MoveUp
    SyncMethod.SendMirror -> Sym.Flip
    SyncMethod.ReceiveOnly -> Sym.Download
    SyncMethod.ReceiveThenDelete -> Sym.MoveDown
    SyncMethod.ReceiveMirror -> Sym.Flip
}

/** Protocole d'un stockage distant (« SMB », « WebDAV », « FTPS »), null pour le téléphone. */
@Composable
internal fun protocolName(storage: Storage): String? = when (storage.type) {
    StorageType.PHONE -> null
    StorageType.SMB -> stringResource(R.string.sync_proto_smb)
    StorageType.SFTP -> stringResource(R.string.sync_proto_sftp)
    StorageType.WEBDAV -> stringResource(R.string.sync_proto_webdav)
    StorageType.FTP -> stringResource(if (storage.secure) R.string.sync_proto_ftps else R.string.sync_proto_ftp)
}

/**
 * « Toutes les 15 min », « Toutes les heures », « Toutes les 2 h », « Toutes les 1 h 30 », « Chaque jour », « Tous les
 * 3 jours » (règle : [IntervalWording]).
 */
@Composable
internal fun intervalText(interval: SyncInterval): String = LocalResources.current.intervalText(interval)

/** [intervalText] hors composition (et pour les tests). */
internal fun Resources.intervalText(interval: SyncInterval): String = when (val w = IntervalWording.of(interval)) {
    is IntervalWording.Minutes -> getQuantityString(R.plurals.sync_interval_minutes, w.minutes, w.minutes)
    is IntervalWording.Hours ->
        if (w.hours == 1) getString(R.string.sync_interval_hourly)
        else getQuantityString(R.plurals.sync_interval_hours, w.hours, w.hours)
    is IntervalWording.HoursMinutes -> getString(R.string.sync_interval_hours_minutes, w.hours, w.minutes)
    is IntervalWording.Days ->
        if (w.days == 1) getString(R.string.sync_interval_daily)
        else getQuantityString(R.plurals.sync_interval_days, w.days, w.days)
}

/** Quand un job planifié part : « Chaque jour à 03:00 » à heure fixe, sinon son intervalle ([intervalText]). */
@Composable
internal fun scheduleText(t: Triggers): String = LocalResources.current.scheduleText(t)

internal fun Resources.scheduleText(t: Triggers): String {
    val at = t.dailyAt ?: return intervalText(t.interval)
    return getString(R.string.sync_daily_at, LocalTime.of(at / 60, at % 60).format(TimeFormat))
}

/** « 6 s », « 1 min 12 s », « 1 h 5 min ». */
@Composable
internal fun durationText(d: Duration): String {
    val s = d.seconds.coerceAtLeast(0)
    return when {
        s < 60 -> stringResource(R.string.sync_duration_seconds, s.toInt())
        s < 3600 -> stringResource(R.string.sync_duration_min_sec, (s / 60).toInt(), (s % 60).toInt())
        else -> stringResource(R.string.sync_duration_hour_min, (s / 3600).toInt(), ((s % 3600) / 60).toInt())
    }
}

/** Première lettre en capitale (« en charge » → « En charge »). */
internal fun String.capitalized(): String = replaceFirstChar { it.titlecase(Locale.FRENCH) }

/**
 * Vrai si les synchros automatiques de [t] attendent le Wi-Fi alors que le job ne l'exige pas : Réglages › Données
 * mobiles vaut pour tous les jobs (`SyncConstraints.of`).
 */
@Composable
internal fun mobileDataOffInSettings(t: Triggers): Boolean =
    !t.wifiOnly && (t.scheduled || t.onNewFile) && AllSyncTheme.settings.mobileData != MobileDataUse.Always

/** Quand le job se lance : titre (« Toutes les heures ») et conditions (« Wi-Fi uniquement · en charge »). */
@Composable
internal fun triggerTexts(t: Triggers): Pair<String, String> {
    val title = when {
        t.scheduled -> scheduleText(t)
        t.onNewFile -> stringResource(R.string.sync_trigger_new_file)
        else -> stringResource(R.string.sync_trigger_manual)
    }
    val parts = buildList {
        if (t.wifiOnly) add(stringResource(R.string.sync_cond_wifi))
        else if (mobileDataOffInSettings(t)) add(stringResource(R.string.sync_cond_mobile_off))
        if (t.chargingOnly) add(stringResource(R.string.sync_cond_charging))
        if (t.onNewFile && t.scheduled) add(stringResource(R.string.sync_cond_new_file))
    }
    val sub = if (parts.isEmpty()) stringResource(R.string.sync_cond_none) else parts.joinToString(" · ").capitalized()
    return title to sub
}

/** Icône de vignette d'un fichier (même correspondance que la carte de conflit). */
internal fun fileIcon(kind: FileKind): String = when (kind) {
    FileKind.Image -> Sym.Image
    FileKind.Video -> Sym.Videocam
    FileKind.Audio -> Sym.MusicNote
    FileKind.Document -> Sym.Description
    FileKind.Other -> Sym.Draft
}

/** Titre de section 16/24/600 (« Mes jobs », « Réglages du job », « Activité »). */
@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.semantics { heading() }, style = rf(16, 24, 600), color = cs.onSurface)
}

/** Pastille ronde d'icône (carte « Dernière synchro » 48 / icône 24, « Prochaine synchro » 40 / 20). */
@Composable
internal fun RoundIcon(icon: String, bg: Color, fg: Color, size: Int, iconSize: Int) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape(50)).background(bg), contentAlignment = Alignment.Center) {
        Symbol(icon, size = iconSize.dp, filled = true, tint = fg, description = null)
    }
}

/**
 * Ligne de liste nue du parcours : vignette 40 r12, titre 14/20/600, sous-titre 12/16, élément de fin. [height] est un
 * minimum : un grand texte système agrandit la ligne. Avec [onClick], la ligne ouvre quelque chose ([onClickLabel], pour
 * TalkBack) : chevron, et textes jamais coupés.
 */
@Composable
internal fun ListRowFrame(
    icon: String,
    thumbBg: Color,
    thumbFg: Color,
    title: String,
    subtitle: String?,
    modifier: Modifier = Modifier,
    height: Int = 60,
    radius: Int = 16,
    onClick: (() -> Unit)? = null,
    onClickLabel: String? = null,
    trailing: @Composable () -> Unit = { if (onClick != null) RowChevron() },
) {
    val lines = if (onClick != null) Int.MAX_VALUE else 1
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = height.dp)
            .clip(RoundedCornerShape(radius.dp))
            .background(cs.surfaceContainerLow)
            .then(if (onClick != null) Modifier.clickable(onClickLabel = onClickLabel, role = Role.Button, onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(thumbBg), contentAlignment = Alignment.Center) {
            Symbol(icon, size = 20.dp, filled = true, tint = thumbFg, description = null)
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = rf(14, 20, 600), color = cs.onSurface, maxLines = lines, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = lines, overflow = TextOverflow.Ellipsis)
            }
        }
        trailing()
    }
}

/** Une entrée du menu ⋮ (style ART : texte 15/20, icône 20 `onSurfaceVariant`). */
internal data class MenuEntry(val icon: String, val text: String, val enabled: Boolean = true, val onClick: () -> Unit)

/** Le menu ⋮ d'un en-tête, ancré sur son bouton. */
@Composable
internal fun OverflowMenu(expanded: Boolean, onDismiss: () -> Unit, entries: List<MenuEntry>) {
    DropdownMenu(expanded, onDismiss, containerColor = cs.surfaceContainer) {
        entries.forEach { e ->
            DropdownMenuItem(
                text = { Text(e.text, style = rf(15, 20)) },
                onClick = { onDismiss(); e.onClick() },
                enabled = e.enabled,
                leadingIcon = {
                    Symbol(
                        e.icon, size = 20.dp, description = null,
                        tint = if (e.enabled) cs.onSurfaceVariant else cs.onSurface.copy(alpha = 0.38f),
                    )
                },
            )
        }
    }
}

/** Dialogue de confirmation (style ART : deux boutons texte). */
@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    dismiss: String = stringResource(R.string.action_cancel),
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text, style = rf(14, 20)) },
        confirmButton = { TextButton(onClick = { onDismiss(); onConfirm() }) { Text(confirm) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismiss) } },
    )
}
