package com.allsync.storage.sftp

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo
import java.security.MessageDigest
import java.util.Base64

/**
 * Vérification de la clé d'hôte SSH par épinglage (docs/spec/etape2.md §4.4 et §4.5) : la seule clé acceptée est celle
 * dont l'empreinte vaut [pinned] (format OpenSSH `SHA256:base64`). Rien d'épinglé = premier contact : la clé est
 * refusée (jsch lance alors `JSchUnknownHostKeyException`) et son empreinte est gardée dans [observed] pour être
 * montrée à l'utilisateur. Jamais d'acceptation silencieuse, jamais de `known_hosts` sur disque.
 */
internal class PinnedHostKeyRepository(private val pinned: String?) : HostKeyRepository {

    /** Empreinte de la dernière clé présentée par le serveur. */
    @Volatile
    var observed: String? = null
        private set

    override fun check(host: String?, key: ByteArray?): Int {
        if (key == null) return HostKeyRepository.NOT_INCLUDED
        val fp = fingerprint(key)
        observed = fp
        val expected = pinned?.let(::normalize) ?: return HostKeyRepository.NOT_INCLUDED
        return if (expected == fp) HostKeyRepository.OK else HostKeyRepository.CHANGED
    }

    // Rien n'est jamais ajouté ni retiré : l'épinglage passe par le stockage (storage.pinnedFingerprint).
    override fun add(hostkey: HostKey?, ui: UserInfo?) {}
    override fun remove(host: String?, type: String?) {}
    override fun remove(host: String?, type: String?, key: ByteArray?) {}
    override fun getKnownHostsRepositoryID(): String = "allsync-pinned"
    override fun getHostKey(): Array<HostKey> = emptyArray()
    override fun getHostKey(host: String?, type: String?): Array<HostKey> = emptyArray()

    companion object {
        /** Empreinte OpenSSH d'une clé publique encodée (blob SSH) : `SHA256:` + base64 sans `=`. */
        fun fingerprint(keyBlob: ByteArray): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(keyBlob)
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        }

        /** Accepte une empreinte saisie avec ou sans préfixe `SHA256:` et avec ou sans `=` final. */
        fun normalize(fp: String): String {
            val body = fp.trim().removePrefix("SHA256:").removePrefix("sha256:").trimEnd('=')
            return "SHA256:$body"
        }
    }
}
