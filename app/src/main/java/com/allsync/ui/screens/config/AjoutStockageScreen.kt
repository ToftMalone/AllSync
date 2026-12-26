package com.allsync.ui.screens.config

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.nav.Screen
import com.allsync.ui.components.AllSyncFilterChip
import com.allsync.ui.components.BottomActions
import com.allsync.ui.components.FieldLabel
import com.allsync.ui.components.FilledField
import com.allsync.ui.components.IconActionButton
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.PasswordField
import com.allsync.ui.components.PillButton
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.components.TileGrid
import com.allsync.ui.components.pop
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.components.storageRef
import com.allsync.ui.pages.PageColumn
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Motion
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.NameForm
import com.allsync.util.formatBytes
import com.allsync.ui.screens.sync.storageErrorText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Ajouter (ou modifier) un stockage (maquette `AjoutStockage.dc.html`), pré-rempli d'après [args]. Sert dans l'app
 * (pile de pages) et dans le parcours d'accueil : [onClose] reçoit l'id du stockage enregistré, ou null pour Retour.
 *
 * Choix du type en grille 2 × 2 (SPEC 10.A Q2 : la clé USB et la carte SD sont retirées), formulaire propre à chaque
 * type (SPEC §10 Q35 : partage SMB, mot de passe ou clé SFTP, URL WebDAV, FTPS explicite ou implicite, port par défaut
 * selon le type), « Chercher sur le réseau local » dans une feuille, « Tester » qui montre son résultat dans le bouton,
 * « Enregistrer ». En modification, une corbeille dans l'en-tête supprime le stockage.
 */
@Composable
fun AjoutStockageScreen(args: Screen.AjoutStockage, vm: MainViewModel, onClose: (savedStorageId: Long?) -> Unit) {
    val repo = vm.repository
    // Gardé tel qu'à l'ouverture : après « Supprimer », l'en-tête ne repasse pas à « Ajouter » pendant la sortie.
    val existing = remember(args) { args.editStorageId?.let(repo::storage) }
    val names = defaultNames()
    // Gardé par le ViewModel : ni une rotation ni une page ouverte par-dessus ne vident le mot de passe tapé.
    val form = remember(args) {
        vm.storageForm(args) {
            when {
                existing != null -> StorageForm.from(existing)
                args.preset != null && args.host != null -> StorageForm.new(args.preset, null) { names.getValue(it) }.apply {
                    val device = DiscoveredDevice(
                        args.deviceName ?: names.getValue(args.preset), args.preset, args.host, args.port, args.path, args.secure,
                    )
                    applyDevice(device) { names.getValue(it) }
                    markOpened()
                }
                else -> StorageForm.new(args.preset, args.host) { names.getValue(it) }
            }
        }
    }
    val haptics = AllSyncTheme.haptics
    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    var searching by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    var keyError by rememberSaveable { mutableStateOf(false) }
    val keyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val bytes = readKey(context, uri)
        keyError = bytes == null
        form.updateKey(if (bytes != null) displayName(context, uri) ?: uri.lastPathSegment else null, bytes)
    }
    // Fermer la page oublie le formulaire (et son mot de passe) ; un enregistrement lancé va au bout quand même.
    fun close(savedId: Long?) {
        if (vm.releaseStorageForm(form)) onClose(savedId)
    }
    // Retour (flèche ou geste) avec une saisie en cours : on demande, comme l'assistant de job.
    var abandoning by rememberSaveable { mutableStateOf(false) }
    val unsaved = form.hasUnsavedInput
    ToolBack(enabled = unsaved) { abandoning = true }
    // Le parcours d'accueil n'a pas la pile de pages : son retour passe par ici tant qu'il y a une saisie.
    val onboarding by vm.onboardingStorage.collectAsStateWithLifecycle()
    BackHandler(enabled = (unsaved || form.keptId != null) && onboarding != null) { if (unsaved) abandoning = true else close(form.keptId) }
    // Une page ouverte par-dessus (notification touchée) : on se refermera en y revenant, pas elle.
    val navState by vm.nav.state.collectAsStateWithLifecycle()
    LaunchedEffect(form.savedId, navState) { form.savedId?.let { if (vm.isShowing(args)) close(it) } }
    // Une synchro à arrêter d'abord peut prendre du temps : le bouton le dit s'il tarde.
    var slowSave by remember { mutableStateOf(false) }
    LaunchedEffect(form.saving) {
        slowSave = false
        if (form.saving) {
            delay(SAVING_LABEL_DELAY_MS)
            slowSave = true
        }
    }
    var secretMissing by rememberSaveable { mutableStateOf(false) }

    fun runTest() {
        if (form.test == TestState.Testing) return
        haptics.tick()
        form.tidyAddress()
        if (!form.canTest) {
            form.test = TestState.Failed(incomplete = true)
            return
        }
        if (form.retypeSecret(existing)) {
            // Rien à tester sans le secret : le dire tout de suite (le dépôt refuserait de toute façon celui du coffre).
            form.test = TestState.RetypeSecret
            secretMissing = true
            return
        }
        vm.testStorageForm(form, existing)
    }

    Box(Modifier.fillMaxSize()) {
        PageColumn(Modifier.imePadding(), bottomSpace = BOTTOM_SPACE, scroll = scroll) {
            PageHeader.DetailSub(
                title = stringResource(if (existing != null) R.string.cfg_edit_title else R.string.cfg_add_title),
                onBack = { if (unsaved) abandoning = true else close(form.keptId) },
            ) {
                if (existing != null) {
                    IconActionButton(Sym.Delete, onClick = { deleting = true }, label = stringResource(R.string.cfg_add_delete))
                }
            }

            TypeGrid(form.type, onSelect = { form.selectType(it) { t -> names.getValue(t) } }, Modifier.padding(top = 16.dp))

            StorageFields(form, onPickKey = { keyPicker.launch(arrayOf("*/*")) }, modifier = Modifier.padding(top = 20.dp))

            UnencryptedNotice(form.unencrypted(existing))

            TestMessage(form)
            SecretNotSavedMessage(form, scroll)

            TextPillButton(
                stringResource(R.string.cfg_add_search),
                onClick = { haptics.tick(); searching = true },
                modifier = Modifier.padding(top = 12.dp),
                icon = Sym.Wifi,
            )
        }

        BottomActions(Modifier.align(Alignment.BottomCenter)) {
            // Maquette : 125 / 225 dp (et non 1/3 – 2/3 comme dans l'assistant).
            TestButton(form.test, onClick = ::runTest, modifier = Modifier.weight(TEST_WEIGHT))
            PillButton(
                stringResource(if (slowSave) R.string.cfg_add_saving else R.string.cfg_add_save),
                onClick = {
                    // Un seul enregistrement : un double appui (ou un appui pendant la fermeture) ne crée pas de doublon.
                    if (form.saving) return@PillButton
                    form.tidyAddress()
                    if (form.missingUser(existing) || form.missingSecret(existing)) {
                        haptics.tick()
                        secretMissing = true
                        return@PillButton
                    }
                    haptics.confirm()
                    vm.saveStorageForm(form, existing)
                },
                modifier = Modifier.weight(2f),
                enabled = form.canSave && !form.saving,
            )
        }
    }

    if (abandoning) {
        val saved = existing != null || form.keptId != null
        AlertDialog(
            onDismissRequest = { abandoning = false },
            title = { Text(stringResource(if (saved) R.string.create_abandon_edit_title else R.string.cfg_add_abandon_title)) },
            text = {
                Text(
                    stringResource(if (saved) R.string.cfg_edit_abandon_text else R.string.create_abandon_text),
                    style = rf(14, 20),
                )
            },
            confirmButton = {
                TextButton({
                    abandoning = false
                    close(form.keptId)
                }) { Text(stringResource(R.string.create_abandon_confirm)) }
            },
            dismissButton = { TextButton({ abandoning = false }) { Text(stringResource(R.string.create_abandon_dismiss)) } },
        )
    }

    form.fingerprint?.let { fp ->
        val name = storageRef(form.name.ifBlank { form.target.orEmpty() }, NameForm.Capital)
        AlertDialog(
            onDismissRequest = { form.fingerprint = null },
            title = { Text(stringResource(if (fp.changed) R.string.cfg_fp_changed_title else R.string.cfg_fp_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        stringResource(if (fp.changed) R.string.cfg_fp_changed_text else R.string.cfg_fp_text, name),
                        style = rf(14, 20), color = if (fp.changed) cs.error else cs.onSurfaceVariant,
                    )
                    Text(fp.fingerprint, style = rf(13, 18, 600), color = cs.onSurface)
                }
            },
            confirmButton = {
                TextButton({
                    form.fingerprint = null
                    form.pinnedFingerprint = fp.fingerprint
                    runTest()
                }) { Text(stringResource(R.string.cfg_fp_accept), color = if (fp.changed) cs.error else cs.primary) }
            },
            dismissButton = { TextButton({ form.fingerprint = null }) { Text(stringResource(R.string.cfg_cancel)) } },
        )
    }

    if (keyError) {
        InfoDialog(
            title = stringResource(R.string.cfg_add_key),
            text = stringResource(R.string.cfg_add_key_unreadable),
            onDismiss = { keyError = false },
        )
    }

    if (secretMissing) {
        val key = form.type == StorageType.SFTP && form.auth == StorageAuth.SshKey
        val noUser = form.missingUser(existing)
        val retype = !noUser && form.retypeSecret(existing)
        InfoDialog(
            title = stringResource(
                when {
                    !retype -> R.string.cfg_add_secret_missing_title
                    key -> R.string.cfg_add_retype_key_title
                    else -> R.string.cfg_add_retype_password_title
                },
            ),
            text = stringResource(
                when {
                    noUser -> R.string.cfg_add_user_missing
                    retype -> if (key) R.string.cfg_add_retype_key else R.string.cfg_add_retype_password
                    key -> R.string.cfg_add_secret_missing_key
                    else -> R.string.cfg_add_secret_missing_password
                },
            ),
            onDismiss = { secretMissing = false },
        )
    }

    if (form.saveFailed) {
        InfoDialog(
            title = stringResource(R.string.cfg_add_save_failed_title),
            text = stringResource(R.string.cfg_add_save_failed_text),
            onDismiss = { form.saveFailed = false },
        )
    }

    if (searching) {
        NetworkSearchSheet(
            vm = vm,
            onPick = { device ->
                form.applyDevice(device) { names.getValue(it) }
                searching = false
            },
            onDismiss = { searching = false },
        )
    }

    if (deleting && existing != null) {
        val jobs by repo.jobs.collectAsStateWithLifecycle()
        val users = jobs.count { it.uses(existing.id) }
        if (users > 0) {
            InfoDialog(
                title = stringResource(R.string.cfg_add_delete_blocked_title),
                text = pluralStringResource(R.plurals.cfg_add_delete_blocked_text, users, storageRef(existing.name, NameForm.Capital), users),
                onDismiss = { deleting = false },
            )
        } else {
            AlertDialog(
                onDismissRequest = { deleting = false },
                title = { Text(stringResource(R.string.cfg_add_delete_title)) },
                text = {
                    Text(stringResource(R.string.cfg_add_delete_text, storageRef(existing.name, NameForm.Capital)), style = rf(14, 20), color = cs.onSurfaceVariant)
                },
                confirmButton = {
                    TextButton({
                        deleting = false
                        haptics.confirm()
                        scope.launch {
                            repo.deleteStorage(existing.id)
                            close(null)
                        }
                    }) { Text(stringResource(R.string.cfg_add_delete_confirm), color = cs.error) }
                },
                dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cfg_cancel)) } },
            )
        }
    }
}

/** Place laissée sous le formulaire : les boutons du bas (56) et leurs 24 dp de marge, plus 24 dp d'air. */
private val BOTTOM_SPACE = 104.dp

/** Délai avant « Enregistrement… » (un enregistrement ordinaire est instantané). */
internal const val SAVING_LABEL_DELAY_MS = 300L

/** Part de « Tester » face à « Enregistrer » (poids 2) : 125 dp sur 350 dans la maquette. */
private const val TEST_WEIGHT = 1.11f

/** Nom proposé pour chaque type tant qu'on n'en a pas tapé un (« NAS », « Serveur », « Cloud perso », « Serveur FTP »). */
@Composable
private fun defaultNames(): Map<StorageType, String> = mapOf(
    StorageType.PHONE to stringResource(R.string.screen_stockages),
    StorageType.SMB to stringResource(R.string.cfg_default_name_smb),
    StorageType.SFTP to stringResource(R.string.cfg_default_name_sftp),
    StorageType.WEBDAV to stringResource(R.string.cfg_default_name_webdav),
    StorageType.FTP to stringResource(R.string.cfg_default_name_ftp),
)

@Composable
private fun typeLabel(type: StorageType): String = when (type) {
    StorageType.SMB -> stringResource(R.string.cfg_type_smb)
    StorageType.SFTP -> stringResource(R.string.cfg_type_sftp)
    StorageType.WEBDAV -> stringResource(R.string.cfg_type_webdav)
    StorageType.FTP -> stringResource(R.string.cfg_type_ftp)
    StorageType.PHONE -> stringResource(R.string.cfg_storages_internal)
}

/**
 * Le choix du type : grille 2 × 2, écart 8, tuiles de 64 dp, rayon 20, icône 20 à 4 dp d'un texte 13/600. Choisie :
 * container du type, contour 2 dp intérieur couleur du type ; sinon `surfaceContainer`, icône couleur du type.
 */
@Composable
private fun TypeGrid(selected: StorageType, onSelect: (StorageType) -> Unit, modifier: Modifier) {
    val groupLabel = stringResource(R.string.cfg_add_type_group)
    TileGrid(FormTypes, modifier.selectableGroup().semantics { contentDescription = groupLabel }) { type, _, cell ->
        TypeTile(type, type == selected, onClick = { onSelect(type) }, modifier = cell)
    }
}

@Composable
private fun TypeTile(type: StorageType, selected: Boolean, onClick: () -> Unit, modifier: Modifier) {
    val roles = AllSyncTheme.storage[type]
    val haptics = AllSyncTheme.haptics
    val shape = RoundedCornerShape(20.dp)
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(if (selected) roles.container else cs.surfaceContainer, spec, label = "typeBg")
    val fg by animateColorAsState(if (selected) roles.onContainer else cs.onSurface, spec, label = "typeFg")
    val icon by animateColorAsState(if (selected) roles.onContainer else roles.accent, spec, label = "typeIcon")
    val edge by animateColorAsState(if (selected) roles.accent else roles.accent.copy(alpha = 0f), spec, label = "typeEdge")
    Column(
        modifier
            .height(64.dp)
            .clip(shape)
            .background(bg)
            .border(2.dp, edge, shape)
            .selectable(selected, role = Role.RadioButton) {
                if (!selected) haptics.segment()
                onClick()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
    ) {
        // Comme le SegmentedRow d'ART : l'icône se remplit sur la tuile choisie.
        Symbol(type.shapeSpec().icon, size = 20.dp, filled = selected, tint = icon, description = null)
        Text(typeLabel(type), style = rf(13, 18, 600), color = fg, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Les champs du formulaire, écart 12 ; ceux qui ne valent que pour un type apparaissent et disparaissent en dépliant. */
@Composable
private fun StorageFields(form: StorageForm, onPickKey: () -> Unit, modifier: Modifier) {
    val type = form.type
    Column(modifier.fillMaxWidth()) {
        FilledField(
            form.name, form::updateName, label = stringResource(R.string.cfg_add_name),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        )
        Appear(type == StorageType.WEBDAV) {
            FilledField(
                form.url, form::updateUrl, Modifier.onLeave(form::tidyAddress), label = stringResource(R.string.cfg_add_url),
                placeholder = stringResource(R.string.cfg_add_url_hint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            FieldError(form.badAddress, stringResource(R.string.cfg_add_bad_url))
        }
        Appear(type != StorageType.WEBDAV) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledField(
                    form.host, form::updateHost, Modifier.weight(1f).onLeave(form::tidyAddress), label = stringResource(R.string.cfg_add_host),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                )
                FilledField(
                    form.port, form::updatePort, Modifier.width(96.dp), label = stringResource(R.string.cfg_add_port),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
            }
            FieldError(form.badAddress, stringResource(R.string.cfg_add_bad_host))
        }
        Appear(type == StorageType.SMB) {
            FilledField(
                form.share, form::updateShare, label = stringResource(R.string.cfg_add_share),
                placeholder = stringResource(R.string.cfg_add_share_hint),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
            FieldHint(stringResource(R.string.cfg_add_share_help))
        }
        Appear(type == StorageType.SFTP) {
            FieldHint(stringResource(R.string.cfg_add_sftp_base_help))
        }
        Appear(type == StorageType.FTP) {
            ChoiceChips(
                label = stringResource(R.string.cfg_add_ftp_security),
                options = listOf(
                    FtpSecurity.None to stringResource(R.string.cfg_add_ftp_none),
                    FtpSecurity.Explicit to stringResource(R.string.cfg_add_ftp_explicit),
                    FtpSecurity.Implicit to stringResource(R.string.cfg_add_ftp_implicit),
                ),
                selected = form.ftp,
                onSelect = form::updateFtp,
            )
        }
        Spacer12()
        FilledField(
            form.user, form::updateUser, label = stringResource(R.string.cfg_add_user),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, autoCorrectEnabled = false),
        )
        Appear(type == StorageType.SFTP) {
            ChoiceChips(
                label = stringResource(R.string.cfg_add_auth),
                options = listOf(
                    StorageAuth.Password to stringResource(R.string.cfg_add_auth_password),
                    StorageAuth.SshKey to stringResource(R.string.cfg_add_auth_key),
                ),
                selected = form.auth,
                onSelect = form::updateAuth,
            )
        }
        val usesKey = type == StorageType.SFTP && form.auth == StorageAuth.SshKey
        Appear(usesKey) {
            Column {
                FieldLabel(stringResource(R.string.cfg_add_key))
                TextPillButton(
                    form.keyName?.let { stringResource(R.string.cfg_add_key_chosen, it) }
                        ?: stringResource(R.string.cfg_add_key_choose),
                    onClick = onPickKey,
                    icon = Sym.Key,
                )
            }
        }
        Appear(!usesKey) {
            PasswordField(
                form.password, form::updatePassword, label = stringResource(R.string.cfg_add_password),
                placeholder = stringResource(R.string.cfg_add_password_hint),
            )
        }

        // Options avancées, repliées : déjà ouvertes si l'une d'elles n'a pas sa valeur par défaut.
        var advanced by rememberSaveable { mutableStateOf(form.domain.isNotEmpty() || !form.passive) }
        Appear(type == StorageType.SMB || type == StorageType.FTP || usesKey) {
            TextPillButton(
                stringResource(R.string.cfg_add_advanced),
                onClick = { advanced = !advanced },
                icon = if (advanced) Sym.ExpandLess else Sym.ExpandMore,
            )
        }
        Appear(advanced && type == StorageType.SMB) {
            FilledField(
                form.domain, form::updateDomain, label = stringResource(R.string.cfg_add_domain),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
            )
        }
        Appear(advanced && type == StorageType.FTP) {
            ChoiceChips(
                label = stringResource(R.string.cfg_add_ftp_mode),
                options = listOf(
                    true to stringResource(R.string.cfg_add_ftp_passive),
                    false to stringResource(R.string.cfg_add_ftp_active),
                ),
                selected = form.passive,
                onSelect = form::updatePassive,
            )
        }
        Appear(advanced && usesKey) {
            PasswordField(
                form.passphrase, form::updatePassphrase, label = stringResource(R.string.cfg_add_passphrase),
                placeholder = stringResource(R.string.cfg_add_password_hint),
            )
        }
    }
}

@Composable
private fun Spacer12() = Box(Modifier.height(12.dp))

/** Aide sous un champ (13/18, `onSurfaceVariant`), comme les sous-titres des maquettes. */
@Composable
private fun FieldHint(text: String) {
    Text(text, Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), style = rf(13, 18), color = cs.onSurfaceVariant)
}

/** Pourquoi le champ au-dessus ne convient pas ; se déplie comme le message de « Tester ». */
@Composable
private fun ColumnScope.FieldError(visible: Boolean, text: String) {
    AnimatedVisibility(visible, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Text(text, Modifier.padding(top = 4.dp, start = 4.dp, end = 4.dp), style = rf(13, 18), color = cs.error)
    }
}

/** Exécute [action] quand le champ perd le focus. */
@Composable
private fun Modifier.onLeave(action: () -> Unit): Modifier {
    var focused by remember { mutableStateOf(false) }
    return onFocusChanged {
        if (focused && !it.hasFocus) action()
        focused = it.hasFocus
    }
}

/**
 * Un champ propre à certains types : dépli et fondu (`AppearSection` d'ART), précédé des 12 dp d'écart du formulaire.
 */
@Composable
private fun ColumnScope.Appear(visible: Boolean, content: @Composable ColumnScope.() -> Unit) {
    AnimatedVisibility(
        visible,
        enter = expandVertically() + fadeIn(),
        exit = shrinkVertically() + fadeOut(),
    ) {
        Column(Modifier.padding(top = 12.dp)) { content() }
    }
}

/** Libellé de champ puis puces à choix unique (chiffrement FTP, identification SFTP). */
@Composable
private fun <T> ChoiceChips(label: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Column {
        FieldLabel(label, Modifier.padding(bottom = 4.dp))
        Row(Modifier.horizontalScroll(rememberScrollState()).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, text) ->
                AllSyncFilterChip(text, selected = value == selected, onClick = { onSelect(value) })
            }
        }
    }
}

/** « Connexion non chiffrée » sous le formulaire (§12 Q11) : un avertissement, l'enregistrement reste possible. */
@Composable
private fun ColumnScope.UnencryptedNotice(visible: Boolean) {
    AnimatedVisibility(visible, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Row(
            Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Symbol(Sym.Warning, size = 18.dp, tint = cs.onSurfaceVariant, description = null)
            Text(stringResource(R.string.cfg_add_unencrypted), style = rf(13, 18), color = cs.onSurfaceVariant)
        }
    }
}

/** Le détail du dernier test sous le formulaire : vert s'il a répondu, rouge sinon ; apparaît en dépliant. */
@Composable
private fun ColumnScope.TestMessage(form: StorageForm) {
    val state = form.test
    val target = form.target.orEmpty()
    val text = when (state) {
        is TestState.Ok -> {
            val ok = stringResource(R.string.cfg_add_test_ok_detail, target)
            state.freeBytes?.let { stringResource(R.string.dash_two_parts, ok, stringResource(R.string.dash_free, formatBytes(it))) } ?: ok
        }
        is TestState.Failed -> when {
            // Une adresse illisible est déjà expliquée sous son champ.
            state.incomplete -> if (form.badAddress) null else stringResource(R.string.cfg_add_test_incomplete)
            state.error != null -> storageErrorText(state.error, form.name.ifBlank { target })
            else -> stringResource(R.string.cfg_add_test_failed_detail, target)
        }
        TestState.RetypeSecret -> stringResource(
            if (form.type == StorageType.SFTP && form.auth == StorageAuth.SshKey) R.string.cfg_add_retype_key
            else R.string.cfg_add_retype_password,
        )
        else -> null
    }
    AnimatedVisibility(text != null, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        Text(
            text.orEmpty(),
            Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp),
            style = rf(13, 18),
            color = if (state is TestState.Ok) AllSyncTheme.storage.good else cs.error,
        )
    }
}

/** Le stockage est enregistré, mais le coffre du téléphone a refusé son secret : même place et même forme que [TestMessage]. */
@Composable
private fun ColumnScope.SecretNotSavedMessage(form: StorageForm, scroll: ScrollState) {
    val key = form.type == StorageType.SFTP && form.auth == StorageAuth.SshKey
    val reduceMotion = AllSyncTheme.reduceMotion
    AnimatedVisibility(form.secretNotSaved, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        // Déplié : le bas du formulaire vient au-dessus des boutons, sinon « Enregistrer » semblerait n'avoir rien fait.
        LaunchedEffect(transition.currentState) {
            if (transition.currentState != EnterExitState.Visible) return@LaunchedEffect
            if (reduceMotion) scroll.scrollTo(scroll.maxValue) else scroll.animateScrollTo(scroll.maxValue)
        }
        Text(
            stringResource(if (key) R.string.cfg_add_key_not_saved else R.string.cfg_add_password_not_saved),
            Modifier.padding(top = 12.dp, start = 4.dp, end = 4.dp),
            style = rf(13, 18),
            color = cs.error,
        )
    }
}

/**
 * « Tester » : bouton tonal 56 dp, rayon 28, 15/600 qui montre son résultat (SPEC §10 Q35) : roue pendant le test,
 * coche sur le vert de réussite, ou erreur sur `errorContainer` ; l'icône arrive avec `pop`, le fond change en 250 ms.
 */
@Composable
private fun TestButton(state: TestState, onClick: () -> Unit, modifier: Modifier) {
    val good = AllSyncTheme.storage.smb
    val spec = tween<Color>(250, easing = Motion.Emphasized)
    val bg by animateColorAsState(
        when (state) {
            is TestState.Ok -> good.container
            is TestState.Failed, TestState.RetypeSecret -> cs.errorContainer
            else -> cs.primaryContainer
        },
        spec, label = "testBg",
    )
    val fg by animateColorAsState(
        when (state) {
            is TestState.Ok -> good.onContainer
            is TestState.Failed, TestState.RetypeSecret -> cs.onErrorContainer
            else -> cs.onPrimaryContainer
        },
        spec, label = "testFg",
    )
    Box(
        modifier
            .height(56.dp)
            .clip(RoundedCornerShape(28.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            state,
            transitionSpec = { fadeIn(tween(200, easing = Motion.Emphasized)) togetherWith fadeOut(tween(90)) },
            label = "test",
        ) { s ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                when (s) {
                    TestState.Idle -> Unit
                    TestState.Testing -> CircularProgressIndicator(Modifier.size(18.dp), color = fg, strokeWidth = 2.dp)
                    is TestState.Ok -> Symbol(Sym.Check, Modifier.pop(), size = 20.dp, tint = fg, description = null)
                    is TestState.Failed, TestState.RetypeSecret -> Symbol(Sym.Error, Modifier.pop(), size = 20.dp, tint = fg, description = null)
                }
                TestLabel(s, fg)
            }
        }
    }
}

@Composable
private fun RowScope.TestLabel(state: TestState, color: Color) {
    Text(
        stringResource(
            when (state) {
                TestState.Idle -> R.string.cfg_add_test
                TestState.Testing -> R.string.cfg_add_testing
                is TestState.Ok -> R.string.cfg_add_test_ok
                is TestState.Failed, TestState.RetypeSecret -> R.string.cfg_add_test_failed
            },
        ),
        style = rf(15, 20, 600), color = color, maxLines = 1, overflow = TextOverflow.Ellipsis,
    )
}

/** Contenu d'un fichier de clé privée (64 Kio au plus), null s'il est illisible ou trop gros. */
private fun readKey(context: Context, uri: Uri): ByteArray? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val bytes = input.readNBytesCompat(MAX_KEY_BYTES + 1)
        bytes.takeIf { it.isNotEmpty() && it.size <= MAX_KEY_BYTES }
    }
}.getOrNull()

private const val MAX_KEY_BYTES = 64 * 1024

private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val buf = ByteArray(8192)
    while (out.size() < limit) {
        val n = read(buf, 0, minOf(buf.size, limit - out.size()))
        if (n < 0) break
        out.write(buf, 0, n)
    }
    return out.toByteArray()
}

/** Nom affichable d'un fichier choisi dans le sélecteur du système. */
private fun displayName(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }
}.getOrNull()
