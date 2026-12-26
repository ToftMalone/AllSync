package com.allsync.storage.crypt

import org.bouncycastle.crypto.generators.SCrypt
import java.nio.CharBuffer
import java.security.MessageDigest

/**
 * Les clés d'un dossier chiffré, tirées du mot de passe exactement comme `rclone crypt` sans deuxième mot de passe
 * (docs/spec/etape2.md §4.6) : scrypt (N = 16384, r = 8, p = 1, sel par défaut de rclone), 80 octets.
 *
 * Le calcul prend quelques dixièmes de seconde et 16 Mio sur un téléphone : une fois par mot de passe, pas par fichier.
 */
class CryptKeys private constructor(material: ByteArray, private val fingerprint: ByteArray) {
    /** Contenu des fichiers (XSalsa20-Poly1305). */
    internal val data: ByteArray = material.copyOfRange(0, 32)

    /** Noms (AES-256 en mode EME) et leur constante [nameTweak]. */
    internal val name: ByteArray = material.copyOfRange(32, 64)
    internal val nameTweak: ByteArray = material.copyOfRange(64, 80)

    /** Ces clés viennent de [password]. */
    fun isFrom(password: CharArray): Boolean = MessageDigest.isEqual(fingerprint, fingerprintOf(password))

    override fun toString() = "CryptKeys(***)"

    companion object {
        private const val SIZE = 80

        /** Le sel de rclone quand le réglage `password2` est vide : le même pour tout le monde, il n'a rien de secret. */
        private val SALT = byteArrayOf(
            0xA8.toByte(), 0x0D, 0xF4.toByte(), 0x3A, 0x8F.toByte(), 0xBD.toByte(), 0x03, 0x08,
            0xA7.toByte(), 0xCA.toByte(), 0xB8.toByte(), 0x3E, 0x58, 0x1F, 0x86.toByte(), 0xB1.toByte(),
        )

        /** Lent (scrypt) : hors du fil principal. */
        fun derive(password: CharArray): CryptKeys {
            // Un mot de passe vide donnerait des clés connues de tous (rclone prend alors des zéros).
            require(password.isNotEmpty()) { "mot de passe de chiffrement vide" }
            val utf8 = utf8(password)
            val material = try {
                SCrypt.generate(utf8, SALT, 16_384, 8, 1, SIZE)
            } finally {
                utf8.fill(0)
            }
            return try {
                CryptKeys(material, fingerprintOf(password))
            } finally {
                material.fill(0)
            }
        }

        private fun fingerprintOf(password: CharArray): ByteArray {
            val utf8 = utf8(password)
            return MessageDigest.getInstance("SHA-256").digest(utf8).also { utf8.fill(0) }
        }

        /** [chars] en UTF-8, sans passer par une chaîne qui resterait en mémoire. */
        internal fun utf8(chars: CharArray): ByteArray {
            val buf = Charsets.UTF_8.encode(CharBuffer.wrap(chars))
            return ByteArray(buf.remaining()).also {
                buf.get(it)
                if (buf.hasArray()) buf.array().fill(0)
            }
        }
    }
}
