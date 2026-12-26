package com.allsync.storage.crypt

import com.allsync.storage.ConnectionInfo
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Un stockage dont tout ce qui est sous [root] est chiffré, contenu et noms, au format de `rclone crypt`
 * (docs/spec/etape2.md §4.6). Le moteur voit les chemins, les tailles et le contenu en clair ; [inner] ne voit que du
 * chiffré. [root] lui-même garde son nom.
 *
 * - Rien ne s'écrit hors de [root], et aucun chemin n'est transmis en clair : dans le doute, une erreur.
 * - Un nom qui ne se déchiffre pas est rendu [RemoteEntry.skipped] : il existe, il est inconnu, il n'est jamais pris pour un
 *   fichier absent. [checkFolder] refuse un dossier où rien ne se déchiffre.
 * - Pas de reprise d'un envoi ([StorageCapabilities.resumeWrite] faux) : il faudrait continuer le même nonce.
 */
class CryptStorageClient(
    private val inner: StorageClient,
    root: String,
    internal val keys: CryptKeys,
) : StorageClient {
    private val root = StoragePaths.normalize(root)
    private val names = NameCipher(keys)

    @Volatile private var adapted: Pair<StorageCapabilities, StorageCapabilities>? = null

    /** Celles de [inner] (FTP ne les connaît qu'une fois connecté), vues à travers le chiffrement. */
    override val capabilities: StorageCapabilities
        get() {
            val caps = inner.capabilities
            adapted?.let { (from, to) -> if (from === caps) return to }
            return caps.copy(
                resumeWrite = false,
                // « A.jpg » et « a.jpg » ont des noms chiffrés différents, qui n'ont ni majuscule ni signe interdit.
                caseInsensitive = false,
                maxNameBytes = NameCipher.maxClearBytes(caps.maxNameBytes),
                forbiddenNameChars = "",
                mangledNames = false,
            ).also { adapted = caps to it }
        }

    /**
     * Refuse ([StorageError.EncryptedFolderUnreadable]) un dossier qui contient des éléments dont aucun nom ne se déchiffre.
     * Un dossier vide, ou pas encore créé, convient. À appeler avant de lire ou d'écrire quoi que ce soit.
     */
    suspend fun checkFolder() {
        // Pas encore de dossier : le moteur décide s'il peut le créer.
        val entries = inner.namesIn(root) ?: return
        if (entries.isNotEmpty() && entries.none { clearName(it) != null }) {
            throw StorageException(StorageError.EncryptedFolderUnreadable(root))
        }
    }

    /** Vrai si au moins un nom du dossier se déchiffre avec ce mot de passe ; null si le dossier est absent ou vide. */
    suspend fun holdsReadableNames(): Boolean? =
        inner.namesIn(root)?.takeIf { it.isNotEmpty() }?.any { clearName(it) != null }

    override suspend fun testConnection(): ConnectionInfo = inner.testConnection()

    override suspend fun stat(path: String): RemoteEntry? = at(path) { inner.stat(encrypted(path))?.let { clear(it, path) } }

    override suspend fun list(path: String): List<RemoteEntry> = at(path) {
        inner.list(encrypted(path)).map { e ->
            val name = clearName(e.name)
            when {
                name != null -> clear(e, StoragePaths.join(path, name))
                // Fichiers cachés que le serveur ou un ordinateur pose tout seul : ni à lire, ni à signaler chaque fois.
                isClutter(e.name) -> unknown(StoragePaths.join(path, e.name), SkippedEntry.NotFollowed)
                // Le nom montré ne doit pas être celui d'un vrai fichier du job, qui passerait pour inconnu lui aussi.
                else -> unknown(StoragePaths.join(path, "${e.name} (illisible)"), e.skipped ?: SkippedEntry.UndecodableName)
            }
        }
    }

    override suspend fun openRead(path: String, offset: Long): InputStream = withContext(Dispatchers.IO) {
        at(path) {
            require(offset >= 0) { "décalage négatif" }
            val file = encrypted(path)
            val block = offset / CryptFormat.BLOCK
            val nonce = ByteArray(CryptFormat.NONCE)
            var stream = Repathed(inner.openRead(file, 0), path)
            try {
                readHeader(stream, nonce, path)
                if (block > 0) {
                    stream.close()
                    stream = Repathed(inner.openRead(file, CryptFormat.HEADER + block * CryptFormat.SEALED_BLOCK), path)
                    CryptFormat.addTo(nonce, block)
                }
            } catch (e: Throwable) {
                runCatching { stream.close() }
                throw e
            }
            DecryptingInputStream(stream, keys, nonce, (offset % CryptFormat.BLOCK).toInt(), path)
        }
    }

    private fun readHeader(stream: InputStream, nonce: ByteArray, path: String) {
        val header = ByteArray(CryptFormat.HEADER)
        val magic = CryptFormat.MAGIC
        if (stream.readUpTo(header, header.size) < header.size) throw StorageException(StorageError.Undecryptable(path, cut = true))
        if (magic.indices.any { header[it] != magic[it] }) throw StorageException(StorageError.Undecryptable(path))
        header.copyInto(nonce, 0, magic.size)
    }

    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) =
        at(path) {
            if (append) throw StorageException(StorageError.Unsupported("reprise d'un envoi chiffré"))
            val sealed = EncryptingInputStream(source, keys)
            inner.upload(
                inside(path), sealed, if (length < 0) -1 else CryptFormat.encryptedSize(length), append = false,
            ) { sent -> onProgress(CryptFormat.clearSize(sent)) }
        }

    override suspend fun mkdirs(path: String) = at(path) { inner.mkdirs(encrypted(path)) }

    override suspend fun delete(path: String) = at(path) { inner.delete(inside(path)) }

    override suspend fun rename(from: String, to: String, replace: Boolean) = try {
        inner.rename(inside(from), inside(to), replace)
    } catch (e: StorageException) {
        // Le nom de l'erreur dit laquelle des deux extrémités est en cause.
        throw e.at(if (e.error is StorageError.AlreadyExists || e.error is StorageError.NameNotAllowed) to else from)
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean =
        at(path) { inner.setModified(inside(path), modifiedAt) }

    override suspend fun space(path: String): SpaceInfo? =
        inner.space(if (StoragePaths.relativize(root, path) == null) root else encrypted(path))

    override fun close() = inner.close()

    // -- noms --

    /** Le chemin chiffré de [path], qui doit être [root] ou dessous. */
    private fun encrypted(path: String): String {
        val rel = StoragePaths.relativize(root, path)
            ?: throw StorageException(StorageError.Unsupported("hors du dossier chiffré"))
        if (rel.isEmpty()) return root
        return StoragePaths.join(root, rel.split('/').joinToString("/") {
            names.encrypt(it) ?: throw StorageException(StorageError.NameNotAllowed(path))
        })
    }

    /** Comme [encrypted], mais jamais [root] : il appartient à l'utilisateur. */
    private fun inside(path: String): String {
        if (StoragePaths.normalize(path) == root) throw StorageException(StorageError.Unsupported("racine du dossier chiffré"))
        return encrypted(path)
    }

    /**
     * Le nom en clair de [raw], ou null. Il doit redonner [raw] : sinon toute opération sur le nom en clair viserait un autre
     * élément. Un serveur insensible à la casse peut en changer les lettres.
     */
    private fun clearName(raw: String): String? =
        names.decrypt(raw)?.takeIf { raw.equals(names.encrypt(it), ignoreCase = inner.capabilities.caseInsensitive) }

    private fun clear(e: RemoteEntry, path: String): RemoteEntry = e.copy(
        path = StoragePaths.normalize(path),
        size = if (e.isDirectory || e.skipped != null) 0 else CryptFormat.clearSize(e.size),
        alias = null,
    )

    private fun unknown(path: String, why: SkippedEntry) = RemoteEntry(path, isDirectory = false, skipped = why)

    // -- erreurs : le chemin en clair, le chiffré ne dirait rien à personne --

    private inline fun <T> at(path: String, block: () -> T): T = try {
        block()
    } catch (e: StorageException) {
        throw e.at(path)
    }

    /** Les erreurs de lecture portent le chemin en clair, elles aussi. */
    private class Repathed(private val stream: InputStream, private val path: String) : InputStream() {
        override fun read(): Int = try {
            stream.read()
        } catch (e: StorageException) {
            throw e.at(path)
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = try {
            stream.read(b, off, len)
        } catch (e: StorageException) {
            throw e.at(path)
        }

        override fun close() = try {
            stream.close()
        } catch (e: StorageException) {
            throw e.at(path)
        }
    }

    companion object {
        private val CLUTTER = setOf(
            ".ds_store", "thumbs.db", "desktop.ini", "@eadir", "#recycle", "#snapshot", ".@__thumb", "lost+found",
            ".fseventsd", ".spotlight-v100", ".trashes", ".temporaryitems", ".apdisk",
            // Racine d'un disque Windows, d'un partage QNAP.
            "\$recycle.bin", "system volume information", "@recycle", "@recently-snapshot",
        )

        private val ENCRYPTED_NAME = Regex("[0-9a-v]{26,}", RegexOption.IGNORE_CASE)

        /** Dossiers ouverts au plus par [holdsEncryptedFiles]. */
        private const val MAX_PROBED = 20

        private fun isClutter(name: String) = name.startsWith("._") || name.lowercase() in CLUTTER

        /** Les noms bruts de [folder], sans ceux que [isClutter] écarte ; null s'il n'existe pas. */
        private suspend fun StorageClient.namesIn(folder: String): List<String>? = try {
            list(folder).map { it.name }.filterNot(::isClutter)
        } catch (e: StorageException) {
            if (e.error is StorageError.NotFound || e.error is StorageError.NotADirectory) null else throw e
        }

        /**
         * Vrai si [folder], lu sans chiffrement par [client], ne contient que des noms chiffrés et que le premier fichier
         * trouvé dessous commence comme un fichier de `rclone crypt`. Un dossier où du clair est déjà mêlé n'est pas reconnu.
         * Un dossier ordinaire ne coûte qu'une liste.
         */
        internal suspend fun holdsEncryptedFiles(client: StorageClient, folder: String): Boolean = try {
            val names = client.namesIn(folder)
            !names.isNullOrEmpty() && names.all(ENCRYPTED_NAME::matches) && firstFile(client, folder)?.let { file ->
                val start = ByteArray(CryptFormat.MAGIC.size)
                withContext(Dispatchers.IO) { client.openRead(file, 0).use { it.readUpTo(start, start.size) } }
                start.contentEquals(CryptFormat.MAGIC)
            } == true
        } catch (e: StorageException) {
            // Illisible : le parcours le dira comme d'habitude.
            if (e.error.connectionLevel) throw e
            false
        }

        private suspend fun firstFile(client: StorageClient, folder: String): String? {
            val folders = ArrayDeque(listOf(folder))
            repeat(MAX_PROBED) {
                val entries = client.list(folders.removeFirstOrNull() ?: return null)
                    .filter { it.skipped == null && ENCRYPTED_NAME.matches(it.name) }
                entries.firstOrNull { !it.isDirectory }?.let { return it.path }
                entries.forEach { folders += it.path }
            }
            return null
        }

        private fun StorageException.at(path: String): StorageException {
            val clear = when (val e = error) {
                is StorageError.NotFound -> e.copy(path = path)
                is StorageError.AlreadyExists -> e.copy(path = path)
                is StorageError.AccessDenied -> e.copy(path = path)
                is StorageError.TooLarge -> e.copy(path = path)
                is StorageError.NotADirectory -> e.copy(path = path)
                is StorageError.IsADirectory -> e.copy(path = path)
                is StorageError.DirectoryNotEmpty -> e.copy(path = path)
                is StorageError.NameNotAllowed -> e.copy(path = path)
                is StorageError.Busy -> e.copy(path = path)
                else -> return this
            }
            return if (clear == error) this else StorageException(clear, this)
        }
    }
}
