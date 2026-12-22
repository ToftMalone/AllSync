package com.allsync.testing

import com.allsync.data.model.Storage
import com.allsync.storage.ConnectionInfo
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.SpaceInfo
import com.allsync.storage.StorageCapabilities
import com.allsync.storage.StorageClient
import com.allsync.storage.StorageClientFactory
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StoragePaths
import com.allsync.storage.StorageSecret
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Un stockage en mémoire qui respecte le contrat de [StorageClient] (tests du moteur et du dépôt). Les fichiers et
 * dossiers vivent dans [files] / [dirs] ; plusieurs clients du même [MemoryStorage] voient les mêmes données.
 *
 * @param capabilities pour simuler un protocole (FTP sans setModified, SMB insensible à la casse…).
 */
class MemoryStorage(
    val capabilities: StorageCapabilities = StorageCapabilities(atomicReplace = true, resumeWrite = true),
    var space: SpaceInfo? = SpaceInfo(freeBytes = 1L shl 40, totalBytes = 1L shl 41),
) {
    class File(val bytes: ByteArray, val modifiedAt: Long)

    val files: MutableMap<String, File> = ConcurrentHashMap()
    val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().apply { add("/") }

    /** Erreur levée par la prochaine opération sur ce chemin (puis oubliée), pour simuler une panne. */
    val failNext = ConcurrentHashMap<String, StorageError>()

    /** Éléments rendus par `list` comme non suivis ou illisibles (chemin → raisons ; plusieurs = entrées de même chemin). */
    val skipped = ConcurrentHashMap<String, List<SkippedEntry>>()

    /** Éléments que `list` montre avec un autre nom (chemin réel → [RemoteEntry.alias]). */
    val aliases = ConcurrentHashMap<String, String>()

    /** Vrai : toute opération lance [StorageError.Unreachable]. */
    @Volatile var offline = false

    /** Horloge des écritures sans date fixée. */
    @Volatile var now: Long = 1_766_000_000_000

    private fun key(path: String) =
        StoragePaths.normalize(path).let { if (capabilities.caseInsensitive) it.lowercase() else it }

    fun write(path: String, content: String, modifiedAt: Long = now) {
        val p = StoragePaths.normalize(path)
        var parent = StoragePaths.parent(p)
        while (parent != "/") { dirs += key(parent); parent = StoragePaths.parent(parent) }
        files[key(p)] = File(content.toByteArray(), modifiedAt)
    }

    fun read(path: String): String? = files[key(path)]?.bytes?.decodeToString()

    fun client(): StorageClient = Client()

    private inner class Client : StorageClient {
        override val capabilities get() = this@MemoryStorage.capabilities

        /** Un vrai système de fichiers refuse un nom de plus de 255 octets. */
        private fun checkCreated(path: String) {
            if (path.split('/').any { it.toByteArray().size > capabilities.maxNameBytes }) {
                throw StorageException(StorageError.NameNotAllowed(path))
            }
        }

        private fun check(path: String) {
            if (offline) throw StorageException(StorageError.Unreachable("hors ligne"))
            failNext.remove(StoragePaths.normalize(path))?.let { throw StorageException(it) }
        }

        override suspend fun testConnection(): ConnectionInfo {
            check("/")
            return ConnectionInfo(space = space)
        }

        override suspend fun stat(path: String): RemoteEntry? {
            check(path)
            val p = StoragePaths.normalize(path)
            files[key(p)]?.let { return RemoteEntry(p, false, it.bytes.size.toLong(), it.modifiedAt) }
            return if (key(p) in dirs) RemoteEntry(p, true) else null
        }

        override suspend fun list(path: String): List<RemoteEntry> {
            check(path)
            val p = StoragePaths.normalize(path)
            if (key(p) in files) throw StorageException(StorageError.NotADirectory(p))
            if (key(p) !in dirs) throw StorageException(StorageError.NotFound(p))
            val k = key(p)
            val prefix = if (k == "/") "/" else "$k/"
            val childDirs = dirs.filter { it != k && it.startsWith(prefix) && '/' !in it.removePrefix(prefix) }
                .map { RemoteEntry(StoragePaths.join(p, it.removePrefix(prefix)), true) }
            val childFiles = files.filter { (fk, _) -> fk.startsWith(prefix) && '/' !in fk.removePrefix(prefix) }
                .map { (fk, f) -> RemoteEntry(StoragePaths.join(p, fk.removePrefix(prefix)), false, f.bytes.size.toLong(), f.modifiedAt) }
            val childSkipped = skipped.filterKeys { StoragePaths.parent(it) == p }
                .flatMap { (path, why) -> why.map { RemoteEntry(path, false, skipped = it) } }
            return (childDirs + childFiles).map { e -> aliases[e.path]?.let { e.copy(alias = it) } ?: e } + childSkipped
        }

        override suspend fun openRead(path: String, offset: Long): InputStream {
            check(path)
            val f = files[key(path)] ?: throw StorageException(StorageError.NotFound(path))
            return ByteArrayInputStream(f.bytes, offset.toInt(), (f.bytes.size - offset).toInt())
        }

        override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) {
            check(path)
            checkCreated(path)
            val p = StoragePaths.normalize(path)
            if (key(StoragePaths.parent(p)) !in dirs) throw StorageException(StorageError.NotFound(StoragePaths.parent(p)))
            if (key(p) in dirs) throw StorageException(StorageError.IsADirectory(p))
            val data = source.readBytes()
            val before = if (append) files[key(p)]?.bytes ?: ByteArray(0) else ByteArray(0)
            space?.let { if (it.freeBytes < data.size) throw StorageException(StorageError.NoSpace) }
            files[key(p)] = File(before + data, now)
            onProgress(data.size.toLong())
        }

        override suspend fun mkdirs(path: String) {
            check(path)
            checkCreated(path)
            var p = StoragePaths.normalize(path)
            while (p != "/") {
                if (key(p) in files) throw StorageException(StorageError.NotADirectory(p))
                dirs += key(p)
                p = StoragePaths.parent(p)
            }
        }

        override suspend fun delete(path: String) {
            check(path)
            val k = key(path)
            if (files.remove(k) != null) return
            if (k in dirs) {
                val prefix = "$k/"
                if (files.keys.any { it.startsWith(prefix) } || skipped.keys.any { key(it).startsWith(prefix) } || dirs.any { it.startsWith(prefix) }) {
                    throw StorageException(StorageError.DirectoryNotEmpty(path))
                }
                dirs -= k
            }
        }

        override suspend fun rename(from: String, to: String, replace: Boolean) {
            check(from)
            checkCreated(to)
            val fk = key(from)
            val tk = key(to)
            val exists = tk in files || tk in dirs
            if (exists && fk != tk) {
                if (!replace) throw StorageException(StorageError.AlreadyExists(to))
                if (!capabilities.atomicReplace) throw StorageException(StorageError.Unsupported("replace"))
            }
            if (key(StoragePaths.parent(to)) !in dirs) throw StorageException(StorageError.NotFound(StoragePaths.parent(to)))
            val f = files.remove(fk)
            if (f != null) {
                files[tk] = f
                return
            }
            if (fk !in dirs) throw StorageException(StorageError.NotFound(from))
            val prefix = "$fk/"
            dirs.filter { it == fk || it.startsWith(prefix) }.forEach { d -> dirs -= d; dirs += tk + d.removePrefix(fk) }
            files.keys.filter { it.startsWith(prefix) }.forEach { k -> files[tk + k.removePrefix(fk)] = files.remove(k)!! }
        }

        override suspend fun setModified(path: String, modifiedAt: Long): Boolean {
            check(path)
            if (!capabilities.setModified) return false
            val f = files[key(path)] ?: throw StorageException(StorageError.NotFound(path))
            files[key(path)] = File(f.bytes, modifiedAt)
            return true
        }

        override suspend fun space(path: String): SpaceInfo? {
            check(path)
            return space
        }

        override fun close() {}
    }
}

/** Fabrique de test : un [MemoryStorage] par id de stockage. */
class MemoryStorageClientFactory(val storages: Map<Long, MemoryStorage>) : StorageClientFactory {
    override suspend fun create(storage: Storage, secret: StorageSecret?): StorageClient =
        (storages[storage.id] ?: throw StorageException(StorageError.Unreachable("stockage ${storage.id} inconnu"))).client()
}
