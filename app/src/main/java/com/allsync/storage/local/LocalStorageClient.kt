package com.allsync.storage.local

import com.allsync.storage.ConnectionInfo
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryNotEmptyException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.NotDirectoryException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.coroutines.cancellation.CancellationException

/**
 * Le stockage « Téléphone » (docs/spec/etape2.md §4.4) : `java.io` / `java.nio.file` sous [root], grâce à
 * MANAGE_EXTERNAL_STORAGE. Signature du constructeur figée (appelée par
 * [com.allsync.storage.DefaultStorageClientFactory]).
 *
 * - Renommage atomique (`ATOMIC_MOVE`), dates par `setLastModified`, espace libre du volume (`statvfs`, comme `StatFs`).
 * - Les envois sont synchronisés sur le disque (`fsync`) avant de rendre la main : un renommage qui suit ne publie
 *   jamais un fichier incomplet après une coupure de courant.
 * - Les liens symboliques sont suivis pour les fichiers et ignorés pour les dossiers (pas de boucle, pas de sortie de
 *   [root]).
 *
 * @param root racine du stockage partagé (`Environment.getExternalStorageDirectory()`, `/storage/emulated/0`) ; un
 *   dossier temporaire dans les tests.
 * @param hasAllFilesAccess vrai si l'accès à tous les fichiers est accordé (`Environment.isExternalStorageManager()`) ;
 *   faux → [StorageError.AllFilesAccessMissing] à chaque opération.
 */
class LocalStorageClient(
    private val root: File,
    private val hasAllFilesAccess: () -> Boolean = { true },
) : StorageClient {

    override val capabilities = StorageCapabilities(
        mtimeToleranceMs = 2_000, // FAT/exFAT et sdcardfs arrondissent
        setModified = true,
        atomicReplace = true,
        resumeRead = true,
        resumeWrite = true,
        caseInsensitive = true, // stockage émulé (sdcardfs/FUSE) insensible à la casse
        maxNameBytes = 255,
        forbiddenNameChars = "/\u0000",
    )

    override suspend fun testConnection(): ConnectionInfo = op("/") {
        if (!root.isDirectory) throw StorageException(StorageError.NotFound("/"))
        if (!root.canRead()) throw StorageException(StorageError.AllFilesAccessMissing)
        ConnectionInfo(space = spaceOf(root))
    }

    override suspend fun stat(path: String): RemoteEntry? = op(path) {
        val p = StoragePaths.normalize(path)
        val attrs = attributes(file(p).toPath()) ?: return@op null
        entry(p, attrs)
    }

    override suspend fun list(path: String): List<RemoteEntry> = op(path) {
        val p = StoragePaths.normalize(path)
        val dir = file(p).toPath()
        val attrs = attributes(dir) ?: throw StorageException(StorageError.NotFound(p))
        if (!attrs.isDirectory) throw StorageException(StorageError.NotADirectory(p))
        Files.newDirectoryStream(dir).use { stream ->
            stream.mapNotNull { child ->
                val name = child.fileName?.toString() ?: return@mapNotNull null
                val childPath = StoragePaths.join(p, name)
                val own = try {
                    Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                } catch (_: NoSuchFileException) {
                    return@mapNotNull null // supprimé pendant le listage
                }
                if (own.isSymbolicLink) {
                    val target = try {
                        attributes(child)
                    } catch (_: FileSystemException) {
                        null // en boucle ou refusé
                    }
                    if (target == null || target.isDirectory) {
                        RemoteEntry(childPath, isDirectory = false, skipped = SkippedEntry.NotFollowed)
                    } else {
                        entry(childPath, target)
                    }
                } else {
                    entry(childPath, own)
                }
            }
        }
    }

    override suspend fun openRead(path: String, offset: Long): InputStream = op(path) {
        val p = StoragePaths.normalize(path)
        val f = file(p)
        if (f.isDirectory) throw StorageException(StorageError.IsADirectory(p))
        val input = FileInputStream(f)
        try {
            if (offset > 0) input.channel.position(offset)
        } catch (e: IOException) {
            input.close(); throw e
        }
        MappedInputStream(input, p)
    }

    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) =
        op(path) {
            val p = StoragePaths.normalize(path)
            if (p == StoragePaths.ROOT) throw StorageException(StorageError.IsADirectory(p))
            val f = file(p)
            val parent = f.parentFile
            if (parent == null || !parent.isDirectory) throw StorageException(StorageError.NotFound(StoragePaths.parent(p)))
            if (f.isDirectory) throw StorageException(StorageError.IsADirectory(p))
            // Plutôt que de remplir le téléphone pour échouer à la fin. Un temporaire réécrit libère sa propre place.
            val reusable = if (append) 0L else f.length()
            if (length > 0 && parent.totalSpace > 0 && length > parent.usableSpace + reusable) {
                throw StorageException(StorageError.NoSpace)
            }
            var written = 0L
            try {
                FileOutputStream(f, append).use { out ->
                    val buf = ByteArray(256 * 1024)
                    var last = 0L
                    while (true) {
                        val n = source.read(buf)
                        if (n < 0) break
                        // Un serveur qui envoie sans fin (ou un fichier qui grandit pendant la copie) ne remplit pas le disque.
                        if (length >= 0 && written + n > length) throw TooLongException()
                        out.write(buf, 0, n)
                        written += n
                        if (written - last >= 256 * 1024) {
                            last = written; onProgress(written)
                        }
                    }
                    out.flush()
                    out.fd.sync()
                }
            } catch (e: IOException) {
                // Ce morceau ne servira pas à une reprise : trop long, il est faux ; disque plein, il prend la place.
                val err = if (e is StorageException) null else errorOf(e, p)
                if (e is TooLongException || err == StorageError.NoSpace) runCatching { f.delete() }
                if (e is TooLongException) {
                    throw StorageException(StorageError.Io("source plus longue que prévu (modifiée pendant la copie ?)"), e)
                }
                throw e
            }
            onProgress(written)
        }

    override suspend fun mkdirs(path: String) = op(path) {
        val p = StoragePaths.normalize(path)
        val f = file(p).toPath()
        try {
            Files.createDirectories(f)
        } catch (e: FileAlreadyExistsException) {
            throw StorageException(StorageError.NotADirectory(p), e)
        }
        Unit
    }

    override suspend fun delete(path: String) = op(path) {
        val p = StoragePaths.normalize(path)
        if (p == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(p))
        try {
            Files.deleteIfExists(file(p).toPath())
        } catch (e: DirectoryNotEmptyException) {
            throw StorageException(StorageError.DirectoryNotEmpty(p), e)
        }
        Unit
    }

    override suspend fun rename(from: String, to: String, replace: Boolean) = op(from) {
        val f = StoragePaths.normalize(from)
        val t = StoragePaths.normalize(to)
        if (f == t) return@op
        if (f == StoragePaths.ROOT || t == StoragePaths.ROOT) throw StorageException(StorageError.AccessDenied(StoragePaths.ROOT))
        val src = file(f).toPath()
        val dst = file(t).toPath()
        val srcAttrs = Files.readAttributes(src, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        val dstParent = dst.parent
        if (dstParent == null || !Files.isDirectory(dstParent)) throw StorageException(StorageError.NotFound(StoragePaths.parent(t)))
        val dstAttrs = attributes(dst, follow = false)
        // Même fichier (changement de casse seulement sur un volume insensible à la casse) : simple renommage.
        val sameFile = dstAttrs != null && Files.isSameFile(src, dst)
        if (dstAttrs != null && !sameFile) {
            if (!replace) throw StorageException(StorageError.AlreadyExists(t))
            // Remplacer un dossier, ou par un dossier : jamais (perte de son contenu).
            if (dstAttrs.isDirectory || srcAttrs.isDirectory) throw StorageException(StorageError.AlreadyExists(t))
        }
        try {
            if (dstAttrs != null && !sameFile) {
                Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } else {
                Files.move(src, dst, StandardCopyOption.ATOMIC_MOVE)
            }
        } catch (e: AtomicMoveNotSupportedException) {
            throw StorageException(StorageError.Unsupported("Renommage atomique"), e)
        }
        // Le renommage lui-même doit survivre à une coupure de courant : le moteur peut supprimer l'original du serveur
        // juste après. Au mieux : tous les systèmes de fichiers ne le permettent pas, et le fichier est déjà en place.
        runCatching { FileChannel.open(dstParent, StandardOpenOption.READ).use { it.force(true) } }
        Unit
    }

    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = op(path) {
        val p = StoragePaths.normalize(path)
        val f = file(p)
        if (!f.exists()) throw StorageException(StorageError.NotFound(p))
        f.setLastModified(modifiedAt.coerceAtLeast(0))
    }

    override suspend fun space(path: String): SpaceInfo? = op(path) {
        var f = file(StoragePaths.normalize(path))
        while (!f.exists() && f != root) f = f.parentFile ?: root
        spaceOf(f)
    }

    override fun close() {}

    // ---------------------------------------------------------------------------------------------------------------

    private fun file(p: String): File = if (p == StoragePaths.ROOT) root else File(root, p.removePrefix("/"))

    private fun attributes(path: Path, follow: Boolean = true): BasicFileAttributes? = try {
        if (follow) Files.readAttributes(path, BasicFileAttributes::class.java)
        else Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    } catch (_: NoSuchFileException) {
        null
    } catch (e: FileSystemException) {
        if (e.reason?.contains("Not a directory") == true) null else throw e
    }

    private fun entry(p: String, a: BasicFileAttributes) = RemoteEntry(
        path = p,
        isDirectory = a.isDirectory,
        size = if (a.isDirectory) 0 else a.size(),
        modifiedAt = a.lastModifiedTime().toMillis(),
    )

    private fun spaceOf(f: File): SpaceInfo? {
        val total = f.totalSpace
        if (total <= 0) return null
        return SpaceInfo(freeBytes = f.usableSpace, totalBytes = total)
    }

    private suspend fun <T> op(path: String, block: () -> T): T = withContext(Dispatchers.IO) {
        if (!hasAllFilesAccess()) throw StorageException(StorageError.AllFilesAccessMissing)
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: StorageException) {
            throw e
        } catch (e: IOException) {
            throw StorageException(errorOf(e, StoragePaths.normalize(path)), e)
        } catch (e: DirectoryIteratorException) {
            // Le dossier s'est ouvert, sa lecture a échoué ensuite : pas une IOException.
            throw StorageException(errorOf(e.cause!!, StoragePaths.normalize(path)), e)
        } catch (e: InvalidPathException) {
            throw StorageException(StorageError.NameNotAllowed(path), e)
        } catch (e: SecurityException) {
            throw StorageException(StorageError.AccessDenied(path), e)
        }
    }

    /** La source a donné plus d'octets qu'annoncé. */
    private class TooLongException : IOException()

    private class MappedInputStream(input: InputStream, private val path: String) : FilterInputStream(input) {
        private fun <T> map(block: () -> T): T = try {
            block()
        } catch (e: IOException) {
            throw StorageException(errorOf(e, path), e)
        }

        override fun read(): Int = map { super.read() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = map { super.read(b, off, len) }
        override fun skip(n: Long): Long = map { super.skip(n) }
    }

    private companion object {
        fun errorOf(e: IOException, path: String): StorageError {
            val m = (e.message.orEmpty() + " " + ((e as? FileSystemException)?.reason ?: "")).lowercase()
            return when {
                "no space" in m || "enospc" in m || "quota" in m -> StorageError.NoSpace
                "name too long" in m || "enametoolong" in m || "invalid argument" in m -> StorageError.NameNotAllowed(path)
                e is NoSuchFileException -> StorageError.NotFound(path)
                e is AccessDeniedException || "permission denied" in m || "eacces" in m || "read-only" in m ->
                    StorageError.AccessDenied(path)
                e is DirectoryNotEmptyException -> StorageError.DirectoryNotEmpty(path)
                e is NotDirectoryException || "not a directory" in m -> StorageError.NotADirectory(path)
                "is a directory" in m -> StorageError.IsADirectory(path)
                e is FileNotFoundException || "no such file" in m -> StorageError.NotFound(path)
                e is FileAlreadyExistsException -> StorageError.AlreadyExists(path)
                "busy" in m || "ebusy" in m -> StorageError.Busy(path)
                else -> StorageError.Io(e.message ?: e.javaClass.simpleName)
            }
        }
    }
}
