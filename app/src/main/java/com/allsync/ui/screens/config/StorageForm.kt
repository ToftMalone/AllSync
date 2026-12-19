package com.allsync.ui.screens.config

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageType

/** Chiffrement d'un serveur FTP : aucun (port 21), FTPS explicite (21), FTPS implicite (990). */
internal enum class FtpSecurity { None, Explicit, Implicit }

/** Résultat du bouton « Tester », affiché dans le bouton lui-même (SPEC §10 Q35). */
internal sealed interface TestState {
    data object Idle : TestState
    data object Testing : TestState
    data object Ok : TestState

    /** [incomplete] : il manque l'adresse ; sinon le stockage n'a pas répondu. */
    data class Failed(val incomplete: Boolean) : TestState
}

/** Les types proposés dans le formulaire (le téléphone n'en est pas un). */
internal val FormTypes = listOf(StorageType.SMB, StorageType.SFTP, StorageType.WEBDAV, StorageType.FTP)

/**
 * Le formulaire d'Ajouter un stockage, survivant à une rotation. Le nom suit le type tant qu'on ne l'a pas touché
 * (« NAS », « Serveur »…) ; le port suit le type et le chiffrement FTP tant qu'il vaut le port par défaut précédent.
 * Toute modification efface le résultat du dernier test. Le mot de passe et la clé ne vont pas dans [Storage] (ils
 * iront dans le Keystore) : ils ne servent ici qu'au test.
 */
internal class StorageForm(
    type: StorageType,
    name: String,
    nameEdited: Boolean,
    host: String,
    port: String,
    share: String,
    url: String,
    user: String,
    auth: StorageAuth,
    ftp: FtpSecurity,
) {
    var type by mutableStateOf(type); private set
    var name by mutableStateOf(name); private set
    private var nameTouched = nameEdited
    var host by mutableStateOf(host); private set
    var port by mutableStateOf(port); private set
    var share by mutableStateOf(share); private set
    var url by mutableStateOf(url); private set
    var user by mutableStateOf(user); private set
    var password by mutableStateOf(""); private set
    var auth by mutableStateOf(auth); private set
    var keyName by mutableStateOf<String?>(null); private set
    var ftp by mutableStateOf(ftp); private set
    var test by mutableStateOf<TestState>(TestState.Idle)

    private fun edited() {
        test = TestState.Idle
    }

    fun selectType(t: StorageType, defaultName: (StorageType) -> String) {
        if (t == type) return
        val oldDefault = defaultPort(type, ftp)
        type = t
        if (!nameTouched) name = defaultName(t)
        if (port.isBlank() || port == oldDefault.toString()) port = defaultPort(t, ftp).toString()
        edited()
    }

    fun updateName(v: String) { name = v; nameTouched = true; edited() }
    fun updateHost(v: String) { host = v.trim(); edited() }
    fun updatePort(v: String) { port = v.filter(Char::isDigit).take(5); edited() }
    fun updateShare(v: String) { share = v; edited() }
    fun updateUrl(v: String) { url = v.trim(); edited() }
    fun updateUser(v: String) { user = v; edited() }
    fun updatePassword(v: String) { password = v; edited() }
    fun updateAuth(v: StorageAuth) { auth = v; edited() }
    fun updateKey(v: String?) { keyName = v; edited() }

    fun updateFtp(v: FtpSecurity) {
        if (v == ftp) return
        val oldDefault = defaultPort(type, ftp)
        ftp = v
        if (port.isBlank() || port == oldDefault.toString()) port = defaultPort(type, v).toString()
        edited()
    }

    /** Appareil trouvé sur le réseau : type, adresse, port par défaut, et son nom si on n'en a pas tapé. */
    fun applyDevice(d: DiscoveredDevice, defaultName: (StorageType) -> String) {
        selectType(d.type, defaultName)
        if (!nameTouched) name = d.name
        if (d.type == StorageType.WEBDAV) url = "https://${d.host}" else host = d.host
        edited()
    }

    val portNumber: Int? get() = port.toIntOrNull()?.takeIf { it in 1..65535 }

    /** Adresse WebDAV décomposée, null si ce n'est pas une URL http(s) avec un hôte. */
    private val webdav: Uri?
        get() = runCatching { url.toUri() }.getOrNull()
            ?.takeIf { (it.scheme == "https" || it.scheme == "http") && !it.host.isNullOrBlank() }

    /** L'hôte à joindre (pour le test et les messages). */
    val target: String? get() = if (type == StorageType.WEBDAV) webdav?.host else host.takeIf { it.isNotBlank() }

    /** Assez rempli pour tester : une adresse joignable. */
    val canTest: Boolean get() = if (type == StorageType.WEBDAV) webdav != null else host.isNotBlank() && portNumber != null

    /** Assez rempli pour enregistrer : un nom et une adresse valides. */
    val canSave: Boolean get() = name.isNotBlank() && canTest

    /** Le stockage à enregistrer ; garde l'état connu de [existing] tant que l'adresse ne change pas. */
    fun toStorage(existing: Storage?): Storage {
        val uri = webdav
        val newHost = if (type == StorageType.WEBDAV) uri?.host else host
        val newPort = if (type == StorageType.WEBDAV) {
            uri?.port?.takeIf { it > 0 } ?: if (uri?.scheme == "http") 80 else 443
        } else portNumber
        val sameTarget = existing != null && existing.type == type && existing.host == newHost && existing.port == newPort
        return Storage(
            id = existing?.id ?: 0,
            type = type,
            name = name.trim(),
            host = newHost,
            port = newPort,
            username = user.trim().ifBlank { null },
            share = when (type) {
                StorageType.SMB -> share.trim().trim('/').ifBlank { null }
                StorageType.WEBDAV -> uri?.path?.takeIf { it.isNotBlank() && it != "/" }
                else -> null
            },
            secure = when (type) {
                StorageType.WEBDAV -> uri?.scheme != "http"
                StorageType.FTP -> ftp != FtpSecurity.None
                else -> false
            },
            auth = if (type == StorageType.SFTP) auth else StorageAuth.Password,
            freeBytes = existing?.freeBytes?.takeIf { sameTarget },
            totalBytes = existing?.totalBytes?.takeIf { sameTarget },
            status = if (sameTarget) existing.status else StorageStatus.Unknown,
            lastSeenAt = existing?.lastSeenAt?.takeIf { sameTarget },
        )
    }

    companion object {
        fun defaultPort(type: StorageType, ftp: FtpSecurity): Int =
            if (type == StorageType.FTP && ftp == FtpSecurity.Implicit) 990 else type.defaultPort ?: 0

        /** Nouveau stockage, pré-rempli avec le type [preset] (SMB par défaut) et l'adresse [host]. */
        fun new(preset: StorageType?, host: String?, defaultName: (StorageType) -> String): StorageForm {
            val type = preset?.takeIf { it in FormTypes } ?: StorageType.SMB
            return StorageForm(
                type = type, name = defaultName(type), nameEdited = false,
                host = if (type == StorageType.WEBDAV) "" else host.orEmpty(),
                port = defaultPort(type, FtpSecurity.None).toString(), share = "",
                url = if (type == StorageType.WEBDAV && host != null) "https://$host" else "",
                user = "", auth = StorageAuth.Password, ftp = FtpSecurity.None,
            )
        }

        /** Modification d'un stockage existant. */
        fun from(s: Storage): StorageForm {
            val ftp = when {
                s.type != StorageType.FTP || !s.secure -> FtpSecurity.None
                // Le modèle ne garde pas le mode FTPS : le port 990 est celui du mode implicite.
                s.port == 990 -> FtpSecurity.Implicit
                else -> FtpSecurity.Explicit
            }
            val url = if (s.type == StorageType.WEBDAV && s.host != null) {
                val scheme = if (s.secure) "https" else "http"
                val defaultPort = if (s.secure) 443 else 80
                val port = s.port?.takeIf { it != defaultPort }?.let { ":$it" }.orEmpty()
                "$scheme://${s.host}$port${s.share.orEmpty()}"
            } else ""
            return StorageForm(
                type = s.type, name = s.name, nameEdited = true,
                host = if (s.type == StorageType.WEBDAV) "" else s.host.orEmpty(),
                port = (s.port ?: defaultPort(s.type, ftp)).toString(),
                share = s.share.orEmpty(), url = url, user = s.username.orEmpty(),
                auth = s.auth.takeIf { it != StorageAuth.None } ?: StorageAuth.Password, ftp = ftp,
            )
        }

        /** Sauvegarde pour rememberSaveable (sans le mot de passe, qui ne quitte pas la mémoire). */
        val Saver: Saver<StorageForm, Any> = listSaver(
            save = {
                listOf(
                    it.type.name, it.name, it.nameTouched, it.host, it.port, it.share, it.url, it.user,
                    it.auth.name, it.ftp.name, it.keyName,
                )
            },
            restore = {
                StorageForm(
                    type = StorageType.valueOf(it[0] as String), name = it[1] as String, nameEdited = it[2] as Boolean,
                    host = it[3] as String, port = it[4] as String, share = it[5] as String, url = it[6] as String,
                    user = it[7] as String, auth = StorageAuth.valueOf(it[8] as String),
                    ftp = FtpSecurity.valueOf(it[9] as String),
                ).apply { keyName = it[10] as String? }
            },
        )
    }
}
