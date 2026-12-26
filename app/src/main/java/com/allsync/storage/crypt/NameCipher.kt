package com.allsync.storage.crypt

import org.bouncycastle.crypto.BlockCipher
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.params.KeyParameter
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Les noms de fichiers et de dossiers comme `rclone crypt` (`filename_encryption = standard`) : UTF-8 complété à un
 * multiple de 16 octets (PKCS#7), chiffré par AES-256 en mode EME (Halevi et Rogaway), écrit en base32hex minuscule sans
 * `=`. Un même nom donne toujours le même nom chiffré, quel que soit son dossier.
 */
internal class NameCipher(keys: CryptKeys) {
    private val tweak = keys.nameTweak
    private val enc = aes(keys.name, true)
    private val dec = aes(keys.name, false)

    /** Les multiples de L = E(0) : les mêmes pour tous les noms. */
    private val masks: Array<ByteArray>

    init {
        var l = ByteArray(BLOCK).also { enc.processBlock(it, 0, it, 0) }
        masks = Array(MAX_BLOCKS) {
            l = twice(l)
            l
        }
    }

    /** Le nom chiffré de [name], ou null s'il est trop long pour le mode EME (2 Kio). */
    fun encrypt(name: String): String? {
        val plain = name.toByteArray(Charsets.UTF_8)
        val pad = BLOCK - plain.size % BLOCK
        val data = plain.copyOf(plain.size + pad)
        data.fill(pad.toByte(), plain.size)
        if (data.size > MAX_BLOCKS * BLOCK) return null
        return Base32Hex.encode(transform(data, enc))
    }

    /**
     * Le nom en clair de [encrypted], ou null si ce n'est pas un nom chiffré avec ce mot de passe. Le bourrage seul
     * accepterait un nom étranger sur 256 : le texte doit aussi être de l'UTF-8 et un nom possible, ce qui ramène le hasard
     * à quelques chances sur un million.
     */
    fun decrypt(encrypted: String): String? {
        val data = Base32Hex.decode(encrypted) ?: return null
        if (data.isEmpty() || data.size % BLOCK != 0 || data.size > MAX_BLOCKS * BLOCK) return null
        val plain = transform(data, dec)
        val pad = plain.last().toInt()
        if (pad !in 1..BLOCK || (plain.size - pad until plain.size).any { plain[it].toInt() != pad }) return null
        val name = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(plain, 0, plain.size - pad)).toString()
        } catch (_: CharacterCodingException) {
            return null
        }
        return name.takeUnless { it.isEmpty() || it == "." || it == ".." || '/' in it || '\u0000' in it }
    }

    /** EME : [cipher] est l'AES du sens voulu, L vient toujours du chiffrement. */
    private fun transform(input: ByteArray, cipher: BlockCipher): ByteArray = synchronized(cipher) {
        val m = input.size / BLOCK
        val out = ByteArray(input.size)
        for (j in 0 until m) {
            xor(out, j, input, j * BLOCK, masks[j], 0)
            cipher.processBlock(out, j * BLOCK, out, j * BLOCK)
        }
        val mp = tweak.copyOf()
        for (j in 0 until m) xor(mp, 0, mp, 0, out, j * BLOCK)
        val mc = ByteArray(BLOCK)
        cipher.processBlock(mp, 0, mc, 0)
        var mask = ByteArray(BLOCK).also { xor(it, 0, mp, 0, mc, 0) }
        val first = ByteArray(BLOCK).also { xor(it, 0, mc, 0, tweak, 0) }
        for (j in 1 until m) {
            mask = twice(mask)
            xor(out, j, out, j * BLOCK, mask, 0)
            xor(first, 0, first, 0, out, j * BLOCK)
        }
        first.copyInto(out, 0)
        for (j in 0 until m) {
            cipher.processBlock(out, j * BLOCK, out, j * BLOCK)
            xor(out, j, out, j * BLOCK, masks[j], 0)
        }
        out
    }

    companion object {
        const val BLOCK = 16
        private const val MAX_BLOCKS = 128

        /** La longueur maximale (octets UTF-8) d'un nom dont la forme chiffrée tient dans [maxEncrypted] caractères. */
        fun maxClearBytes(maxEncrypted: Int): Int = maxEncrypted * 5 / 8 / BLOCK * BLOCK - 1

        private fun aes(key: ByteArray, forEncryption: Boolean): BlockCipher =
            AESEngine.newInstance().apply { init(forEncryption, KeyParameter(key)) }

        /** `out[bloc]` = `a` xor `b`. */
        private fun xor(out: ByteArray, block: Int, a: ByteArray, aOff: Int, b: ByteArray, bOff: Int) {
            for (i in 0 until BLOCK) out[block * BLOCK + i] = (a[aOff + i].toInt() xor b[bOff + i].toInt()).toByte()
        }

        /** Multiplication par 2 dans GF(2^128), octet de poids faible en premier. */
        private fun twice(x: ByteArray): ByteArray {
            val out = ByteArray(BLOCK)
            var carry = 0
            for (i in 0 until BLOCK) {
                val v = x[i].toInt() and 0xFF
                out[i] = (v shl 1 or carry).toByte()
                carry = v ushr 7
            }
            if (carry != 0) out[0] = (out[0].toInt() xor 135).toByte()
            return out
        }
    }
}

/** Base32 « étendu hexadécimal » (RFC 4648 §7), en minuscules et sans bourrage. */
internal object Base32Hex {
    private const val ALPHABET = "0123456789abcdefghijklmnopqrstuv"

    fun encode(data: ByteArray): String {
        val out = StringBuilder((data.size * 8 + 4) / 5)
        var acc = 0
        var bits = 0
        for (b in data) {
            acc = acc shl 8 or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(ALPHABET[acc ushr bits and 31])
            }
            acc = acc and ((1 shl bits) - 1)
        }
        if (bits > 0) out.append(ALPHABET[acc shl (5 - bits) and 31])
        return out.toString()
    }

    /** Null si [text] n'est pas du base32hex ; les majuscules sont acceptées. */
    fun decode(text: String): ByteArray? {
        val out = ByteArray(text.length * 5 / 8)
        var acc = 0
        var bits = 0
        var n = 0
        for (c in text) {
            val v = when (c) {
                in '0'..'9' -> c - '0'
                in 'a'..'v' -> c - 'a' + 10
                in 'A'..'V' -> c - 'A' + 10
                else -> return null
            }
            acc = acc shl 5 or v
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[n++] = (acc ushr bits).toByte()
                acc = acc and ((1 shl bits) - 1)
            }
        }
        // Les bits de trop sont nuls dans un vrai codage : sinon, plusieurs textes donneraient le même nom.
        return if (acc != 0 || bits >= 5) null else out
    }
}
