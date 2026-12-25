package com.allsync.ui.screens.create

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.model.Endpoint
import com.allsync.data.model.FolderEntry
import com.allsync.data.model.Side
import com.allsync.data.model.Storage
import com.allsync.nav.Navigator
import com.allsync.nav.Screen
import com.allsync.ui.components.BarButton
import com.allsync.ui.components.BarCaption
import com.allsync.ui.components.Breadcrumb
import com.allsync.ui.components.FieldSize
import com.allsync.ui.components.FilledField
import com.allsync.ui.components.FloatingActionBar
import com.allsync.ui.components.PageHeader
import com.allsync.ui.components.StorageChip
import com.allsync.ui.components.Symbol
import com.allsync.ui.components.TextPillButton
import com.allsync.ui.components.groupShape
import com.allsync.ui.components.rememberListEntrance
import com.allsync.ui.components.riseWith
import com.allsync.ui.components.shapeSpec
import com.allsync.ui.components.storageRef
import com.allsync.ui.pages.LocalToolBack
import com.allsync.ui.pages.PageLazyColumn
import com.allsync.ui.pages.ToolBack
import com.allsync.ui.theme.AllSyncTheme
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.AppClock
import com.allsync.util.NameForm
import com.allsync.util.formatBytes
import com.allsync.util.formatCount
import kotlinx.coroutines.android.awaitFrame
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.ui.screens.sync.storageErrorText

/** Place sous la liste : la barre flottante (64 dp), sa marge de 24 dp et 40 dp d'air. */
private val DossierBottomSpace = 128.dp

/** Délai avant de montrer l'indicateur de chargement (un dossier qui répond vite ne clignote pas). */
private const val SPINNER_DELAY_MS = 300L

/** Contenu chargé d'un dossier, avec ce qu'il montre (stockage, chemin) pour ne pas confondre deux réponses. */
private data class Listing(
    val storageId: Long,
    val path: String,
    val entries: List<FolderEntry>,
    val error: StorageError? = null,
)

/**
 * Choix d'un dossier pour le côté [side] du job en préparation (maquette `Dossier.dc.html`) : puces des stockages
 * possibles pour ce côté (le téléphone pour le dossier local, les stockages réseau pour le dossier distant), fil
 * d'Ariane, contenu du dossier par `repository.listFolder` sans ses fichiers cachés (les dossiers s'ouvrent, les fichiers
 * restent grisés), « Nouveau dossier ici », et la barre « Dossier choisi » / « Choisir », qui écrit le dossier dans
 * `vm.draft` puis revient à l'étape 1. La descente dans les dossiers passe par `ToolBack` : le retour remonte d'un dossier.
 */
@Composable
fun DossierScreen(side: Side, vm: MainViewModel, nav: Navigator) {
    val draft by vm.draft.collectAsStateWithLifecycle()
    val allStorages by vm.repository.storages.collectAsStateWithLifecycle()
    // Seulement les stockages de ce côté : le téléphone pour le dossier local, un stockage réseau pour le distant.
    val storages = remember(allStorages, side) { allStorages.filter { it.fits(side) } }
    val toolBack = LocalToolBack.current

    // Départ : le dossier déjà choisi pour ce côté (s'il est du bon genre) ; sinon le téléphone pour le dossier local,
    // le premier stockage réseau pour le distant, à la racine.
    val start = remember { draft.endpoint(side)?.takeIf { e -> storages.any { it.id == e.storageId } } }
    var storageId by rememberSaveable { mutableLongStateOf(start?.storageId ?: storages.firstOrNull()?.id ?: -1L) }
    var path by rememberSaveable { mutableStateOf(start?.path ?: "/") }
    // Le premier stockage réseau vient d'être ajouté (« Ajouter un stockage » depuis la page vide) : on le choisit.
    LaunchedEffect(storages.isNotEmpty()) {
        if (storages.none { it.id == storageId }) {
            storages.firstOrNull()?.let { storageId = it.id; path = "/" }
        }
    }
    val storage = storages.firstOrNull { it.id == storageId }
    val segments = path.split('/').filter { it.isNotEmpty() }

    var listing by remember { mutableStateOf<Listing?>(null) }
    var slow by remember { mutableStateOf(false) }
    // « Réessayer » (ou l'accès aux fichiers donné) relance la lecture du même dossier.
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(storageId, path, attempt) {
        slow = false
        if (storageId < 0) return@LaunchedEffect
        listing = try {
            Listing(storageId, path, vm.repository.listFolder(storageId, path))
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            Listing(storageId, path, emptyList(), e.error)
        } catch (e: Exception) {
            Listing(storageId, path, emptyList(), StorageError.Io(e.message))
        }
    }
    LaunchedEffect(storageId, path, attempt) {
        delay(SPINNER_DELAY_MS)
        slow = true
    }
    // Le dossier demandé tant qu'il n'a pas répondu : on garde l'ancien contenu (puis l'indicateur s'il tarde).
    val ready = listing?.takeIf { it.storageId == storageId && it.path == path }
    val shown = listing
    // Les fichiers cachés (`.nomedia`…) sont masqués, décision de Thomas (SPEC Q34) ; le dépôt trie déjà.
    val entries = remember(shown) { shown?.entries.orEmpty().filterNot { it.isHidden } }
    val entrance = rememberListEntrance(shown?.storageId to shown?.path)
    // Un autre dossier s'affiche depuis le haut, pas au milieu de sa liste.
    val list = rememberLazyListState()
    var listed by remember { mutableStateOf(shown?.path) }
    LaunchedEffect(shown?.storageId, shown?.path) {
        if (listed != null) list.scrollToItem(0)
        listed = shown?.path
    }

    fun open(child: String) {
        path = if (path == "/") "/$child" else "$path/$child"
    }

    ToolBack(enabled = path != "/") { path = parentOf(path) }

    var naming by rememberSaveable { mutableStateOf(false) }
    var createError by remember { mutableStateOf<StorageError?>(null) }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val failed = ready?.error
    // Retour des réglages d'Android où « Autoriser » a mené : le dossier se relit, seulement si c'était ça qui manquait.
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        if (failed is StorageError.AllFilesAccessMissing) attempt++
    }

    Box(Modifier.fillMaxSize()) {
        PageLazyColumn(bottomSpace = DossierBottomSpace, state = list) {
            item(key = "header") {
                val name = draft.name.trim()
                PageHeader.DetailSub(
                    title = stringResource(R.string.screen_dossier),
                    onBack = { if (!toolBack.pop()) nav.back() },
                    subtitle = when {
                        side == Side.Local && name.isNotEmpty() -> stringResource(R.string.create_folder_subtitle_local, name)
                        side == Side.Local -> stringResource(R.string.create_folder_subtitle_local_new)
                        name.isNotEmpty() -> stringResource(R.string.create_folder_subtitle_remote, name)
                        else -> stringResource(R.string.create_folder_subtitle_remote_new)
                    },
                )
            }

            if (storages.isEmpty()) {
                // Aucun stockage réseau encore : le dossier distant ne peut pas se choisir sans en ajouter un.
                item(key = "none") {
                    NoRemoteStorage(
                        onAdd = { nav.open(Screen.AjoutStockage()) },
                        modifier = Modifier.padding(top = 16.dp),
                    )
                }
                return@PageLazyColumn
            }

            item(key = "chips") {
                StorageChips(
                    storages = storages,
                    selectedId = storageId,
                    onSelect = { s ->
                        if (s.id != storageId) {
                            storageId = s.id
                            path = "/"
                        }
                    },
                    modifier = Modifier.padding(top = 12.dp),
                )
            }

            if (storage != null) {
                item(key = "breadcrumb") {
                    Breadcrumb(
                        rootIcon = storage.type.shapeSpec().icon,
                        rootLabel = stringResource(R.string.create_folder_root, storageRef(storage.name, NameForm.De)),
                        rootTint = AllSyncTheme.storage[storage.type].accent,
                        path = segments,
                        onNavigate = { depth -> path = "/" + segments.take(depth).joinToString("/") },
                        modifier = Modifier.padding(top = 12.dp),
                    )
                }
            }

            when {
                ready == null && slow -> item(key = "state") { Box(Modifier.padding(top = 12.dp)) { Loading() } }
                failed != null && storage != null -> item(key = "state") {
                    Box(Modifier.padding(top = 12.dp)) {
                        FolderError(
                            failed, storage,
                            onRetry = { attempt++ },
                            onSettings = {
                                runCatching {
                                    context.startActivity(
                                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null)),
                                    )
                                }
                            },
                        )
                    }
                }
                ready != null && entries.isEmpty() -> item(key = "state") { Box(Modifier.padding(top = 12.dp)) { Empty() } }
                // Le rang dans la clé : un serveur peut rendre deux fois le même nom, et une clé en double plante.
                else -> itemsIndexed(
                    entries,
                    key = { i, entry -> "row:${shown?.storageId}:${shown?.path}:$i:${entry.name}" },
                    contentType = { _, _ -> "row" },
                ) { i, entry ->
                    FolderRow(
                        entry = entry,
                        shape = groupShape(i, entries.size, outer = 20.dp, inner = 6.dp),
                        onOpen = if (entry.isDirectory && ready != null) ({ open(entry.name) }) else null,
                        modifier = Modifier.padding(top = if (i == 0) 12.dp else 2.dp).riseWith(entrance, i),
                    )
                }
            }

            item(key = "new") {
                TextPillButton(
                    stringResource(R.string.create_folder_new),
                    onClick = { naming = true },
                    modifier = Modifier.padding(top = 8.dp),
                    icon = Sym.CreateNewFolder,
                    enabled = storage != null && ready != null && failed == null,
                )
            }
        }

        if (storages.isNotEmpty()) FloatingActionBar(
            Modifier.align(Alignment.BottomCenter),
            contentPadding = PaddingValues(start = 20.dp, top = 8.dp, end = 8.dp, bottom = 8.dp),
            spacing = 12.dp,
        ) {
            BarCaption(stringResource(R.string.create_folder_chosen), path, Modifier.weight(1f))
            BarButton(
                stringResource(R.string.action_choose),
                onClick = {
                    vm.updateDraft { it.withEndpoint(side, Endpoint(storageId, path)) }
                    nav.back()
                },
                enabled = storage != null && failed == null,
            )
        }
    }

    if (naming) {
        NewFolderDialog(
            existing = entries.map { it.name },
            onDismiss = { naming = false },
            onCreate = { folder ->
                naming = false
                val id = storageId
                val parent = path
                scope.launch {
                    try {
                        val createdPath = vm.repository.createFolder(id, parent, folder)
                        if (storageId == id && path == parent) path = createdPath
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: StorageException) {
                        createError = e.error
                    } catch (e: Exception) {
                        createError = StorageError.Io(e.message)
                    }
                }
            },
        )
    }

    createError?.let { error ->
        AlertDialog(
            onDismissRequest = { createError = null },
            title = { Text(stringResource(R.string.create_folder_new_failed)) },
            text = {
                Text(
                    storageErrorText(error, storage?.name.orEmpty()),
                    style = rf(14, 20), color = cs.onSurfaceVariant,
                )
            },
            confirmButton = { TextButton({ createError = null }) { Text(stringResource(R.string.action_ok)) } },
        )
    }
}

/** Le dossier distant se choisit sur un stockage réseau, et il n'y en a aucun : « Ajouter un stockage ». */
@Composable
private fun NoRemoteStorage(onAdd: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerLow)
            .padding(horizontal = 16.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            stringResource(R.string.create_folder_no_remote), style = rf(14, 20), color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        TextPillButton(stringResource(R.string.create_add_storage), onClick = onAdd, icon = Sym.Add)
    }
}

/**
 * Le dossier n'a pas pu être lu : la raison (stockage injoignable, accès refusé…) dans la carte vide, et l'action qui
 * peut la lever (« Réessayer », ou « Autoriser » pour l'accès à tous les fichiers).
 */
@Composable
private fun FolderError(error: StorageError, storage: Storage, onRetry: () -> Unit, onSettings: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(cs.errorContainer)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            storageErrorText(error, storage.name),
            style = rf(14, 20), color = cs.onErrorContainer, textAlign = TextAlign.Center,
        )
        if (error == StorageError.AllFilesAccessMissing) {
            TextPillButton(stringResource(R.string.dash_allow), onClick = onSettings, icon = Sym.Folder)
        } else {
            TextPillButton(stringResource(R.string.dash_retry), onClick = onRetry, icon = Sym.Refresh)
        }
    }
}

private fun parentOf(path: String): String = path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }

/** Les stockages en puces défilantes (hauteur 40, rayon 20, écart 8) ; la puce choisie prend le container du type. */
@Composable
private fun StorageChips(storages: List<Storage>, selectedId: Long, onSelect: (Storage) -> Unit, modifier: Modifier = Modifier) {
    val state = rememberLazyListState()
    val label = stringResource(R.string.create_folder_storages)
    LaunchedEffect(Unit) {
        val i = storages.indexOfFirst { it.id == selectedId }
        if (i > 0 && state.layoutInfo.visibleItemsInfo.none { it.index == i && it.offset + it.size <= state.layoutInfo.viewportEndOffset }) {
            state.scrollToItem(i)
        }
    }
    LazyRow(
        modifier.fillMaxWidth().semantics { contentDescription = label },
        state = state,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        itemsIndexed(storages, key = { _, s -> s.id }) { _, s ->
            StorageChip(storageTitle(s), s.type, selected = s.id == selectedId, onClick = { onSelect(s) })
        }
    }
}

/**
 * Une entrée du dossier (maquette : 60 dp, padding 12, écart 12, `surfaceContainerLow`, coins 20/6) : vignette 40 r12
 * (`primaryContainer` + `folder` pour un dossier ; `surfaceContainerHigh` + `draft`, textes `onSurfaceVariant` et sans
 * chevron pour un fichier, qu'on ne peut pas choisir), nom 15/20/600, détail 12/16.
 */
@Composable
private fun FolderRow(entry: FolderEntry, shape: androidx.compose.ui.graphics.Shape, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    val dir = entry.isDirectory
    val detail = if (dir) {
        val items = entry.itemCount?.let { pluralStringResource(R.plurals.create_folder_items, it, formatCount(it)) }
            ?: stringResource(R.string.create_folder_dir)
        if (entry.modifiedAt?.toLocalDate() == AppClock.now().toLocalDate()) stringResource(R.string.create_folder_modified_today, items) else items
    } else {
        stringResource(R.string.create_folder_file, formatBytes(entry.sizeBytes ?: 0))
    }
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clip(shape)
            .background(cs.surfaceContainerLow)
            .then(if (onOpen != null) Modifier.clickable(role = Role.Button, onClick = onOpen) else Modifier)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp))
                .background(if (dir) cs.primaryContainer else cs.surfaceContainerHigh),
            contentAlignment = Alignment.Center,
        ) {
            Symbol(
                if (dir) Sym.Folder else Sym.Draft, size = 20.dp, filled = true, description = null,
                tint = if (dir) cs.onPrimaryContainer else cs.onSurfaceVariant,
            )
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(
                entry.name, style = rf(15, 20, 600), color = if (dir) cs.onSurface else cs.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Text(detail, style = rf(12, 16), color = cs.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (dir) Symbol(Sym.ChevronRight, size = 20.dp, tint = cs.onSurfaceVariant, description = null)
    }
}

/** Le dossier tarde à répondre : indicateur circulaire 24 dp `primary` (comme la recherche du premier lancement). */
@Composable
private fun Loading() {
    val label = stringResource(R.string.create_folder_loading)
    Box(
        Modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) { CircularProgressIndicator(Modifier.size(24.dp), color = cs.primary, strokeWidth = 3.dp) }
}

@Composable
private fun Empty() {
    Box(
        Modifier.fillMaxWidth().heightIn(min = 60.dp).clip(RoundedCornerShape(20.dp)).background(cs.surfaceContainerLow)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(R.string.create_folder_empty), style = rf(14, 20), color = cs.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}

/** « Nouveau dossier ici » : dialogue M3 (comme ceux d'ART) avec un champ ; « Créer » tant que le nom est valable. */
@Composable
private fun NewFolderDialog(existing: List<String>, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        awaitFrame()
        runCatching { focus.requestFocus() }
    }
    val trimmed = name.trim()
    val error = when {
        '/' in trimmed || '\\' in trimmed -> stringResource(R.string.create_folder_new_invalid)
        existing.any { it.equals(trimmed, ignoreCase = true) } -> stringResource(R.string.create_folder_new_exists)
        else -> null
    }
    val valid = trimmed.isNotEmpty() && trimmed != "." && trimmed != ".." && error == null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.create_folder_new_title)) },
        text = {
            Column {
                FilledField(
                    value = name,
                    onValueChange = { name = it },
                    modifier = Modifier.focusRequester(focus),
                    label = stringResource(R.string.create_folder_new_label),
                    size = FieldSize.Compact,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { if (valid) onCreate(trimmed) }),
                )
                if (error != null) {
                    Text(error, Modifier.padding(top = 6.dp), style = rf(13, 18), color = cs.error)
                }
            }
        },
        confirmButton = {
            TextButton({ onCreate(trimmed) }, enabled = valid) { Text(stringResource(R.string.create_folder_new_create)) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
