package com.allsync.ui.screens.config

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageType
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import java.time.Duration
import java.time.LocalDateTime

/** Titre de section des écrans Configurer : 13/20/600, [color] (`onSurfaceVariant` dans Historique, `primary` dans Réglages). */
@Composable
internal fun ConfigSectionTitle(text: String, color: Color, top: Dp, modifier: Modifier = Modifier, start: Dp = 0.dp) {
    Text(
        text,
        modifier.padding(start = start, top = top).semantics { heading() },
        style = rf(13, 20, 600),
        color = color,
    )
}

/**
 * Dialogue de choix exclusif (Thème, Données mobiles ; SPEC 10.A Q19) : dialogue M3 à boutons radio. Toucher une
 * option l'applique et ferme le dialogue ; « Annuler » ferme sans rien changer.
 */
@Composable
internal fun <T> ChoiceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
    onDismiss: () -> Unit,
) {
    val haptics = AllSyncTheme.haptics
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup()) {
                options.forEach { (value, label) ->
                    val isSelected = value == selected
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .selectable(isSelected, role = Role.RadioButton) {
                                if (!isSelected) haptics.segment()
                                onSelect(value)
                            }
                            .padding(horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = isSelected, onClick = null)
                        Text(label, style = rf(16, 24), color = cs.onSurface)
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.cfg_cancel)) } },
    )
}

/** Dialogue d'information simple, un seul bouton OK (et un bouton secondaire facultatif). */
@Composable
internal fun InfoDialog(
    title: String,
    text: String,
    onDismiss: () -> Unit,
    secondary: Pair<String, () -> Unit>? = null,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(text, style = rf(14, 20), color = cs.onSurfaceVariant) },
        confirmButton = { TextButton(onDismiss) { Text(stringResource(R.string.cfg_ok)) } },
        dismissButton = secondary?.let { (label, action) -> { TextButton(action) { Text(label) } } },
    )
}

/** Le protocole d'un stockage tel qu'on l'affiche (« SMB », « SFTP », « WebDAV », « FTP » / « FTPS »). */
@Composable
internal fun protocolLabel(type: StorageType, secure: Boolean): String = when (type) {
    StorageType.PHONE -> stringResource(R.string.cfg_storages_internal)
    StorageType.SMB -> stringResource(R.string.cfg_type_smb)
    StorageType.SFTP -> stringResource(R.string.cfg_type_sftp)
    StorageType.WEBDAV -> stringResource(R.string.cfg_type_webdav)
    StorageType.FTP -> stringResource(if (secure) R.string.cfg_proto_ftps else R.string.cfg_proto_ftp)
}

@Composable
internal fun protocolLabel(storage: Storage): String = protocolLabel(storage.type, storage.secure)

/** « à l’instant », « il y a 5 min », « il y a 3 heures », « il y a 3 jours ». */
@Composable
internal fun relativeAgo(at: LocalDateTime, now: LocalDateTime = AppClock.now()): String {
    val d = Duration.between(at, now).coerceAtLeast(Duration.ZERO)
    return when {
        d.toMinutes() < 1 -> stringResource(R.string.cfg_ago_now)
        d.toHours() < 1 -> d.toMinutes().toInt().let { pluralStringResource(R.plurals.cfg_ago_minutes, it, it) }
        d.toDays() < 1 -> d.toHours().toInt().let { pluralStringResource(R.plurals.cfg_ago_hours, it, it) }
        else -> d.toDays().toInt().let { pluralStringResource(R.plurals.cfg_ago_days, it, it) }
    }
}

/** Durée d'une synchro : « 48 s », « 1 min 48 s », « 2 min », « 1 h 05 min ». */
@Composable
internal fun formatRunDuration(duration: Duration): String {
    val total = duration.seconds.coerceAtLeast(0)
    val h = (total / 3600).toInt()
    val m = ((total % 3600) / 60).toInt()
    val s = (total % 60).toInt()
    return when {
        h > 0 -> stringResource(R.string.cfg_duration_h_min, h, m)
        m > 0 && s > 0 -> stringResource(R.string.cfg_duration_min_s, m, s)
        m > 0 -> stringResource(R.string.cfg_duration_min, m)
        else -> stringResource(R.string.cfg_duration_s, s)
    }
}

/** Un élément cliquable sans ripple visible ailleurs que dans sa forme. */
internal fun Modifier.clickableRow(enabled: Boolean, onClick: () -> Unit): Modifier =
    if (enabled) clickable(role = Role.Button, onClick = onClick) else this
