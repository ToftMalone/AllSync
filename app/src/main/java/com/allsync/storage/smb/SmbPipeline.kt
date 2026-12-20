package com.allsync.storage.smb

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.InputStream

/**
 * Lectures et écritures SMB avec plusieurs requêtes en vol (docs/spec/etape2.md §4.4) : au lieu d'attendre la réponse à
 * chaque bloc avant d'envoyer le suivant, on garde jusqu'à [SmbPipeline.DEPTH] requêtes en route, ce qui occupe le
 * réseau pendant l'aller-retour, le chiffrement et l'accès disque du serveur.
 */
internal object SmbPipeline {
    /** Requêtes en vol au plus, par fichier. */
    const val DEPTH = 4

    /** Rythme minimal de la progression de `upload` (contrat de StorageClient.upload). */
    const val PROGRESS_STEP = 256L * 1024

    /** Une requête envoyée ; [await] attend sa réponse (et lance l'erreur SMB ou réseau). */
    fun interface Pending<T> {
        fun await(): T
    }

    /** Un fichier ouvert, vu par le pipeline. */
    interface AsyncFile {
        /** Envoie l'écriture de [length] octets de [buf] à [fileOffset] ; [buf] est copié avant le retour. */
        fun sendWrite(buf: ByteArray, off: Int, length: Int, fileOffset: Long): Pending<Int>

        /** Écrit et attend (repli d'une écriture raccourcie) ; renvoie les octets écrits. */
        fun writeSync(buf: ByteArray, off: Int, length: Int, fileOffset: Long): Int

        /** Envoie la lecture de [length] octets à [fileOffset] ; null = fin du fichier. */
        fun sendRead(fileOffset: Long, length: Int): Pending<ByteArray?>

        /** Assez de crédits SMB pour envoyer une requête de [bytes] octets sans attendre ni la raccourcir. */
        fun canSend(bytes: Int): Boolean

        /** Fixe la taille du fichier (retour au préfixe écrit après un échec). */
        fun setLength(length: Long)
    }

    /**
     * Écrit [source] (lu jusqu'à la fin, non fermé) dans [file] à partir de [start] par blocs de [chunk] octets, avec
     * jusqu'à [depth] écritures en vol. Renvoie le nombre d'octets écrits.
     *
     * Sûreté : en cas d'erreur, d'arrêt ou de pause (levés par [source]), toutes les écritures en vol sont attendues
     * avant de rendre la main, pour que le fichier ne soit jamais fermé pendant qu'une écriture arrive. Si une écriture a
     * échoué alors que d'autres, plus loin, ont pu réussir, le fichier est ramené au préfixe écrit sans trou : la reprise
     * repart de la taille du temporaire.
     */
    fun write(
        file: AsyncFile,
        source: InputStream,
        start: Long,
        length: Long,
        chunk: Int,
        onProgress: (Long) -> Unit,
        depth: Int = DEPTH,
    ): Long {
        require(chunk > 0 && depth > 0)
        val inflight = ArrayDeque<InFlight>()
        val free = ArrayList<ByteArray>()
        var next = start // décalage du prochain envoi
        var written = 0L // octets écrits et confirmés, d'un seul tenant depuis start
        var reported = 0L
        var broken = false

        fun finish(p: InFlight) {
            try {
                var done = p.result.await()
                if (done <= 0) throw StorageException(StorageError.Io("SMB : écriture nulle"))
                // Écriture raccourcie par le serveur ou faute de crédits : le reste, aussitôt et au même endroit.
                while (done < p.length) {
                    val w = file.writeSync(p.buf, done, p.length - done, p.offset + done)
                    if (w <= 0) throw StorageException(StorageError.Io("SMB : écriture nulle"))
                    done += w
                }
            } catch (e: Throwable) {
                broken = true
                throw e
            }
            written += p.length
            free += p.buf
            if (written - reported >= PROGRESS_STEP) {
                reported = written
                onProgress(written)
            }
        }

        try {
            while (true) {
                val want = bufferSize(chunk, length, next - start)
                val buf = free.indexOfFirst { it.size >= want }.let { if (it >= 0) free.removeAt(it) else ByteArray(want) }
                val n = readFully(source, buf)
                if (n > 0) {
                    while (inflight.isNotEmpty() && (inflight.size >= depth || !file.canSend(n))) {
                        finish(inflight.removeFirst())
                    }
                    inflight.addLast(InFlight(next, buf, n, file.sendWrite(buf, 0, n, next)))
                    next += n
                } else {
                    free += buf
                }
                if (n < buf.size) break // fin de la source
            }
            while (inflight.isNotEmpty()) finish(inflight.removeFirst())
        } catch (e: Throwable) {
            while (inflight.isNotEmpty()) {
                val p = inflight.removeFirst()
                if (broken) {
                    runCatching { p.result.await() }
                } else {
                    runCatching { finish(p) }
                }
            }
            if (broken) runCatching { file.setLength(start + written) }
            throw e
        }
        if (written != reported || written == 0L) onProgress(written)
        return written
    }

    /**
     * Taille d'un tampon d'envoi : un bloc entier, sauf pour un petit fichier de taille connue (un octet de plus que le
     * reste attendu, pour voir la fin de la source sans second tampon).
     */
    internal fun bufferSize(chunk: Int, length: Long, sent: Long): Int {
        if (length < 0) return chunk
        val rest = length - sent
        if (rest <= 0) return chunk
        return if (rest >= chunk) chunk else (rest + 1).toInt().coerceAtMost(chunk)
    }

    /** Remplit [buf] autant que la source le permet ; renvoie le nombre d'octets lus (moins que la taille = fin). */
    private fun readFully(source: InputStream, buf: ByteArray): Int {
        var filled = 0
        while (filled < buf.size) {
            val n = source.read(buf, filled, buf.size - filled)
            if (n < 0) break
            filled += n
        }
        return filled
    }

    private class InFlight(val offset: Long, val buf: ByteArray, val length: Int, val result: Pending<Int>)

    /**
     * Lecture à partir de [start] par blocs de [chunk] octets, avec jusqu'à [depth] lectures envoyées d'avance une fois
     * qu'un premier bloc entier est revenu (un petit fichier ne coûte pas plus de requêtes qu'avant). Les blocs sont
     * servis dans l'ordre ; un bloc court (fin du fichier ou crédits) fait oublier les lectures envoyées au-delà, qui
     * visaient de mauvais décalages. La fermeture abandonne les lectures en vol et appelle [onClose].
     */
    class ReadAheadStream(
        private val file: AsyncFile,
        start: Long,
        private val chunk: Int,
        private val onClose: () -> Unit,
        private val mapError: (Exception) -> StorageException,
        private val depth: Int = DEPTH,
    ) : InputStream() {
        private val pending = ArrayDeque<Pair<Long, Pending<ByteArray?>>>()
        private var nextOffset = start
        private var data = EMPTY
        private var pos = 0
        private var ahead = 1
        private var eof = false
        private var closed = false

        /**
         * Envoie la lecture suivante. L'envoi peut échouer aussitôt (partage ou connexion fermés, coupure à l'écriture
         * sur le socket) : rien n'est alors ajouté et l'erreur est traduite comme celle d'une réponse.
         */
        private fun send() {
            val p = try {
                file.sendRead(nextOffset, chunk)
            } catch (e: Exception) {
                ahead = 1
                throw if (e is StorageException) e else mapError(e)
            }
            pending.addLast(nextOffset to p)
            nextOffset += chunk
        }

        private fun fill(): Boolean {
            if (eof) return false
            if (closed) throw StorageException(StorageError.Io("flux SMB fermé"))
            if (pending.isEmpty()) send()
            val (offset, p) = pending.removeFirst()
            val bytes = try {
                p.await()
            } catch (e: Exception) {
                // La suite envoyée d'avance est abandonnée ; une nouvelle lecture repartira de ce bloc.
                pending.clear()
                nextOffset = offset
                ahead = 1
                throw if (e is StorageException) e else mapError(e)
            }
            if (bytes == null || bytes.isEmpty()) {
                eof = true
                pending.clear()
                return false
            }
            data = bytes
            pos = 0
            if (bytes.size < chunk) {
                pending.clear()
                nextOffset = offset + bytes.size
                ahead = 1
            } else {
                ahead = depth
            }
            // Un envoi d'avance qui échoue n'empêche pas de servir le bloc déjà reçu ni d'attendre les lectures déjà en
            // vol : la lecture qui en aura besoin renverra la requête et remontera l'erreur, traduite, si elle persiste.
            try {
                while (pending.size < ahead && file.canSend(chunk)) send()
            } catch (_: StorageException) {
            }
            return true
        }

        override fun read(): Int {
            if (pos >= data.size && !fill()) return -1
            return data[pos++].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos >= data.size && !fill()) return -1
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }

        override fun available(): Int = data.size - pos

        override fun close() {
            if (closed) return
            closed = true
            pending.clear()
            data = EMPTY
            runCatching { onClose() }
        }

        private companion object {
            val EMPTY = ByteArray(0)
        }
    }
}
