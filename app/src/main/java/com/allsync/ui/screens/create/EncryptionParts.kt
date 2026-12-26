package com.allsync.ui.screens.create

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.JobDraft
import com.allsync.data.model.Side
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.storage.StorageSecret
import com.allsync.ui.components.PasswordField
import com.allsync.ui.components.PillButton
import com.allsync.ui.screens.config.InfoDialog
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf

/** Longueur minimale d'un nouveau mot de passe de chiffrement. */
internal const val MIN_ENCRYPTION_PASSWORD = 8

/**
 * « Chiffrer sur le stockage » : le mot de passe, tapé deux fois, et ce qu'il en coûte de le perdre. [onPassword] ne reçoit
 * qu'un mot de passe d'au moins [minLength] caractères, tapé deux fois pareil ; fermer la feuille ne change rien.
 */
@Composable
internal fun EncryptionSheet(
    text: String,
    minLength: Int,
    onDismiss: () -> Unit,
    onPassword: (StorageSecret.Password) -> Unit,
) = ChoiceSheet(stringResource(R.string.create_encrypt), onDismiss) { dismiss ->
    // Jamais rememberSaveable : Android écrirait le mot de passe dans l'état sauvegardé de l'app.
    var first by remember { mutableStateOf("") }
    var second by remember { mutableStateOf("") }
    val ready = first.length >= minLength && first == second
    val done = {
        if (ready) {
            onPassword(StorageSecret.Password(first.toCharArray()))
            dismiss()
        }
    }
    Column(Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, Modifier.padding(horizontal = 4.dp), style = rf(14, 20), color = cs.onSurfaceVariant)
        PasswordField(first, { first = it }, label = stringResource(R.string.create_encrypt_password))
        PasswordField(
            second, { second = it }, label = stringResource(R.string.create_encrypt_repeat),
            keyboardActions = KeyboardActions(onDone = { done() }),
        )
        val problem = when {
            first.isNotEmpty() && first.length < minLength -> stringResource(R.string.create_encrypt_too_short, minLength)
            second.isNotEmpty() && !first.startsWith(second) -> stringResource(R.string.create_encrypt_differ)
            else -> null
        }
        if (problem != null) {
            Text(problem, Modifier.padding(horizontal = 4.dp), style = rf(13, 18, 600), color = cs.error)
        }
        Text(
            stringResource(R.string.create_encrypt_warning), Modifier.padding(horizontal = 4.dp),
            style = rf(14, 20, 600), color = cs.onSurface,
        )
    }
    PillButton(
        stringResource(R.string.action_done), done, Modifier.fillMaxWidth().padding(top = 16.dp),
        height = 48.dp, enabled = ready,
    )
}

/**
 * Les deux refus d'enregistrer un brouillon qui tiennent au chiffrement : le téléphone n'a pas gardé le mot de passe, ou il
 * faut d'abord un autre dossier distant (« Choisir un dossier » l'ouvre, puis le brouillon s'enregistre).
 */
@Composable
internal fun EncryptionDialogs(vm: MainViewModel, nav: Navigator, draft: JobDraft) {
    val refused by vm.draftPasswordRefused.collectAsStateWithLifecycle()
    if (refused) {
        InfoDialog(
            title = stringResource(R.string.create_encrypt_refused_title),
            text = stringResource(R.string.create_encrypt_refused_text),
            onDismiss = vm::hideDraftPasswordRefused,
        )
    }
    val needsFolder by vm.draftNeedsFolder.collectAsStateWithLifecycle()
    needsFolder?.let { refusal ->
        AlertDialog(
            onDismissRequest = vm::hideDraftNeedsFolder,
            title = {
                Text(stringResource(if (refusal.unverified) R.string.create_encrypt_folder_unverified_title else R.string.create_encrypt_folder_title))
            },
            text = {
                Text(
                    stringResource(
                        when {
                            refusal.unverified -> R.string.create_encrypt_folder_unverified
                            draft.options.encrypt -> R.string.create_encrypt_folder_on
                            else -> R.string.create_encrypt_folder_off
                        },
                        draft.editJobId?.let(vm.repository::job)?.remote?.path.orEmpty(),
                    ),
                    style = rf(14, 20),
                )
            },
            confirmButton = {
                TextButton({
                    vm.hideDraftNeedsFolder()
                    nav.open(Screen.Dossier(Side.Remote))
                }) { Text(stringResource(R.string.create_encrypt_folder_choose)) }
            },
            dismissButton = { TextButton(vm::hideDraftNeedsFolder) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}
