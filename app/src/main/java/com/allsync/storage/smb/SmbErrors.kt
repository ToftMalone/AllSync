package com.allsync.storage.smb

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.hierynomus.mserref.NtStatus
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.smbj.common.SMBRuntimeException
import com.hierynomus.smbj.session.SMB2GuestSigningRequiredException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeoutException

/** Traduction des erreurs de smbj vers [StorageError] (docs/spec/etape2.md §4.3). Fonctions pures. */
internal object SmbErrors {

    /** Étape de la connexion où l'erreur est survenue : un refus n'a pas le même sens à l'identification. */
    enum class Stage { Connect, Authenticate, TreeConnect, Operation }

    fun of(e: Throwable, path: String, stage: Stage = Stage.Operation, share: String? = null): StorageError {
        if (e is StorageException) return e.error
        findApi(e)?.let { return ofStatus(it.status, it.statusCode, path, stage, share, it.message) }
        // Le serveur n'a ouvert qu'une session invitée pour un compte (nom inconnu de lui, ou faux serveur).
        if (hasCause(e) { it is SMB2GuestSigningRequiredException }) return StorageError.AuthFailed
        networkError(e)?.let { return it }
        if (stage != Stage.Operation) return StorageError.Unreachable(e.message)
        return when (e) {
            is TransportException -> StorageError.Unreachable(e.message)
            is SMBRuntimeException -> StorageError.Unreachable(e.message) // smbj enveloppe ses coupures ainsi
            is IOException -> StorageError.Io(e.message)
            else -> StorageError.Io(e.message ?: e.javaClass.simpleName)
        }
    }

    fun ofStatus(
        status: NtStatus?,
        code: Long,
        path: String,
        stage: Stage = Stage.Operation,
        share: String? = null,
        message: String? = null,
    ): StorageError {
        if (stage == Stage.Authenticate) {
            return when (status) {
                NtStatus.STATUS_LOGON_FAILURE, NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_PASSWORD_EXPIRED,
                NtStatus.STATUS_ACCOUNT_DISABLED, NtStatus.STATUS_LOGON_TYPE_NOT_GRANTED,
                -> StorageError.AuthFailed
                else -> StorageError.Protocol("SMB auth ${statusName(status, code)}")
            }
        }
        if (stage == Stage.TreeConnect) {
            return when (status) {
                NtStatus.STATUS_BAD_NETWORK_NAME, NtStatus.STATUS_BAD_NETWORK_PATH, NtStatus.STATUS_NOT_FOUND,
                -> StorageError.ShareNotFound(share)
                // Partage existant mais interdit à ce compte : rien ne sert d'essayer fichier par fichier.
                NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_LOGON_FAILURE -> StorageError.AuthFailed
                else -> StorageError.Protocol("SMB partage ${statusName(status, code)}")
            }
        }
        return when (status) {
            NtStatus.STATUS_OBJECT_NAME_NOT_FOUND, NtStatus.STATUS_OBJECT_PATH_NOT_FOUND, NtStatus.STATUS_NO_SUCH_FILE,
            NtStatus.STATUS_NOT_FOUND, NtStatus.STATUS_FILE_DELETED, NtStatus.STATUS_DELETE_PENDING,
            -> StorageError.NotFound(path)
            NtStatus.STATUS_OBJECT_NAME_COLLISION -> StorageError.AlreadyExists(path)
            NtStatus.STATUS_ACCESS_DENIED, NtStatus.STATUS_CANNOT_DELETE -> StorageError.AccessDenied(path)
            NtStatus.STATUS_DISK_FULL -> StorageError.NoSpace
            NtStatus.STATUS_NOT_A_DIRECTORY -> StorageError.NotADirectory(path)
            NtStatus.STATUS_FILE_IS_A_DIRECTORY -> StorageError.IsADirectory(path)
            NtStatus.STATUS_DIRECTORY_NOT_EMPTY -> StorageError.DirectoryNotEmpty(path)
            NtStatus.STATUS_OBJECT_NAME_INVALID, NtStatus.STATUS_NAME_TOO_LONG -> StorageError.NameNotAllowed(path)
            NtStatus.STATUS_SHARING_VIOLATION, NtStatus.STATUS_FILE_LOCK_CONFLICT, NtStatus.STATUS_LOCK_NOT_GRANTED,
            -> StorageError.Busy(path)
            NtStatus.STATUS_NOT_SUPPORTED, NtStatus.STATUS_INVALID_INFO_CLASS -> StorageError.Unsupported("SMB ${statusName(status, code)}")
            NtStatus.STATUS_NETWORK_NAME_DELETED, NtStatus.STATUS_USER_SESSION_DELETED,
            -> StorageError.Unreachable("SMB ${statusName(status, code)}")
            NtStatus.STATUS_BAD_NETWORK_NAME -> StorageError.ShareNotFound(share)
            NtStatus.STATUS_LOGON_FAILURE -> StorageError.AuthFailed
            else -> when (code) {
                STATUS_QUOTA_EXCEEDED -> StorageError.NoSpace
                STATUS_INSUFFICIENT_RESOURCES -> StorageError.Busy(path)
                else -> StorageError.Protocol("SMB ${statusName(status, code)}${message?.let { " : $it" } ?: ""}")
            }
        }
    }

    private fun statusName(status: NtStatus?, code: Long) =
        status?.name ?: "0x%08X".format(code)

    private fun hasCause(e: Throwable, match: (Throwable) -> Boolean): Boolean =
        generateSequence(e) { it.cause }.take(8).any(match)

    private fun findApi(e: Throwable): SMBApiException? {
        var t: Throwable? = e
        var depth = 0
        while (t != null && depth < 8) {
            if (t is SMBApiException) return t
            t = t.cause
            depth++
        }
        return null
    }

    /** Erreurs réseau trouvées dans la chaîne des causes, ou null. */
    fun networkError(e: Throwable?): StorageError? {
        var t = e
        var depth = 0
        while (t != null && depth < 8) {
            when (t) {
                is UnknownHostException -> return StorageError.Unreachable(t.message)
                is ConnectException, is NoRouteToHostException, is SocketTimeoutException, is SocketException ->
                    return if (isEperm(t)) StorageError.LocalNetworkDenied else StorageError.Unreachable(t.message)
                is InterruptedIOException, is TimeoutException -> return StorageError.Unreachable(t.message)
            }
            t = t.cause
            depth++
        }
        return null
    }

    private fun isEperm(t: Throwable): Boolean {
        val m = t.message?.lowercase() ?: return false
        return m.contains("eperm") || m.contains("operation not permitted")
    }

    private const val STATUS_QUOTA_EXCEEDED = 0xC0000044L
    private const val STATUS_INSUFFICIENT_RESOURCES = 0xC000009AL
}
