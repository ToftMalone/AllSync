package com.allsync.storage.smb

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.random.Random

class SmbPipelineTest {

    /** Fichier distant en mémoire ; les écritures sont copiées à l'envoi (comme smbj) et appliquées à l'envoi. */
    private class FakeFile(initial: ByteArray = ByteArray(0)) : SmbPipeline.AsyncFile {
        var content = initial.copyOf()
        var inFlight = 0
        var maxInFlight = 0
        var sent = 0
        val readOffsets = mutableListOf<Long>()
        var setLengthTo: Long? = null
        var credits = true
        /** Décalage d'écriture qui échoue (rien n'est écrit). */
        var failWriteAt: Long? = null
        /** Écriture raccourcie à ce nombre d'octets, pour ce décalage. */
        var shortWriteAt: Pair<Long, Int>? = null
        /** Lecture qui renvoie ce nombre d'octets au plus, pour ce décalage. */
        var shortReadAt: Pair<Long, Int>? = null
        var failReadAt: Long? = null
        /** Envois de lecture refusés aussitôt (exception non traduite, comme smbj), à partir de ce décalage. */
        var failSendReadFrom: Long? = null
        var failSendReadCount = 0

        private fun apply(buf: ByteArray, off: Int, length: Int, at: Long) {
            val end = (at + length).toInt()
            if (end > content.size) content = content.copyOf(end)
            System.arraycopy(buf, off, content, at.toInt(), length)
        }

        override fun sendWrite(buf: ByteArray, off: Int, length: Int, fileOffset: Long): SmbPipeline.Pending<Int> {
            sent++
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            val fail = fileOffset == failWriteAt
            val n = shortWriteAt?.takeIf { it.first == fileOffset }?.second ?: length
            if (!fail) apply(buf, off, n, fileOffset)
            return SmbPipeline.Pending {
                inFlight--
                if (fail) throw IOException("disque plein")
                n
            }
        }

        override fun writeSync(buf: ByteArray, off: Int, length: Int, fileOffset: Long): Int {
            apply(buf, off, length, fileOffset)
            return length
        }

        override fun sendRead(fileOffset: Long, length: Int): SmbPipeline.Pending<ByteArray?> {
            val from = failSendReadFrom
            if (from != null && fileOffset >= from && failSendReadCount > 0) {
                failSendReadCount--
                throw RuntimeException("déjà fermé")
            }
            readOffsets += fileOffset
            inFlight++
            maxInFlight = maxOf(maxInFlight, inFlight)
            val fail = fileOffset == failReadAt
            return SmbPipeline.Pending {
                inFlight--
                if (fail) {
                    failReadAt = null
                    throw IOException("coupure")
                }
                if (fileOffset >= content.size) return@Pending null
                var n = minOf(length.toLong(), content.size - fileOffset).toInt()
                shortReadAt?.takeIf { it.first == fileOffset }?.let { n = minOf(n, it.second) }
                content.copyOfRange(fileOffset.toInt(), fileOffset.toInt() + n)
            }
        }

        override fun canSend(bytes: Int) = credits

        override fun setLength(length: Long) {
            setLengthTo = length
            content = content.copyOf(length.toInt())
        }
    }

    private val data = Random(7).nextBytes(10_007)

    private fun write(f: FakeFile, src: InputStream = ByteArrayInputStream(data), start: Long = 0, length: Long = data.size.toLong(), progress: MutableList<Long> = mutableListOf()) =
        SmbPipeline.write(f, src, start, length, chunk = 1000, onProgress = { progress += it })

    @Test
    fun `ecrit tout dans l'ordre avec au plus 4 ecritures en vol`() {
        val f = FakeFile()
        val progress = mutableListOf<Long>()
        assertEquals(data.size.toLong(), write(f, progress = progress))
        assertArrayEquals(data, f.content)
        assertEquals(SmbPipeline.DEPTH, f.maxInFlight)
        assertEquals(0, f.inFlight)
        assertEquals(data.size.toLong(), progress.last())
        assertEquals(progress.sorted(), progress)
    }

    @Test
    fun `taille inconnue ou fausse - tout est ecrit quand meme`() {
        for (length in listOf(-1L, 10L, 50_000L)) {
            val f = FakeFile()
            assertEquals(data.size.toLong(), write(f, length = length))
            assertArrayEquals(data, f.content)
        }
    }

    @Test
    fun `reprise en ajout a partir du decalage`() {
        val f = FakeFile(data.copyOf(3000))
        val rest = data.copyOfRange(3000, data.size)
        assertEquals(rest.size.toLong(), write(f, ByteArrayInputStream(rest), start = 3000, length = rest.size.toLong()))
        assertArrayEquals(data, f.content)
    }

    @Test
    fun `fichier vide - progression 0`() {
        val f = FakeFile()
        val progress = mutableListOf<Long>()
        assertEquals(0L, write(f, ByteArrayInputStream(ByteArray(0)), length = 0, progress = progress))
        assertEquals(listOf(0L), progress)
        assertEquals(0, f.sent)
    }

    @Test
    fun `petit fichier - un seul tampon a sa taille`() {
        assertEquals(21, SmbPipeline.bufferSize(1000, 20, 0))
        assertEquals(1000, SmbPipeline.bufferSize(1000, 5000, 0))
        assertEquals(1000, SmbPipeline.bufferSize(1000, -1, 0))
        assertEquals(1000, SmbPipeline.bufferSize(1000, 20, 20))
        val f = FakeFile()
        val small = data.copyOf(20)
        write(f, ByteArrayInputStream(small), length = 20)
        assertArrayEquals(small, f.content)
        assertEquals(1, f.sent)
    }

    @Test
    fun `sans credits - une ecriture a la fois`() {
        val f = FakeFile().apply { credits = false }
        write(f)
        assertArrayEquals(data, f.content)
        assertEquals(1, f.maxInFlight)
    }

    @Test
    fun `ecriture raccourcie - le reste est ecrit aussitot`() {
        val f = FakeFile().apply { shortWriteAt = 2000L to 300 }
        assertEquals(data.size.toLong(), write(f))
        assertArrayEquals(data, f.content)
    }

    @Test
    fun `echec d'une ecriture - tout est attendu, puis retour au prefixe sans trou`() {
        val f = FakeFile().apply { failWriteAt = 3000 }
        try {
            write(f)
            fail("erreur attendue")
        } catch (e: IOException) {
            assertEquals("disque plein", e.message)
        }
        assertEquals(0, f.inFlight)
        assertEquals(3000L, f.setLengthTo)
        assertArrayEquals(data.copyOf(3000), f.content)
    }

    @Test
    fun `arret pendant la lecture de la source - les ecritures en vol sont attendues, fichier d'un seul tenant`() {
        val f = FakeFile()
        val src = object : InputStream() {
            var given = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (given >= 5000) throw kotlinx.coroutines.CancellationException("arrêt")
                val n = minOf(len, 5000 - given)
                System.arraycopy(data, given, b, off, n)
                given += n
                return n
            }
        }
        try {
            write(f, src)
            fail("arrêt attendu")
        } catch (e: kotlinx.coroutines.CancellationException) {
            // attendu
        }
        assertEquals(0, f.inFlight)
        assertEquals(null, f.setLengthTo)
        assertArrayEquals(data.copyOf(5000), f.content)
    }

    // ------------------------------------------------------------------ lecture

    private fun stream(f: FakeFile, start: Long = 0, onClose: () -> Unit = {}) = SmbPipeline.ReadAheadStream(
        f, start, chunk = 1000, onClose = onClose,
        mapError = { StorageException(StorageError.Unreachable(it.message), it) },
    )

    private fun InputStream.readAllWith(buf: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val b = ByteArray(buf)
        while (true) {
            val n = read(b)
            if (n < 0) break
            out.write(b, 0, n)
        }
        return out.toByteArray()
    }

    @Test
    fun `lecture d'avance - tout dans l'ordre, depuis un decalage`() {
        val f = FakeFile(data)
        assertArrayEquals(data, stream(f).readAllWith(333))
        assertTrue(f.maxInFlight <= SmbPipeline.DEPTH + 1)
        assertTrue(f.maxInFlight > 1)
        assertArrayEquals(data.copyOfRange(4321, data.size), stream(f, 4321).readAllWith(4096))
        val one = stream(FakeFile(data))
        assertEquals(data[0].toInt() and 0xFF, one.read())
    }

    @Test
    fun `petit fichier - deux requetes, comme avant`() {
        val f = FakeFile(data.copyOf(20))
        assertArrayEquals(data.copyOf(20), stream(f).readAllWith(256))
        assertEquals(listOf(0L, 20L), f.readOffsets)
    }

    @Test
    fun `bloc court au milieu - la suite repart du bon decalage`() {
        val f = FakeFile(data).apply { shortReadAt = 2000L to 10 }
        assertArrayEquals(data, stream(f).readAllWith(700))
    }

    @Test
    fun `erreur traduite, et une nouvelle lecture reprend au meme endroit`() {
        val f = FakeFile(data).apply { failReadAt = 3000 }
        val s = stream(f)
        val out = ByteArrayOutputStream()
        val b = ByteArray(500)
        var failed = false
        while (true) {
            val n = try {
                s.read(b)
            } catch (e: StorageException) {
                assertTrue(e.error is StorageError.Unreachable)
                failed = true
                continue
            }
            if (n < 0) break
            out.write(b, 0, n)
        }
        assertTrue(failed)
        assertArrayEquals(data, out.toByteArray())
    }

    private fun readAllRetrying(s: InputStream): Pair<ByteArray, Int> {
        val out = ByteArrayOutputStream()
        val b = ByteArray(500)
        var failures = 0
        while (true) {
            val n = try {
                s.read(b)
            } catch (e: StorageException) {
                assertTrue(e.error is StorageError.Unreachable)
                failures++
                if (failures > 10) throw e
                continue
            }
            if (n < 0) break
            out.write(b, 0, n)
        }
        return out.toByteArray() to failures
    }

    @Test
    fun `envoi refuse des la premiere lecture - erreur traduite, reprise au meme endroit`() {
        val f = FakeFile(data).apply {
            failSendReadFrom = 0
            failSendReadCount = 1
        }
        val (out, failures) = readAllRetrying(stream(f))
        assertEquals(1, failures)
        assertArrayEquals(data, out)
    }

    @Test
    fun `envoi d'avance refuse - le bloc recu est servi, l'erreur persistante remonte traduite`() {
        val f = FakeFile(data).apply {
            failSendReadFrom = 3000
            failSendReadCount = Int.MAX_VALUE
        }
        val s = stream(f)
        val out = ByteArrayOutputStream()
        val b = ByteArray(500)
        try {
            while (true) {
                val n = s.read(b)
                if (n < 0) fail("erreur attendue")
                out.write(b, 0, n)
            }
        } catch (e: StorageException) {
            assertTrue(e.error is StorageError.Unreachable)
        }
        assertArrayEquals(data.copyOf(3000), out.toByteArray())
        assertEquals(0, f.inFlight)
    }

    @Test
    fun `envoi d'avance refuse une fois - lecture complete sans erreur visible ni trou`() {
        // 5000 : refusé alors que 2000 à 4000 sont déjà en vol, qui doivent être servis sans trou ni doublon.
        for (from in listOf(1000L, 3000L, 5000L, 9000L)) {
            val f = FakeFile(data).apply {
                failSendReadFrom = from
                failSendReadCount = 1
            }
            val (out, failures) = readAllRetrying(stream(f))
            assertEquals(0, failures)
            assertArrayEquals("refus à $from", data, out)
        }
    }

    @Test
    fun `fermeture - lectures abandonnees, fichier ferme une fois, lecture refusee ensuite`() {
        var closes = 0
        val s = stream(FakeFile(data)) { closes++ }
        s.read(ByteArray(1500))
        s.close()
        s.close()
        assertEquals(1, closes)
        try {
            s.read(ByteArray(10))
            fail("refus attendu")
        } catch (e: StorageException) {
            assertTrue(e.error is StorageError.Io)
        }
    }
}
