package com.allsync.storage.sftp

import com.allsync.storage.StorageError
import com.allsync.storage.StorageError.KeyUnusable.Reason
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.JSch
import com.jcraft.jsch.JSchChangedHostKeyException
import com.jcraft.jsch.JSchException
import com.jcraft.jsch.JSchUnknownHostKeyException
import com.jcraft.jsch.KeyPair
import com.jcraft.jsch.SftpException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/**
 * Traduction des exceptions de jsch vers [StorageError] (docs/spec/etape2.md §4.3). Fonctions pures, testées sans
 * serveur.
 */
internal object SftpErrors {

    /**
     * Erreur de connexion ou d'identification (session SSH). [observed] : empreinte vue pendant la poignée de main,
     * [pinned] : celle qui était épinglée.
     */
    fun ofSession(e: Throwable, observed: String?, pinned: String?): StorageError {
        if (e is StorageException) return e.error
        networkError(e)?.let { return it }
        return when (e) {
            is JSchUnknownHostKeyException -> StorageError.FingerprintUnknown(observed ?: "")
            is JSchChangedHostKeyException -> StorageError.FingerprintChanged(pinned ?: "", observed ?: "")
            is JSchException -> ofJschMessage(e.message.orEmpty(), observed, pinned)
            is IOException -> StorageError.Io(e.message)
            else -> StorageError.Io(e.message ?: e.javaClass.simpleName)
        }
    }

    /** Ce qui empêche [key] de servir (fichier qui n'est pas une clé privée, phrase secrète), ou null si elle s'ouvre. */
    fun ofKey(key: StorageSecret.SshKey): StorageError? {
        val pair = try {
            KeyPair.load(JSch(), key.privateKey.copyOf(), null)
        } catch (e: Exception) {
            return StorageError.KeyUnusable(Reason.NotAPrivateKey)
        }
        try {
            if (!pair.isEncrypted) return null
            val pass = key.passphrase?.takeIf { it.isNotEmpty() }?.let { String(it).toByteArray(Charsets.UTF_8) }
                ?: return StorageError.KeyUnusable(Reason.PassphraseMissing)
            val opened = try {
                pair.decrypt(pass)
            } catch (e: Exception) {
                false
            } catch (e: OutOfMemoryError) {
                false // mauvaise phrase secrète : jsch lit une longueur au hasard dans la clé mal déchiffrée
            } finally {
                pass.fill(0)
            }
            return if (opened) null else StorageError.KeyUnusable(Reason.PassphraseWrong)
        } finally {
            pair.dispose()
        }
    }

    private fun ofJschMessage(msg: String, observed: String?, pinned: String?): StorageError {
        val m = msg.lowercase()
        return when {
            m.startsWith("unknownhostkey") -> StorageError.FingerprintUnknown(observed ?: "")
            m.startsWith("hostkey has been changed") || m.contains("changedhostkey") ->
                StorageError.FingerprintChanged(pinned ?: "", observed ?: "")
            m.contains("auth fail") || m.contains("auth cancel") || m.contains("userauth fail") ||
                m.contains("invalid privatekey") || m.contains("invalid private key") || m.contains("passphrase") ->
                StorageError.AuthFailed
            m.contains("timeout") || m.contains("connection refused") || m.contains("connection reset") ||
                m.contains("session is down") || m.contains("session is not connected") ||
                m.contains("socket is not established") || m.contains("connection closed") ||
                m.contains("end of io stream") || m.contains("unknownhost") || m.contains("no route") ->
                StorageError.Unreachable(msg)
            m.contains("operation not permitted") -> StorageError.LocalNetworkDenied
            else -> StorageError.Protocol("SSH : $msg")
        }
    }

    /**
     * Erreur d'une opération SFTP sur [path]. [targetExists] : pour un échec générique (SSH_FX_FAILURE) d'une
     * création, dit si la cible existe déjà (sinon null).
     */
    fun ofSftp(e: SftpException, path: String, targetExists: Boolean? = null): StorageError {
        networkError(e.cause)?.let { return it }
        val msg = e.message.orEmpty()
        val m = msg.lowercase()
        return when (e.id) {
            ChannelSftp.SSH_FX_NO_SUCH_FILE, SSH_FX_NO_SUCH_PATH -> StorageError.NotFound(path)
            ChannelSftp.SSH_FX_PERMISSION_DENIED, SSH_FX_WRITE_PROTECT -> StorageError.AccessDenied(path)
            ChannelSftp.SSH_FX_OP_UNSUPPORTED -> StorageError.Unsupported(msg.ifBlank { "SFTP" })
            SSH_FX_FILE_ALREADY_EXISTS -> StorageError.AlreadyExists(path)
            SSH_FX_NO_SPACE_ON_FILESYSTEM, SSH_FX_QUOTA_EXCEEDED -> StorageError.NoSpace
            SSH_FX_DIR_NOT_EMPTY -> StorageError.DirectoryNotEmpty(path)
            SSH_FX_NOT_A_DIRECTORY -> StorageError.NotADirectory(path)
            SSH_FX_FILE_IS_A_DIRECTORY -> StorageError.IsADirectory(path)
            SSH_FX_INVALID_FILENAME -> StorageError.NameNotAllowed(path)
            SSH_FX_LOCK_CONFLICT -> StorageError.Busy(path)
            ChannelSftp.SSH_FX_NO_CONNECTION, ChannelSftp.SSH_FX_CONNECTION_LOST -> StorageError.Unreachable(msg)
            else -> when {
                m.contains("no space") || m.contains("quota") || m.contains("disk full") -> StorageError.NoSpace
                m.contains("permission denied") -> StorageError.AccessDenied(path)
                m.contains("not empty") -> StorageError.DirectoryNotEmpty(path)
                m.contains("file name too long") || m.contains("name too long") -> StorageError.NameNotAllowed(path)
                targetExists == true -> StorageError.AlreadyExists(path)
                m.contains("inputstream is closed") || m.contains("pipe closed") || m.contains("channel is down") ->
                    StorageError.Unreachable(msg)
                else -> StorageError.Protocol("SFTP ${e.id} : $msg")
            }
        }
    }

    /** Erreurs réseau trouvées dans la chaîne des causes, ou null. */
    fun networkError(e: Throwable?): StorageError? {
        var t = e
        var depth = 0
        while (t != null && depth < 8) {
            when (t) {
                is UnknownHostException -> return StorageError.Unreachable(t.message)
                is ConnectException, is NoRouteToHostException, is SocketTimeoutException ->
                    return if (isEperm(t)) StorageError.LocalNetworkDenied else StorageError.Unreachable(t.message)
                is SocketException ->
                    return if (isEperm(t)) StorageError.LocalNetworkDenied else StorageError.Unreachable(t.message)
                is InterruptedIOException -> return StorageError.Unreachable(t.message)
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

    // Codes SFTP v5/v6 que certains serveurs renvoient quand même (jsch ne les nomme pas).
    private const val SSH_FX_NO_SUCH_PATH = 10
    private const val SSH_FX_FILE_ALREADY_EXISTS = 11
    private const val SSH_FX_WRITE_PROTECT = 12
    private const val SSH_FX_NO_SPACE_ON_FILESYSTEM = 14
    private const val SSH_FX_QUOTA_EXCEEDED = 15
    private const val SSH_FX_LOCK_CONFLICT = 17
    private const val SSH_FX_DIR_NOT_EMPTY = 18
    private const val SSH_FX_NOT_A_DIRECTORY = 19
    private const val SSH_FX_INVALID_FILENAME = 20
    private const val SSH_FX_FILE_IS_A_DIRECTORY = 24
}
