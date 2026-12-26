package com.allsync.storage.crypt

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.InputStream
import java.security.SecureRandom
import org.bouncycastle.crypto.engines.XSalsa20Engine
import org.bouncycastle.crypto.macs.Poly1305
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV

/**
 * Le format des fichiers de `rclone crypt` : en-tête de 32 octets (`RCLONE\0\0` et 24 octets tirés au hasard pour chaque
 * envoi), puis des blocs de 64 Kio de clair au plus, chacun chiffré et authentifié (NaCl secretbox : 16 octets de
 * Poly1305 puis le texte sous XSalsa20). Le nonce du bloc n est celui de l'en-tête plus n.
 */
internal object CryptFormat {
    val MAGIC = byteArrayOf('R'.code.toByte(), 'C'.code.toByte(), 'L'.code.toByte(), 'O'.code.toByte(), 'N'.code.toByte(), 'E'.code.toByte(), 0, 0)
    const val NONCE = 24
    const val HEADER = 32
    const val TAG = 16
    const val BLOCK = 64 * 1024
    const val SEALED_BLOCK = BLOCK + TAG

    /** La taille chiffrée de [clear] octets. */
    fun encryptedSize(clear: Long): Long = HEADER + clear + (clear + BLOCK - 1) / BLOCK * TAG

    /**
     * La taille en clair d'un fichier chiffré de [encrypted] octets. Une taille impossible (envoi coupé, fichier abîmé)
     * donne ce qui pourrait s'en lire : le fichier existe, il est seulement différent ; sa lecture, elle, échouera.
     */
    fun clearSize(encrypted: Long): Long {
        val body = encrypted - HEADER
        if (body <= 0) return 0
        return body / SEALED_BLOCK * BLOCK + (body % SEALED_BLOCK - TAG).coerceAtLeast(0)
    }

    /** [nonce] + [n], petit-boutiste sur 24 octets, comme rclone. */
    fun addTo(nonce: ByteArray, n: Long) {
        var carry = 0L
        for (i in 0 until NONCE) {
            val add = if (i < 8) n ushr (8 * i) and 0xFF else 0
            if (i >= 8 && carry == 0L) return
            val sum = (nonce[i].toLong() and 0xFF) + add + carry
            nonce[i] = sum.toByte()
            carry = sum ushr 8
        }
    }
}

/** NaCl secretbox (XSalsa20-Poly1305), sans allocation par bloc. Un par flux : pas partageable entre deux fils. */
internal class SecretBox(key: ByteArray) {
    private val key = KeyParameter(key)
    private val salsa = XSalsa20Engine()
    private val mac = Poly1305()
    private val macKey = ByteArray(32)
    private val tag = ByteArray(CryptFormat.TAG)

    private fun start(nonce: ByteArray) {
        salsa.init(true, ParametersWithIV(key, nonce))
        macKey.fill(0)
        salsa.processBytes(macKey, 0, macKey.size, macKey, 0)
        mac.init(KeyParameter(macKey))
    }

    /** Écrit dans [out] à [outOff] l'étiquette puis les [len] octets de [input] chiffrés. */
    fun seal(nonce: ByteArray, input: ByteArray, len: Int, out: ByteArray, outOff: Int) {
        start(nonce)
        val body = outOff + CryptFormat.TAG
        salsa.processBytes(input, 0, len, out, body)
        mac.update(out, body, len)
        mac.doFinal(out, outOff)
    }

    /** Vérifie puis déchiffre les [len] premiers octets de [sealed] dans [out] ; faux (rien d'écrit) si l'étiquette est fausse. */
    fun open(nonce: ByteArray, sealed: ByteArray, len: Int, out: ByteArray): Boolean {
        start(nonce)
        val body = len - CryptFormat.TAG
        mac.update(sealed, CryptFormat.TAG, body)
        mac.doFinal(tag, 0)
        // Comparaison en temps constant.
        var diff = 0
        for (i in tag.indices) diff = diff or (tag[i].toInt() xor sealed[i].toInt())
        if (diff != 0) return false
        salsa.processBytes(sealed, CryptFormat.TAG, body, out, 0)
        return true
    }
}

/**
 * [source] chiffré au fil de la lecture (un bloc en mémoire). [source] n'est pas fermé.
 *
 * @param nonce tiré au hasard à chaque envoi, même du même fichier : il ne doit jamais servir deux fois (les tests seuls
 *   en donnent un, pour refaire un fichier écrit par rclone).
 */
internal class EncryptingInputStream(
    private val source: InputStream,
    keys: CryptKeys,
    private val nonce: ByteArray = newNonce(),
) : InputStream() {
    private val box = SecretBox(keys.data)
    private val clear = ByteArray(CryptFormat.BLOCK)
    private val sealed = ByteArray(CryptFormat.SEALED_BLOCK)
    private var pos = 0
    private var end = CryptFormat.HEADER
    private var finished = false

    init {
        CryptFormat.MAGIC.copyInto(sealed)
        nonce.copyInto(sealed, CryptFormat.MAGIC.size)
    }

    private fun fill(): Boolean {
        if (finished) return false
        val n = source.readUpTo(clear, clear.size)
        if (n < clear.size) finished = true
        if (n == 0) return false
        box.seal(nonce, clear, n, sealed, 0)
        CryptFormat.addTo(nonce, 1)
        pos = 0
        end = n + CryptFormat.TAG
        return true
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos == end && !fill()) return -1
        val n = minOf(len, end - pos)
        System.arraycopy(sealed, pos, b, off, n)
        pos += n
        return n
    }

    override fun read(): Int {
        if (pos == end && !fill()) return -1
        return sealed[pos++].toInt() and 0xFF
    }

    private companion object {
        val RANDOM = SecureRandom()

        fun newNonce() = ByteArray(CryptFormat.NONCE).also { RANDOM.nextBytes(it) }
    }
}

/**
 * Le clair de [source], placé au début d'un bloc dont [nonce] est le nonce. Rien ne sort d'un bloc sans que son étiquette
 * ait été vérifiée ; un bloc faux ou coupé lance [StorageError.Undecryptable], et le flux ne donne plus rien ensuite.
 *
 * @param skip octets du premier bloc à sauter (lecture à partir d'un décalage).
 */
internal class DecryptingInputStream(
    private val source: InputStream,
    keys: CryptKeys,
    private val nonce: ByteArray,
    private var skip: Int,
    private val path: String,
) : InputStream() {
    private val box = SecretBox(keys.data)
    private val sealed = ByteArray(CryptFormat.SEALED_BLOCK)
    private val clear = ByteArray(CryptFormat.BLOCK)
    private var pos = 0
    private var end = 0
    private var finished = false
    private var failure: StorageException? = null

    private fun fill(): Boolean {
        failure?.let { throw it }
        while (pos == end) {
            if (finished) return false
            val n = source.readUpTo(sealed, sealed.size)
            if (n < sealed.size) finished = true
            if (n == 0) return false
            if (n <= CryptFormat.TAG || !box.open(nonce, sealed, n, clear)) {
                throw StorageException(StorageError.Undecryptable(path, cut = finished)).also { failure = it }
            }
            CryptFormat.addTo(nonce, 1)
            end = n - CryptFormat.TAG
            pos = minOf(skip, end)
            skip = 0
        }
        return true
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (!fill()) return -1
        val n = minOf(len, end - pos)
        System.arraycopy(clear, pos, b, off, n)
        pos += n
        return n
    }

    override fun read(): Int = if (fill()) clear[pos++].toInt() and 0xFF else -1

    override fun close() = source.close()
}

/** Lit jusqu'à [len] octets, moins seulement si le flux finit. */
internal fun InputStream.readUpTo(buf: ByteArray, len: Int): Int {
    var got = 0
    while (got < len) {
        val n = read(buf, got, len - got)
        if (n < 0) break
        got += n
    }
    return got
}
