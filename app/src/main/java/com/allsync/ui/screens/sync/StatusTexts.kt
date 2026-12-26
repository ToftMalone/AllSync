package com.allsync.ui.screens.sync

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import com.allsync.R
import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.HistoryEntry
import com.allsync.data.model.needsDeletionReview
import com.allsync.nav.Screen
import com.allsync.data.model.RunFailure
import com.allsync.data.model.Storage
import com.allsync.storage.StorageError
import com.allsync.ui.components.storageRef
import com.allsync.util.NameForm
import com.allsync.util.formatCount
import java.time.LocalDateTime

// Textes des erreurs, communs au tableau de bord, au Détail du job, à l'Historique, à Synchro terminée, à l'Analyse,
// à Choisir un dossier et à Ajouter un stockage. Les données ne portent que des causes ; le texte vient d'ici.

/**
 * Ce qu'une synchro a transféré, dans son sens : « 38 fichiers envoyés », « 12 fichiers reçus », « 152 envoyés,
 * 144 reçus » (à double sens), « 3 fichiers renommés », « 80 fichiers supprimés » ou « 38 envoyés, 3 renommés,
 * 2 supprimés », « 0 fichier » s'il n'y avait rien à faire.
 */
@Composable
internal fun transferredText(e: HistoryEntry): String {
    val counts = listOf(
        Triple(e.sent, R.plurals.cfg_history_files_sent, R.plurals.contenu_sent),
        Triple(e.received, R.plurals.cfg_history_files_received, R.plurals.contenu_received),
        Triple(e.renamed, R.plurals.exec_done_renamed, R.plurals.contenu_renamed),
        Triple(e.removed, R.plurals.exec_done_deleted, R.plurals.contenu_deleted),
    ).filter { it.first > 0 }
    if (counts.isEmpty()) return pluralStringResource(R.plurals.cfg_history_files, 0, formatCount(0))
    return counts.map { (n, alone, short) -> pluralStringResource(if (counts.size == 1) alone else short, n, formatCount(n)) }
        .joinToString(stringResource(R.string.sync_list_sep))
}

/**
 * Pourquoi une synchro a échoué : « NAS injoignable, nouvel essai à 09:12 », « Le dossier /photos est introuvable sur
 * le NAS »… [retryAt] ajoute l'heure du nouvel essai quand il y en a un.
 */
@Composable
internal fun failureText(failure: RunFailure?, storages: Map<Long, Storage>, retryAt: LocalDateTime? = null): String {
    val unknown = stringResource(R.string.cfg_history_unknown_storage)
    fun name(id: Long) = storages[id]?.name ?: unknown
    // Dans une phrase, le nom prend son article (« sur le NAS », « du NAS ») ; en tête d'un libellé bref, non.
    @Composable
    fun plain(id: Long) = storages[id]?.let { storageRef(it.name) } ?: stringResource(R.string.dash_unknown_storage_plain)
    @Composable
    fun de(id: Long) = storages[id]?.let { storageRef(it.name, NameForm.De) } ?: stringResource(R.string.dash_unknown_storage_de)
    val retry = retryAt?.format(TimeFormat)
    return when (failure) {
        is RunFailure.StorageUnreachable ->
            if (retry != null) stringResource(R.string.cfg_history_unreachable_retry, name(failure.storageId), retry)
            else stringResource(R.string.cfg_history_unreachable, name(failure.storageId))
        is RunFailure.AuthRejected ->
            if (retry != null) stringResource(R.string.cfg_history_auth_retry, name(failure.storageId), retry)
            else stringResource(R.string.cfg_history_auth, name(failure.storageId))
        is RunFailure.IdentityChanged -> stringResource(R.string.dash_failure_identity, de(failure.storageId))
        is RunFailure.IdentityUnknown -> stringResource(R.string.dash_error_fingerprint_unknown, de(failure.storageId))
        is RunFailure.CertificateMismatch -> stringResource(
            R.string.dash_error_tls_names, de(failure.storageId), failure.names.take(MAX_CERTIFICATE_NAMES).joinToString(", "),
        )
        is RunFailure.FolderMissing -> stringResource(R.string.dash_failure_folder, failure.path, plain(failure.storageId))
        is RunFailure.FolderEmptied ->
            stringResource(R.string.dash_failure_folder_emptied, failure.path, plain(failure.storageId))
        is RunFailure.NoSpace -> stringResource(R.string.dash_failure_no_space, plain(failure.storageId))
        RunFailure.AllFilesAccessMissing -> stringResource(R.string.dash_failure_all_files)
        RunFailure.LocalNetworkDenied -> stringResource(R.string.dash_failure_local_network)
        RunFailure.Interrupted -> stringResource(R.string.dash_failure_interrupted)
        is RunFailure.Unexpected -> when (val guard = failure.guard) {
            is RunFailure.Guard.MassDeletion -> {
                val n = guard.count ?: 0
                when {
                    guard.count == null -> stringResource(R.string.dash_failure_deletions)
                    guard.onPhone -> pluralStringResource(R.plurals.dash_failure_deletions_phone, n, formatCount(n))
                    else -> pluralStringResource(R.plurals.dash_failure_deletions_remote, n, formatCount(n))
                }
            }
            RunFailure.Guard.NestedFolders -> stringResource(R.string.dash_failure_nested)
            null -> when (failure.message) {
                RunFailure.TLS_SESSION_REUSE -> stringResource(R.string.dash_failure_tls_reuse)
                RunFailure.TLS_UNSUPPORTED -> stringResource(R.string.dash_failure_tls_unsupported)
                RunFailure.JOB_INVALID -> stringResource(R.string.dash_failure_job_invalid)
                RunFailure.ENCRYPTION_PASSWORD_MISSING -> stringResource(R.string.dash_failure_encryption_password)
                RunFailure.ENCRYPTED_FOLDER_UNREADABLE -> stringResource(R.string.dash_failure_encrypted_folder)
                RunFailure.FOLDER_ENCRYPTED -> stringResource(R.string.dash_failure_folder_encrypted)
                else -> stringResource(R.string.dash_failure_unexpected)
            }
        }
        null -> stringResource(R.string.cfg_history_failed)
    }
}

/**
 * Où un échec se règle : l'Analyse pour des suppressions ou un dossier vidé à confirmer, la page du stockage (« Tester »)
 * pour une identification refusée, une identité jamais vérifiée ou changée, ou une adresse que le certificat ne couvre
 * pas. Null : nulle part en particulier.
 */
internal fun failureScreen(failure: RunFailure?, jobId: Long): Screen? = when {
    failure.needsDeletionReview -> Screen.Analyse(jobId)
    failure is RunFailure.AuthRejected -> Screen.AjoutStockage(editStorageId = failure.storageId)
    failure is RunFailure.IdentityUnknown -> Screen.AjoutStockage(editStorageId = failure.storageId)
    failure is RunFailure.IdentityChanged -> Screen.AjoutStockage(editStorageId = failure.storageId)
    failure is RunFailure.CertificateMismatch -> Screen.AjoutStockage(editStorageId = failure.storageId)
    else -> null
}

/** Un certificat peut couvrir des dizaines d'adresses : on n'en montre que les premières. */
private const val MAX_CERTIFICATE_NAMES = 4

/** « accès refusé », « fichier introuvable »… (après « 12 fichiers non copiés · »). */
@Composable
internal fun fileErrorKindText(kind: FileErrorKind): String = stringResource(
    when (kind) {
        FileErrorKind.AccessDenied -> R.string.dash_file_error_access
        FileErrorKind.NotFound -> R.string.dash_file_error_not_found
        FileErrorKind.NoSpace -> R.string.dash_file_error_no_space
        FileErrorKind.NameNotAllowed -> R.string.dash_file_error_name
        FileErrorKind.TooLarge -> R.string.dash_file_error_too_large
        FileErrorKind.Changed -> R.string.dash_file_error_changed
        FileErrorKind.Network -> R.string.dash_file_error_network
        FileErrorKind.Undecryptable -> R.string.dash_file_error_undecryptable
        FileErrorKind.Other -> R.string.dash_file_error_other
    },
)

/** « 12 fichiers non copiés · accès refusé ». */
@Composable
internal fun notCopiedText(count: Int, kind: FileErrorKind?): String {
    val head = pluralStringResource(R.plurals.dash_not_copied, count, formatCount(count))
    return if (kind == null) head else stringResource(R.string.dash_two_parts, head, fileErrorKindText(kind))
}

/**
 * Ce que dit une erreur de stockage, pour un test de connexion, une analyse ou un dossier qu'on n'a pas pu ouvrir
 * ([name] : le nom du stockage seul ; chaque phrase lui donne l'article qu'il faut).
 */
@Composable
internal fun storageErrorText(error: StorageError, name: String): String {
    val capital = storageRef(name, NameForm.Capital)
    val plain = storageRef(name)
    val de = storageRef(name, NameForm.De)
    return storageErrorText(error, capital, plain, de)
}

@Composable
private fun storageErrorText(error: StorageError, capital: String, plain: String, de: String): String = when (error) {
    is StorageError.Unreachable -> stringResource(R.string.dash_error_unreachable, capital)
    StorageError.LocalNetworkDenied -> stringResource(R.string.dash_failure_local_network)
    StorageError.AuthFailed -> stringResource(R.string.dash_error_auth, capital)
    is StorageError.KeyUnusable -> stringResource(
        when (error.reason) {
            StorageError.KeyUnusable.Reason.NotAPrivateKey -> R.string.dash_error_key_invalid
            StorageError.KeyUnusable.Reason.PassphraseMissing -> R.string.dash_error_key_passphrase_missing
            StorageError.KeyUnusable.Reason.PassphraseWrong -> R.string.dash_error_key_passphrase_wrong
        },
        de,
    )
    StorageError.SecretMissing -> stringResource(R.string.dash_error_secret_missing, de)
    is StorageError.FingerprintUnknown -> stringResource(R.string.dash_error_fingerprint_unknown, de)
    is StorageError.FingerprintChanged -> stringResource(R.string.dash_failure_identity, de)
    is StorageError.TlsError -> when {
        error.names.isNotEmpty() ->
            stringResource(R.string.dash_error_tls_names, de, error.names.take(MAX_CERTIFICATE_NAMES).joinToString(", "))
        error.detail == StorageError.TlsError.SESSION_REUSE -> stringResource(R.string.dash_error_tls_reuse, capital)
        error.detail == StorageError.TlsError.UNSUPPORTED -> stringResource(R.string.dash_error_tls_unsupported, capital)
        else -> stringResource(R.string.dash_error_tls, plain)
    }
    is StorageError.ShareNotFound -> stringResource(R.string.dash_error_share, error.share.orEmpty(), plain)
    StorageError.AllFilesAccessMissing -> stringResource(R.string.dash_failure_all_files)
    StorageError.EncryptionPasswordMissing -> stringResource(R.string.dash_error_encryption_password)
    is StorageError.EncryptedFolderUnreadable -> stringResource(R.string.dash_error_encrypted_folder, error.path)
    is StorageError.FolderEncrypted -> stringResource(R.string.dash_error_folder_encrypted, error.path)
    is StorageError.Undecryptable -> stringResource(R.string.dash_error_undecryptable, error.path)
    is StorageError.NotFound -> stringResource(R.string.dash_error_not_found, error.path)
    is StorageError.AlreadyExists -> stringResource(R.string.dash_error_exists, error.path)
    is StorageError.AccessDenied -> stringResource(R.string.dash_error_access, error.path)
    StorageError.NoSpace -> stringResource(R.string.dash_failure_no_space, plain)
    is StorageError.TooLarge -> stringResource(R.string.dash_error_too_large, error.path)
    is StorageError.NotADirectory -> stringResource(R.string.dash_error_not_directory, error.path)
    is StorageError.IsADirectory -> stringResource(R.string.dash_error_other)
    is StorageError.DirectoryNotEmpty -> stringResource(R.string.dash_error_other)
    is StorageError.NameNotAllowed -> stringResource(R.string.dash_error_name, error.path)
    is StorageError.Busy -> stringResource(R.string.dash_error_busy, error.path)
    is StorageError.Unsupported -> stringResource(R.string.dash_error_unsupported, capital)
    is StorageError.Protocol ->
        if (error.redirect != null) stringResource(R.string.dash_error_redirect, capital, error.redirect)
        else stringResource(R.string.dash_error_protocol, capital)
    is StorageError.Io -> stringResource(R.string.dash_error_other)
}
