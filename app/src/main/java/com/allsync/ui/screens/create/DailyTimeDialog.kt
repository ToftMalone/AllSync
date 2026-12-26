package com.allsync.ui.screens.create

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimeInput
import androidx.compose.material3.TimePicker
import androidx.compose.material3.TimePickerDefaults
import androidx.compose.material3.TimePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.allsync.R
import com.allsync.ui.theme.cs

/**
 * « Chaque jour à une heure précise » de la feuille Planifier : le sélecteur d'heure M3, dans le même dialogue que
 * l'intervalle personnalisé. [initial] et le résultat sont en minutes depuis minuit ; le cadran suit le format (24 h ou
 * non) du téléphone.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DailyTimeDialog(initial: Int, onConfirm: (Int) -> Unit, onDismiss: () -> Unit) {
    val state = rememberTimePickerState(
        initialHour = initial / 60, initialMinute = initial % 60,
        is24Hour = DateFormat.is24HourFormat(LocalContext.current),
    )
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.create_daily_title)) },
        text = { DailyTimeFields(state) },
        confirmButton = {
            TextButton(onClick = { onConfirm(state.hour * 60 + state.minute) }) { Text(stringResource(R.string.action_ok)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Le contenu du dialogue : le cadran, ou seulement la saisie quand l'écran est trop bas pour lui (téléphone couché). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DailyTimeFields(state: TimePickerState) {
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        if (LocalConfiguration.current.screenHeightDp < 600) TimeInput(state)
        // Le dialogue est déjà sur `surfaceContainerHigh`, proche du fond habituel du cadran.
        else TimePicker(state, colors = TimePickerDefaults.colors(clockDialColor = cs.surfaceContainerLowest))
    }
}
