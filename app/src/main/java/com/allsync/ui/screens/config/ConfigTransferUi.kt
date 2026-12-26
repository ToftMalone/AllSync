package com.allsync.ui.screens.config

import android.content.res.Resources
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalResources
import com.allsync.MainViewModel
import com.allsync.R
import com.allsync.data.config.ImportResult
import com.allsync.ui.components.LocalToaster
import com.allsync.util.AppClock

/** Types proposés par le sélecteur « Importer une configuration » (un .json arrive parfois sans type précis). */
private val ImportTypes = arrayOf("application/json", "text/plain", "application/octet-stream")

/**
 * « Importer une configuration » (Réglages, Bienvenue) : sélecteur de fichier du système, import, puis un message qui
 * dit ce qui a été ajouté. Renvoie l'action à brancher sur le bouton ; [onImported] suit un import réussi.
 */
@Composable
internal fun rememberConfigImport(vm: MainViewModel, onImported: (ImportResult) -> Unit = {}): () -> Unit {
    val res = LocalResources.current
    val toaster = LocalToaster.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.importConfigFrom(uri) { result ->
            toaster.show(if (result == null) res.getString(R.string.cfg_import_failed) else importResultText(res, result))
            if (result != null) onImported(result)
        }
    }
    return { picker.launch(ImportTypes) }
}

/** « Exporter la configuration » : « Enregistrer sous » du système (JSON), puis un message. */
@Composable
internal fun rememberConfigExport(vm: MainViewModel): () -> Unit {
    val res = LocalResources.current
    val toaster = LocalToaster.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        vm.exportConfigTo(uri) { ok ->
            toaster.show(res.getString(if (ok) R.string.cfg_export_done else R.string.cfg_export_failed))
        }
    }
    return { picker.launch(res.getString(R.string.cfg_export_file_name, AppClock.now().toLocalDate().toString())) }
}

/** « 2 stockages et 3 jobs ajoutés · Jobs en pause : active-les… · 2 stockages demandent leur mot de passe ». */
internal fun importResultText(res: Resources, r: ImportResult): String {
    val storages = res.getQuantityString(R.plurals.cfg_import_storages, r.storages, r.storages)
    val jobs = res.getQuantityString(R.plurals.cfg_import_jobs, r.jobs, r.jobs)
    val added = res.getString(R.string.cfg_import_done, storages, jobs)
    val done = if (r.jobs == 0) added
    else res.getString(R.string.dash_two_parts, added, res.getQuantityString(R.plurals.data_import_jobs_paused, r.jobs))
    val secrets = r.storagesNeedingSecret.size
    val withSecrets = if (secrets == 0) done
    else res.getString(R.string.dash_two_parts, done, res.getQuantityString(R.plurals.cfg_import_needs_secret, secrets, secrets))
    val encrypted = r.jobsNeedingPassword
    return if (encrypted == 0) withSecrets
    else res.getString(R.string.dash_two_parts, withSecrets, res.getQuantityString(R.plurals.cfg_import_needs_encryption, encrypted, encrypted))
}
