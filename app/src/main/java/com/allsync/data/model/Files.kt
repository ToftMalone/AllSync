package com.allsync.data.model

import java.time.LocalDateTime

/** Genre d'un fichier, pour sa vignette (image, vidéo, musique, document…). */
enum class FileKind {
    Image, Video, Audio, Document, Other;

    companion object {
        private val images = setOf("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "raw")
        private val videos = setOf("mp4", "mov", "mkv", "webm", "3gp", "avi")
        private val audio = setOf("mp3", "flac", "ogg", "opus", "m4a", "wav", "aac")
        private val documents = setOf("pdf", "doc", "docx", "odt", "txt", "md", "xls", "xlsx", "ods", "ppt", "pptx", "drawio")

        fun of(fileName: String): FileKind = when (fileName.substringAfterLast('.', "").lowercase()) {
            in images -> Image
            in videos -> Video
            in audio -> Audio
            in documents -> Document
            else -> Other
        }
    }
}

/** Une entrée du sélecteur de dossier (Dossier). Les fichiers sont montrés grisés, sans pouvoir être choisis. */
data class FolderEntry(
    val name: String,
    val isDirectory: Boolean,
    /** Nombre d'éléments d'un dossier. */
    val itemCount: Int? = null,
    /** Taille d'un fichier. */
    val sizeBytes: Long? = null,
    val modifiedAt: LocalDateTime? = null,
) {
    /** Fichier ou dossier caché (nom en point : `.nomedia`, `.thumbnails`) : masqué dans le choix de dossier. */
    val isHidden: Boolean get() = name.startsWith('.')
}

/** Un appareil trouvé sur le réseau local (Premier stockage, « Chercher sur le réseau local »). */
data class DiscoveredDevice(
    val name: String,
    val type: StorageType,
    val host: String,
    /** Port annoncé (mDNS) ou trouvé ouvert ; null = port par défaut du type. */
    val port: Int? = null,
    /** Chemin annoncé (TXT `path=` de `_webdav._tcp`), ou null. */
    val path: String? = null,
    /** HTTPS / FTPS déjà détecté. */
    val secure: Boolean = false,
)
