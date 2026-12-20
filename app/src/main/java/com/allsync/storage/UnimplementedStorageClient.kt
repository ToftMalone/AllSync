package com.allsync.storage

import java.io.InputStream

/**
 * Base provisoire des clients pas encore écrits (étape 2, lots A et B) : tout lance [StorageError.Unsupported].
 * Chaque lot remplace l'héritage de sa classe par une vraie implémentation de [StorageClient], puis ce fichier est
 * supprimé quand plus personne ne l'utilise.
 */
abstract class UnimplementedStorageClient(private val protocol: String) : StorageClient {
    override val capabilities = StorageCapabilities()

    private fun todo(): Nothing = throw StorageException(StorageError.Unsupported("$protocol : pas encore disponible"))

    override suspend fun testConnection(): ConnectionInfo = todo()
    override suspend fun stat(path: String): RemoteEntry? = todo()
    override suspend fun list(path: String): List<RemoteEntry> = todo()
    override suspend fun openRead(path: String, offset: Long): InputStream = todo()
    override suspend fun upload(path: String, source: InputStream, length: Long, append: Boolean, onProgress: (Long) -> Unit) = todo()
    override suspend fun mkdirs(path: String) = todo()
    override suspend fun delete(path: String) = todo()
    override suspend fun rename(from: String, to: String, replace: Boolean) = todo()
    override suspend fun setModified(path: String, modifiedAt: Long): Boolean = todo()
    override suspend fun space(path: String): SpaceInfo? = todo()
    override fun close() {}
}
