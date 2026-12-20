package com.allsync.ui.screens.sync

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.allsync.R
import com.allsync.data.AllSyncRepository
import com.allsync.data.model.FileError
import com.allsync.ui.components.GroupedList
import com.allsync.ui.components.GroupedRow
import com.allsync.ui.components.GroupedRowIcon
import com.allsync.ui.theme.Sym
import com.allsync.ui.theme.cs
import com.allsync.ui.theme.rf
import com.allsync.util.formatCount
import kotlinx.coroutines.CancellationException

/** Au-delà, la liste s'arrête sur « et 12 autres » (le détail complet reste dans l'historique). */
private const val MAX_SHOWN = 30

/**
 * « Fichiers non copiés » d'une exécution (Détail du job, Synchro terminée) : titre de section puis une ligne par fichier
 * (nom, dossier et raison), lus par `repository.fileErrors(runId)`. Rien n'est dessiné tant que la liste est vide.
 */
@Composable
internal fun FileErrorSection(repo: AllSyncRepository, runId: Long, count: Int, modifier: Modifier = Modifier) {
    var errors by remember(runId) { mutableStateOf<List<FileError>>(emptyList()) }
    LaunchedEffect(runId) {
        errors = try {
            repo.fileErrors(runId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }
    }
    if (errors.isEmpty()) return
    Column(modifier) {
        SectionTitle(pluralStringResource(R.plurals.dash_not_copied, count, formatCount(count)))
        val shown = errors.take(MAX_SHOWN)
        val more = (maxOf(count, errors.size) - shown.size).coerceAtLeast(0)
        GroupedList(Modifier.padding(top = 8.dp)) {
            shown.forEachIndexed { i, e ->
                val name = e.path.trimEnd('/').substringAfterLast('/')
                val folder = e.path.trimEnd('/').substringBeforeLast('/', "").ifEmpty { "/" }
                GroupedRow(
                    i, shown.size, name,
                    subtitle = stringResource(R.string.dash_two_parts, fileErrorKindText(e.kind), folder),
                    height = 56.dp,
                    leading = { GroupedRowIcon(Sym.Draft) },
                )
            }
        }
        if (more > 0) {
            Text(
                pluralStringResource(R.plurals.sync_file_errors_more, more, formatCount(more)),
                Modifier.padding(top = 8.dp, start = 4.dp),
                style = rf(13, 18), color = cs.onSurfaceVariant,
            )
        }
    }
}
