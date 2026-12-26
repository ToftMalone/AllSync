package com.allsync.ui.screens.config

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageStatus
import com.allsync.data.model.StorageTestResult
import com.allsync.data.model.StorageType
import com.allsync.data.model.needsSecretAgain
import com.allsync.storage.StorageError
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Chiffrement d'un serveur FTP : aucun (port 21), FTPS explicite (21), FTPS implicite (990). */
internal enum class FtpSecurity { None, Explicit, Implicit }

/** Résultat du bouton « Tester », affiché dans le bouton lui-même (SPEC §10 Q35). */
internal sealed interface TestState {
    data object Idle : TestState
    data object Testing : TestState
    /** Réponse sans erreur ; [freeBytes] si le serveur donne son espace libre ; [encrypted] faux pour un repli SMB en clair. */
    data class Ok(val freeBytes: Long? = null, val encrypted: Boolean? = null) : TestState

    /** [incomplete] : il manque l'adresse ; sinon [error] dit pourquoi le stockage n'a pas répondu. */
    data class Failed(val incomplete: Boolean, val error: StorageError? = null) : TestState

    /** Rien n'a été envoyé : le secret du coffre ne sert qu'au serveur d'origine, il faut le retaper. */
    data object RetypeSecret : TestState
}

/** Les types proposés dans le formulaire (le téléphone n'en est pas un). */
internal val FormTypes = listOf(StorageType.SMB, StorageType.SFTP, StorageType.WEBDAV, StorageType.FTP)

/**
 * Le formulaire d'Ajouter un stockage, gardé par `MainViewModel.storageForm` tant que sa page est ouverte. Le nom suit le type tant qu'on ne l'a pas touché
 * (« NAS », « Serveur »…) ; le port suit le type et le chiffrement FTP tant qu'il vaut le port par défaut précédent.
 * Toute modification efface le résultat du dernier test. Le mot de passe et la clé ne vont pas dans [Storage] : ils
 * passent par [secret] jusqu'au coffre chiffré, et ne sont jamais écrits dans l'état sauvegardé par Android.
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
    domain: String = "",
    passive: Boolean = true,
    pinnedFingerprint: String? = null,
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
    var domain by mutableStateOf(domain); private set
    var passive by mutableStateOf(passive); private set

    /** Contenu du fichier de clé choisi (jamais sauvegardé hors de la mémoire). */
    var keyBytes: ByteArray? = null; private set
    var passphrase by mutableStateOf(""); private set

    /** Clé d'hôte du serveur SFTP enregistré, qu'on modifie ; null pour les autres et pour un nouveau stockage. */
    private val savedPin = pinnedFingerprint.takeIf { type == StorageType.SFTP }

    /** Empreinte acceptée (SSH ou TLS) ; effacée si l'adresse change ([hostChanged]). */
    var pinnedFingerprint by mutableStateOf(pinnedFingerprint)
    var test by mutableStateOf<TestState>(TestState.Idle)

    /** Empreinte présentée par le serveur au premier contact (ou différente de celle acceptée) : à confirmer. */
    var fingerprint by mutableStateOf<StorageTestResult.ConfirmFingerprint?>(null)

    /** Enregistrement en cours, puis l'id du stockage enregistré, ou un échec à montrer. */
    var saving by mutableStateOf(false)
    var savedId by mutableStateOf<Long?>(null)
    var saveFailed by mutableStateOf(false)

    /** Stockage enregistré sans son mot de passe ni sa clé, que le coffre a refusé : à dire jusqu'à la saisie suivante. */
    var secretNotSaved by mutableStateOf(false)

    /** Son id : « Enregistrer » reprend ce stockage au lieu d'en ajouter un second. */
    var keptId by mutableStateOf<Long?>(null); private set

    /** Le stockage [storageId] est enregistré, mais pas son secret : le formulaire reste ouvert pour réessayer. */
    fun keepWithoutSecret(storageId: Long) {
        keptId = storageId
        saving = false
        secretNotSaved = true
        opened = content() // le reste est enregistré, et le message dit ce qui ne l'est pas : rien à abandonner
    }

    /** Rang du dernier test : le résultat d'un test plus ancien, ou d'avant une modification, ne compte plus. */
    private var testId = 0
    private var testJob: Job? = null

    /** Tout ce qu'on peut saisir, empreinte acceptée comprise. */
    private fun content() = listOf(
        type, name, host, port, share, url, user, password, auth, keyName, ftp, domain, passive, passphrase, pinnedFingerprint,
    )

    private var opened = content()

    /** Le formulaire vient d'être pré-rempli : c'est son état de départ, il n'y a rien à perdre. */
    fun markOpened() { opened = content() }

    /** Quelque chose a été saisi et serait perdu en fermant (un enregistrement lancé, lui, va au bout). */
    val hasUnsavedInput: Boolean get() = !saving && savedId == null && content() != opened

    private fun edited() {
        testId++
        testJob?.cancel()
        testJob = null
        fingerprint = null
        test = TestState.Idle
        secretNotSaved = false
    }

    /** Lance [run] dans [scope] et montre son résultat, sauf si le formulaire a changé entre-temps. */
    fun startTest(scope: CoroutineScope, run: suspend () -> StorageTestResult) {
        edited()
        val id = testId
        test = TestState.Testing
        testJob = scope.launch {
            val result = run()
            // Un client bloqué dans sa connexion n'entend pas l'annulation : seul le rang fait foi.
            if (id != testId) return@launch
            test = when (result) {
                is StorageTestResult.Ok -> TestState.Ok(result.freeBytes, result.encrypted)
                StorageTestResult.RetypeSecret -> TestState.RetypeSecret
                is StorageTestResult.Failed -> TestState.Failed(incomplete = false, error = result.error)
                is StorageTestResult.ConfirmFingerprint -> {
                    fingerprint = result
                    TestState.Idle
                }
            }
        }
    }

    /**
     * Il manque de quoi s'identifier, et le coffre ne peut pas l'avoir : nouveau stockage, ou passage du mot de passe à
     * la clé SSH (ou l'inverse), ou autre serveur ([retypeSecret]), ou secret que le coffre vient de refuser. Enregistré
     * ainsi, il échouerait à chaque synchro.
     */
    fun missingSecret(existing: Storage?): Boolean {
        val auth = toStorage(existing).auth
        return auth != StorageAuth.None && secret() == null && (existing?.auth != auth || keptId != null) || retypeSecret(existing)
    }

    /** Autre serveur ou connexion devenue non chiffrée : le secret du coffre ne le suit pas, il faut le retaper. */
    fun retypeSecret(existing: Storage?): Boolean =
        existing != null && secret() == null && toStorage(existing).needsSecretAgain(existing)

    /**
     * L'adresse a changé : l'empreinte acceptée ne vaut plus. Sauf celle déjà enregistrée d'un SFTP : le même serveur qui
     * a seulement changé d'adresse a la même clé, et un autre serveur doit alerter au lieu de passer pour nouveau.
     */
    private fun hostChanged() {
        pinnedFingerprint = savedPin.takeIf { type == StorageType.SFTP }
    }

    fun selectType(t: StorageType, defaultName: (StorageType) -> String) {
        if (t == type) return
        tidyAddress()
        val oldDefault = defaultPort(type, ftp)
        type = t
        hostChanged()
        if (!nameTouched) name = defaultName(t)
        if (port.isBlank() || port == oldDefault.toString()) port = defaultPort(t, ftp).toString()
        tidyAddress() // collée avant de choisir le type : son port et son chiffrement valent maintenant
        edited()
    }

    fun updateName(v: String) { name = v; nameTouched = true; edited() }
    fun updateHost(v: String) { if (v.trim() != host) hostChanged(); host = v.trim(); edited() }
    fun updatePort(v: String) { port = v.filter(Char::isDigit).take(5); edited() }
    fun updateShare(v: String) { share = v; edited() }
    fun updateUrl(v: String) { if (v.trim() != url) hostChanged(); url = v.trim(); edited() }
    fun updateDomain(v: String) { domain = v.trim(); edited() }
    fun updatePassive(v: Boolean) { passive = v; edited() }
    fun updatePassphrase(v: String) { passphrase = v; edited() }
    fun updateUser(v: String) { user = v; edited() }
    fun updatePassword(v: String) { password = v; edited() }
    fun updateAuth(v: StorageAuth) { auth = v; edited() }
    fun updateKey(name: String?, bytes: ByteArray?) { keyName = name; keyBytes = bytes; edited() }

    fun updateFtp(v: FtpSecurity) {
        if (v == ftp) return
        val oldDefault = defaultPort(type, ftp)
        ftp = v
        if (port.isBlank() || port == oldDefault.toString()) port = defaultPort(type, v).toString()
        edited()
    }

    /** Appareil trouvé sur le réseau : type, adresse, port annoncé, chemin WebDAV, et son nom si on n'en a pas tapé. */
    fun applyDevice(d: DiscoveredDevice, defaultName: (StorageType) -> String) {
        selectType(d.type, defaultName)
        if (!nameTouched) name = d.name
        hostChanged()
        if (d.type == StorageType.WEBDAV) {
            url = webDavUrl(d.host, d.port, d.path, d.secure || d.port == null)
        } else {
            if (d.type == StorageType.FTP && d.secure) ftp = if (d.port == 990) FtpSecurity.Implicit else FtpSecurity.Explicit
            host = d.host
            port = (d.port ?: defaultPort(d.type, ftp)).toString()
        }
        edited()
    }

    /**
     * Le secret à enregistrer ou à tester : la clé choisie (SFTP), sinon le mot de passe tapé. Null si rien n'a été
     * saisi : en modification, le secret déjà enregistré reste celui du coffre.
     */
    fun secret(): StorageSecret? = when {
        type == StorageType.SFTP && auth == StorageAuth.SshKey ->
            keyBytes?.let { StorageSecret.SshKey(it.copyOf(), passphrase.takeIf(String::isNotEmpty)?.toCharArray()) }
        password.isNotEmpty() -> StorageSecret.Password(password.toCharArray())
        else -> null
    }

    /** L'adresse tapée ou collée, décomposée (sauf WebDAV) ; null si ce n'en est pas une. */
    private val address: StorageAddress? get() = StorageAddress.parse(host, type)

    /** Le port : celui de l'adresse si elle en porte un, sinon celui de son champ. */
    val portNumber: Int? get() = address?.port ?: port.toIntOrNull()?.takeIf { it in 1..65535 }

    /** Le chiffrement FTP : une adresse « ftps:// » n'est jamais prise pour une connexion en clair. */
    private val ftpSecurity: FtpSecurity
        get() = when {
            ftp != FtpSecurity.None || address?.tls != true -> ftp
            portNumber == 990 -> FtpSecurity.Implicit
            else -> FtpSecurity.Explicit
        }

    /** Adresse WebDAV décomposée, null si ce n'est pas une URL http(s) avec un hôte. */
    private val webdav: Uri? get() = StorageAddress.webDav(url)

    private val Uri?.isPlainHttp: Boolean get() = this?.scheme.equals("http", ignoreCase = true)

    /** L'hôte à joindre (pour le test et les messages). */
    val target: String? get() = if (type == StorageType.WEBDAV) webdav?.host else address?.host

    /** Une adresse est tapée, mais elle est illisible : à dire sous son champ. */
    val badAddress: Boolean
        get() = target == null && !StorageAddress.isBeginning(if (type == StorageType.WEBDAV) url else host)

    /**
     * Range une adresse collée dans ses champs (« \\NAS\photos » : adresse et partage) et complète celle de WebDAV, quand
     * on quitte le champ. Ne change rien à ce qui est testé ou enregistré : [toStorage] la lit déjà ainsi.
     */
    fun tidyAddress() {
        if (type == StorageType.WEBDAV) {
            if (webdav != null) url = StorageAddress.completeWebDav(url) ?: url
            return
        }
        val a = address ?: return
        // « ftps://nas » collée avant de choisir FTP : gardée telle quelle, sinon son chiffrement serait oublié.
        if (StorageAddress.isForeign(host, type)) return
        ftp = ftpSecurity
        host = a.host
        a.port?.let { port = it.toString() }
        if (a.share.isNotEmpty()) share = a.share
    }

    /** Assez rempli pour tester : une adresse joignable. */
    val canTest: Boolean get() = target != null && (type == StorageType.WEBDAV || portNumber != null)

    /** SFTP demande toujours un compte. Un ancien stockage enregistré sans reste modifiable tel quel. */
    fun missingUser(existing: Storage?): Boolean =
        type == StorageType.SFTP && user.isBlank() && !(existing?.type == type && existing.username == null)

    /**
     * Identifiants et fichiers passeraient en clair : FTP sans TLS, WebDAV en http, SMB invité ou dont la dernière
     * connexion (ce test, sinon celle du stockage enregistré à la même adresse) s'est faite sans chiffrement.
     */
    fun unencrypted(existing: Storage?): Boolean = when (type) {
        StorageType.FTP -> ftpSecurity == FtpSecurity.None
        StorageType.WEBDAV -> webdav.isPlainHttp
        // Invité (sans utilisateur) : dit après un test réussi ou pour le stockage enregistré, pas sur un formulaire
        // qu'on commence à peine à remplir.
        StorageType.SMB -> when (val t = test) {
            is TestState.Ok -> user.isBlank() || t.encrypted == false
            else -> existing != null && existing.type == type && existing.host == target && existing.port == portNumber &&
                (existing.connectedUnencrypted || existing.auth == StorageAuth.None && user.isBlank())
        }
        else -> false
    }

    /** Assez rempli pour enregistrer : un nom et une adresse valides. */
    val canSave: Boolean get() = name.isNotBlank() && canTest

    /** Le stockage à enregistrer ; garde l'état connu de [existing] tant que l'adresse ne change pas. */
    fun toStorage(existing: Storage?): Storage {
        val uri = webdav
        val newHost = target
        val newPort = if (type == StorageType.WEBDAV) {
            uri?.port?.takeIf { it > 0 } ?: if (uri.isPlainHttp) 80 else 443
        } else portNumber
        val sameTarget = existing != null && existing.type == type && existing.host == newHost && existing.port == newPort
        return Storage(
            id = existing?.id ?: keptId ?: 0,
            type = type,
            name = name.trim(),
            host = newHost,
            port = newPort,
            username = user.trim().ifBlank { null },
            share = when (type) {
                StorageType.SMB -> address?.share.orEmpty().ifEmpty { share.trim().trim('/') }.ifBlank { null }
                StorageType.WEBDAV -> uri?.path?.takeIf { it.isNotBlank() && it != "/" }
                else -> null
            },
            secure = when (type) {
                StorageType.WEBDAV -> !uri.isPlainHttp
                StorageType.FTP -> ftpSecurity != FtpSecurity.None
                else -> false
            },
            // Sans utilisateur, connexion anonyme (FTP, SMB invité, WebDAV public) ; SFTP demande toujours un compte.
            auth = when {
                type == StorageType.SFTP -> auth
                user.isBlank() -> StorageAuth.None
                else -> StorageAuth.Password
            },
            domain = domain.takeIf { type == StorageType.SMB && it.isNotBlank() },
            implicitTls = type == StorageType.FTP && ftpSecurity == FtpSecurity.Implicit,
            passiveMode = passive,
            pinnedFingerprint = pinnedFingerprint,
            offlineSince = existing?.offlineSince?.takeIf { sameTarget },
            alertIgnoredAt = existing?.alertIgnoredAt?.takeIf { sameTarget },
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
                s.implicitTls -> FtpSecurity.Implicit
                else -> FtpSecurity.Explicit
            }
            val url = if (s.type == StorageType.WEBDAV && s.host != null) webDavUrl(s.host, s.port, s.share, s.secure) else ""
            return StorageForm(
                type = s.type, name = s.name, nameEdited = true,
                host = if (s.type == StorageType.WEBDAV) "" else s.host.orEmpty(),
                port = (s.port ?: defaultPort(s.type, ftp)).toString(),
                share = s.share.orEmpty(), url = url, user = s.username.orEmpty(),
                auth = s.auth.takeIf { it != StorageAuth.None } ?: StorageAuth.Password, ftp = ftp,
                domain = s.domain.orEmpty(), passive = s.passiveMode, pinnedFingerprint = s.pinnedFingerprint,
            )
        }

        /** « https://hôte[:port]/chemin », le port omis s'il vaut celui du schéma. */
        fun webDavUrl(host: String, port: Int?, path: String?, secure: Boolean): String {
            val scheme = if (secure) "https" else "http"
            val defaultPort = if (secure) 443 else 80
            val p = port?.takeIf { it != defaultPort }?.let { ":$it" }.orEmpty()
            val tail = path?.takeIf { it.isNotBlank() }?.let { if (it.startsWith("/")) it else "/$it" }.orEmpty()
            return "$scheme://$host$p$tail"
        }
    }
}
