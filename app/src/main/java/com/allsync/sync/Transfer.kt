package com.allsync.sync

import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.FilterInputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow

/** SHA-256 en flux (tampon 256 Kio, docs/spec/etape2.md §5.11). */
internal object Sha256 {
    const val BUFFER = 256 * 1024

    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }

    /** Empreinte du fichier [path] lu en entier. */
    suspend fun of(client: StorageClient, path: String, job: Job? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val stream = client.openRead(path)
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            stream.use { input ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    if (job != null && !job.isActive) throw CancellationException("arrêt")
                    val n = try {
                        input.read(buf)
                    } catch (e: StorageException) {
                        throw e
                    } catch (e: java.io.IOException) {
                        throw StorageException(StorageError.Io(e.message), e)
                    }
                    if (n < 0) break
                    digest.update(buf, 0, n)
                }
            }
        }
        return hex(digest.digest())
    }
}

/**
 * Le flux lu à la source pendant une copie : compte les octets, calcule l'empreinte si demandé, et respecte la pause et
 * l'arrêt tous les 1 Mio (docs/spec/etape2.md §5.1, étape 7). La lecture étant bloquante (dans `upload`), une courte
 * pause attend ici sur le fil d'entrée/sortie ; au-delà de [maxPauseMs], le serveur finirait par couper le transfert
 * laissé ouvert : on l'arrête nous-mêmes ([pausedTooLong]).
 */
internal class TransferInputStream(
    input: InputStream,
    private val digest: MessageDigest?,
    private val job: Job?,
    private val paused: StateFlow<Boolean>?,
    private val maxPauseMs: Long,
    /** Une autre copie a échoué pour toute la synchro : celle-ci s'arrête aussi. */
    private val stop: () -> Boolean = { false },
    private val onBytes: (Long) -> Unit,
) : FilterInputStream(input) {
    var count: Long = 0
        private set
    private var sinceCheck = 0L

    /** La pause dure trop pour garder un transfert ouvert : la lecture a échoué exprès, la copie reprendra après. */
    @Volatile
    var pausedTooLong = false
        private set

    /** Lecture arrêtée exprès parce que [stop] le demandait. */
    @Volatile
    var stopped = false
        private set

    private fun check() {
        if (job != null && !job.isActive) throw CancellationException("arrêt")
        checkStop()
        if (paused != null) {
            val since = System.nanoTime()
            while (paused.value) {
                if (System.nanoTime() - since >= maxPauseMs * 1_000_000) pausedTooLong = true
                if (pausedTooLong) throw StorageException(StorageError.Io("pause"))
                if (job != null && !job.isActive) throw CancellationException("arrêt")
                checkStop()
                Thread.sleep(100)
            }
        }
    }

    private fun checkStop() {
        if (stop()) stopped = true
        if (stopped) throw StorageException(StorageError.Io("arrêt"))
    }

    private fun advance(n: Int) {
        if (n <= 0) return
        count += n
        sinceCheck += n
        onBytes(count)
        if (sinceCheck >= CHECK_EVERY) {
            sinceCheck = 0
            check()
        }
    }

    private fun refuseAfterCut() {
        if (pausedTooLong) throw StorageException(StorageError.Io("pause"))
        if (stopped) throw StorageException(StorageError.Io("arrêt"))
    }

    override fun read(): Int {
        refuseAfterCut()
        val b = super.read()
        if (b >= 0) {
            digest?.update(b.toByte())
            advance(1)
        }
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        refuseAfterCut()
        if (count == 0L) check()
        val n = super.read(b, off, len)
        if (n > 0) {
            digest?.update(b, off, n)
            advance(n)
        }
        return n
    }

    override fun skip(n: Long): Long = throw UnsupportedOperationException("skip")

    override fun markSupported(): Boolean = false

    companion object {
        const val CHECK_EVERY = 1L shl 20
    }
}
