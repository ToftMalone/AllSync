package com.allsync.storage.webdav

import com.allsync.storage.StoragePaths
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Adresses WebDAV : découpe d'une URL saisie (« https://cloud.maison.lan/remote.php/dav/files/thomas/ ») en hôte, port,
 * sécurité et chemin de base (`Storage.share`), et chemin de base Nextcloud / ownCloud.
 */
object WebDavUrl {
    data class Parts(val secure: Boolean, val host: String, val port: Int, val basePath: String)

    /** Vrai si [basePath] est une adresse WebDAV Nextcloud / ownCloud (dates fixables par PROPPATCH). */
    fun isNextcloud(basePath: String?): Boolean = basePath?.contains("/remote.php/") == true

    /**
     * Découpe [url] (avec ou sans `http(s)://` ; https par défaut). Les segments du chemin sont décodés
     * (`%20` → espace). Null si l'adresse est illisible.
     */
    fun parse(url: String): Parts? {
        val raw = url.trim().takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if ("://" in raw) raw else "https://$raw"
        val u = withScheme.toHttpUrlOrNull() ?: return null
        val path = u.pathSegments.filter { it.isNotEmpty() }.joinToString("/", prefix = "/")
        return Parts(u.isHttps, u.host, u.port, StoragePaths.normalize(path))
    }
}
