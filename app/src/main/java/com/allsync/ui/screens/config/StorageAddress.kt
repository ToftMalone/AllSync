package com.allsync.ui.screens.config

import android.net.Uri
import androidx.core.net.toUri
import com.allsync.data.model.StorageType

/**
 * L'adresse d'un serveur SMB, SFTP ou FTP telle qu'on la tape ou la colle, décomposée : « nas.local », « nas:445 »,
 * « smb://nas/photos », « \\NAS\photos ». [port] et [share] (SMB) sont ceux qu'elle contient, null ou vide sinon ;
 * [tls] : elle demande un FTP chiffré (« ftps:// »).
 */
internal data class StorageAddress(val host: String, val port: Int? = null, val share: String = "", val tls: Boolean = false) {
    companion object {
        private val WithScheme = Regex("^([a-z][a-z0-9+.-]*)://(.*)$", RegexOption.IGNORE_CASE)
        private val Bracketed = Regex("^(\\[[^]]+])(?::(\\d*))?$")
        private val ForbiddenInHost = Regex("[\\s/\\\\:?#@\"<>|*]")
        private val IPv6 = Regex("^\\[?[0-9a-f:.]+(%[\\w.-]+)?]?$", RegexOption.IGNORE_CASE)
        private val Beginning = Regex("^([a-z][a-z0-9+.-]*:)?[/\\\\]{0,2}$", RegexOption.IGNORE_CASE)

        /** Le début d'une adresse (« https:// », « \\ ») : rien à lui reprocher, on tape encore. */
        fun isBeginning(text: String): Boolean = Beginning.matches(text.trim())

        /** L'adresse d'un autre protocole que [type] (« ftps://nas » pour SMB). */
        fun isForeign(text: String, type: StorageType): Boolean =
            WithScheme.find(text.trim())?.let { it.groupValues[1].lowercase() !in schemes(type) } == true

        /** Null si [text] n'est pas une adresse. Le port et le partage d'une adresse d'un autre protocole ne valent rien ici. */
        fun parse(text: String, type: StorageType): StorageAddress? {
            val raw = text.trim().replace('\\', '/')
            val scheme = WithScheme.find(raw)
            val known = !isForeign(raw, type)
            val rest = scheme?.groupValues?.get(2) ?: raw.removePrefix("//")
            val authority = rest.substringBefore('/').substringAfterLast('@')
            val (host, port) = split(authority) ?: return null
            if (!isHost(host)) return null
            val number = if (port.isEmpty()) null else port.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val share = if (type == StorageType.SMB) rest.substringAfter('/', "").trim('/') else ""
            val tls = type == StorageType.FTP && scheme?.groupValues?.get(1)?.lowercase() in setOf("ftps", "ftpes")
            return if (known) StorageAddress(host, number, share, tls) else StorageAddress(host)
        }

        /**
         * Une adresse WebDAV http(s) ; « https:// » est ajouté s'il manque, jamais échangé avec « http:// ». Null si
         * [text] n'en est pas une.
         */
        fun webDav(text: String): Uri? {
            val url = completeWebDav(text) ?: return null
            return runCatching { url.toUri() }.getOrNull()?.takeIf { uri -> uri.host?.let(::isHost) == true }
        }

        /** [text] avec son « https:// », null pour un autre protocole ou un début d'adresse. */
        fun completeWebDav(text: String): String? {
            val url = text.trim()
            val scheme = WithScheme.find(url)?.groupValues?.get(1)
            return when {
                isBeginning(url) -> null
                scheme != null -> url.takeIf { scheme.equals("https", ignoreCase = true) || scheme.equals("http", ignoreCase = true) }
                // « https:cloud » ou « http:/cloud » : une faute de frappe, pas un serveur nommé « https ».
                url.startsWith("https:", ignoreCase = true) || url.startsWith("http:", ignoreCase = true) -> null
                else -> "https://$url"
            }
        }

        private fun schemes(type: StorageType): Set<String> = when (type) {
            StorageType.SMB -> setOf("smb", "cifs")
            StorageType.SFTP -> setOf("sftp", "ssh")
            StorageType.FTP -> setOf("ftp", "ftps", "ftpes")
            else -> emptySet()
        }

        /** « hôte:port » en deux ; une adresse IPv6 sans crochets n'a pas de port. */
        private fun split(authority: String): Pair<String, String>? = when {
            authority.startsWith("[") -> Bracketed.find(authority)?.let { it.groupValues[1] to it.groupValues[2] }
            authority.count { it == ':' } > 1 -> authority to ""
            else -> authority.substringBefore(':') to authority.substringAfter(':', "")
        }

        private fun isHost(host: String): Boolean =
            host.isNotEmpty() && (!ForbiddenInHost.containsMatchIn(host) || ':' in host && IPv6.matches(host))
    }
}
