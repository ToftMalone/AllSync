package com.allsync.ui.screens.create

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.model.IntervalInput
import com.allsync.data.model.IntervalUnit
import com.allsync.data.model.SyncInterval
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.FilledField
import com.allsync.ui.screens.sync.intervalText
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/**
 * « Personnalisé… » de la feuille Planifier : un nombre entier et son unité (minutes, heures, jours), dans un
 * dialogue M3 comme ceux des Réglages. De 15 minutes (limite d'Android, expliquée sous le champ) à 30 jours. Sous le
 * champ : l'erreur, ou l'intervalle tel qu'il sera affiché (« Toutes les 1 h 30 »). « OK » n'est actif que pour une
 * valeur permise.
 */
@Composable
internal fun CustomIntervalDialog(
    initial: SyncInterval,
    onConfirm: (SyncInterval) -> Unit,
    onDismiss: () -> Unit,
) {
    val startUnit = IntervalUnit.bestFor(initial)
    var unit by rememberSaveable { mutableStateOf(startUnit) }
    var text by rememberSaveable { mutableStateOf((initial.minutes / startUnit.minutes).toString()) }
    val input = IntervalInput.parse(text, unit)
    val valid = (input as? IntervalInput.Valid)?.interval
    val confirm = { if (valid != null) onConfirm(valid) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.create_interval_custom_title)) },
        text = { CustomIntervalFields(text, { text = it }, unit, { unit = it }, input, onDone = confirm) },
        confirmButton = {
            TextButton(onClick = confirm, enabled = valid != null) { Text(stringResource(R.string.action_ok)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

/** Le contenu du dialogue : le champ « Toutes les », les trois unités, et l'erreur ou le résumé dessous. */
@Composable
internal fun CustomIntervalFields(
    text: String,
    onText: (String) -> Unit,
    unit: IntervalUnit,
    onUnit: (IntervalUnit) -> Unit,
    input: IntervalInput,
    onDone: () -> Unit,
) {
    Column {
        FilledField(
            value = text,
            onValueChange = { v -> onText(v.filterNot { it.isWhitespace() }.take(6)) },
            label = stringResource(if (unit == IntervalUnit.Days) R.string.create_interval_every_days else R.string.create_interval_every),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { onDone() }),
            // Le dialogue est déjà sur `surfaceContainerHigh`, le fond habituel des champs.
            containerColor = cs.surfaceContainerLowest,
        )
        Row(
            Modifier.padding(top = 12.dp).selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IntervalUnit.entries.forEach { u ->
                AllSyncFilterChip(text = stringResource(u.label()), selected = unit == u, onClick = { onUnit(u) })
            }
        }
        val (message, isError) = when (input) {
            is IntervalInput.Valid -> intervalText(input.interval) to false
            IntervalInput.TooShort -> stringResource(R.string.create_interval_too_short) to true
            IntervalInput.TooLong -> stringResource(R.string.create_interval_too_long) to true
            IntervalInput.NotInteger -> stringResource(R.string.create_interval_not_integer) to true
            IntervalInput.Empty -> "" to false
        }
        Text(
            message,
            Modifier.fillMaxWidth().padding(top = 12.dp).heightIn(min = 40.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = rf(13, 20), color = if (isError) cs.error else cs.onSurfaceVariant,
        )
    }
}

private fun IntervalUnit.label(): Int = when (this) {
    IntervalUnit.Minutes -> R.string.create_interval_unit_minutes
    IntervalUnit.Hours -> R.string.create_interval_unit_hours
    IntervalUnit.Days -> R.string.create_interval_unit_days
}
