package com.allsync.storage

import java.text.Normalizer

/** Chemins des stockages : absolus, séparés par `/`, `/` = racine (voir [StorageClient]). */
object StoragePaths {
    const val ROOT = "/"

    /**
     * Met [path] en forme : `/` initial, pas de `/` final ni de `//`, `.` retirés ; `..` refusé. `\\` n'est pas un
     * séparateur : c'est un caractère permis dans un nom sur SFTP, FTP et WebDAV (SMB l'interdit dans les noms).
     */
    fun normalize(path: String): String {
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        require(parts.none { it == ".." }) { "Chemin avec .. refusé : $path" }
        return if (parts.isEmpty()) ROOT else parts.joinToString("/", prefix = "/")
    }

    /** [child] (relatif, avec ou sans `/`) sous [parent]. */
    fun join(parent: String, child: String): String {
        val c = child.trim('/')
        if (c.isEmpty()) return normalize(parent)
        val p = normalize(parent)
        return normalize(if (p == ROOT) "/$c" else "$p/$c")
    }

    /** Dossier parent (`/` pour un enfant de la racine et pour la racine). */
    fun parent(path: String): String {
        val p = normalize(path)
        val i = p.lastIndexOf('/')
        return if (i <= 0) ROOT else p.substring(0, i)
    }

    /** Dernier élément (`""` pour la racine). */
    fun name(path: String): String = normalize(path).substringAfterLast('/')

    /** Chemin de [path] relatif à [root] (sans `/` initial ; `""` si égal), ou null s'il n'est pas dessous. */
    fun relativize(root: String, path: String): String? {
        val r = normalize(root)
        val p = normalize(path)
        return when {
            p == r -> ""
            r == ROOT -> p.removePrefix("/")
            p.startsWith("$r/") -> p.substring(r.length + 1)
            else -> null
        }
    }

    /**
     * Clé de comparaison d'un chemin relatif entre deux stockages : Unicode NFC (macOS/Samba écrivent parfois en NFD),
     * et minuscules si l'un des deux côtés est insensible à la casse.
     */
    fun matchKey(relative: String, caseInsensitive: Boolean): String {
        val nfc = Normalizer.normalize(relative, Normalizer.Form.NFC)
        return if (caseInsensitive) nfc.lowercase() else nfc
    }
}
