package com.allsync.storage.crypt

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Le format de rclone crypt, contre des valeurs écrites par le vrai rclone 1.60.1. */
class CryptFormatTest {
    private val names = NameCipher(KEYS)

    @Test
    fun `noms - les memes que rclone, dans les deux sens`() {
        for ((clear, encrypted) in NAMES) {
            assertEquals(encrypted, names.encrypt(clear))
            assertEquals(clear, names.decrypt(encrypted))
            assertEquals(clear, names.decrypt(encrypted.uppercase()))
        }
    }

    @Test
    fun `noms de toutes les longueurs - aller et retour`() {
        for (n in 1..200) {
            val name = "é" + "x".repeat(n)
            assertEquals(name, names.decrypt(names.encrypt(name)!!))
        }
        val longest = "a".repeat(NameCipher.maxClearBytes(255))
        assertEquals(143, longest.length)
        assertTrue(names.encrypt(longest)!!.length <= 255)
        assertTrue(names.encrypt(longest + "a")!!.length > 255)
    }

    @Test
    fun `un nom qui n'est pas chiffre avec ce mot de passe ne donne rien`() {
        val other = NameCipher(CryptKeys.derive("un autre mot de passe".toCharArray()))
        for (name in listOf("", "photo.jpg", "0", "pap40jva587iuu6ei81j492icz", "pap40jva587iuu6ei81j492ic", "DCIM", "é")) {
            assertNull(name, names.decrypt(name))
        }
        // Avec le seul bourrage, environ 40 de ces 10 000 noms passeraient.
        assertEquals(0, (0 until 10_000).count { names.decrypt(other.encrypt("IMG_$it.jpg")!!) != null })
    }

    @Test
    fun `un nom dechiffre qui sortirait du dossier est refuse`() {
        for (name in listOf("..", ".", "a/b", "../x", "a\u0000b")) assertNull(names.decrypt(names.encrypt(name)!!))
    }

    @Test
    fun `contenu - un fichier ecrit par rclone se lit`() {
        assertEquals("Bonjour AllSync\n", decrypt(Base64.getDecoder().decode(SMALL)).decodeToString())
    }

    @Test
    fun `contenu - meme nonce, memes octets que rclone sur plusieurs blocs`() {
        val header = Base64.getDecoder().decode(BIG_HEADER)
        val sealed = EncryptingInputStream(ByteArrayInputStream(BIG), KEYS, header.copyOfRange(8, 32)).readBytes()
        assertArrayEquals(header, sealed.copyOf(32))
        assertEquals(BIG_SHA256, MessageDigest.getInstance("SHA-256").digest(sealed).joinToString("") { "%02x".format(it) })
        assertArrayEquals(BIG, decrypt(sealed))
    }

    @Test
    fun `tailles - calculees et reelles, autour des limites de bloc`() {
        for (n in listOf(0, 1, 15, 16, 65_535, 65_536, 65_537, 131_072, 200_000)) {
            val clear = ByteArray(n) { it.toByte() }
            val sealed = encrypt(clear)
            assertEquals(CryptFormat.encryptedSize(n.toLong()), sealed.size.toLong())
            assertEquals(n.toLong(), CryptFormat.clearSize(sealed.size.toLong()))
            assertArrayEquals(clear, decrypt(sealed))
        }
        assertEquals(0, CryptFormat.clearSize(10))
        assertEquals(65_536, CryptFormat.clearSize(32 + 65_552 + 7))
    }

    @Test
    fun `lecture octet par octet ou par morceaux, meme resultat`() {
        val sealed = EncryptingInputStream(ByteArrayInputStream(BIG), KEYS)
        val one = java.io.ByteArrayOutputStream()
        while (true) one.write(sealed.read().takeIf { it >= 0 } ?: break)
        assertArrayEquals(BIG, decrypt(one.toByteArray()))
    }

    @Test
    fun `chaque envoi a son nonce`() {
        val clear = "pareil".toByteArray()
        assertFalse(encrypt(clear).contentEquals(encrypt(clear)))
        assertNotEquals(encrypt(clear).copyOf(32).toList(), encrypt(clear).copyOf(32).toList())
    }

    @Test
    fun `le nonce avance avec sa retenue`() {
        val nonce = ByteArray(24) { 0xFF.toByte() }
        CryptFormat.addTo(nonce, 1)
        assertArrayEquals(ByteArray(24), nonce)
        val a = ByteArray(24) { if (it < 9) 0xFE.toByte() else 0 }
        val b = a.copyOf()
        repeat(1000) { CryptFormat.addTo(a, 1) }
        CryptFormat.addTo(b, 1000)
        assertArrayEquals(a, b)
    }

    @Test
    fun `un octet change, un bloc coupe ou deux blocs echanges - erreur, et rien de faux ne sort`() {
        val sealed = encrypt(BIG)
        for (at in listOf(32, 47, 48, 40_000, 32 + 65_552, sealed.size - 1)) {
            val bad = sealed.copyOf().also { it[at] = (it[at].toInt() xor 1).toByte() }
            assertCorrupted(bad)
        }
        assertCorrupted(sealed.copyOf(sealed.size - 1))
        assertCorrupted(sealed.copyOf(32 + 65_552 + 9))
        val swapped = sealed.copyOf(32) + sealed.copyOfRange(32 + 65_552, 32 + 2 * 65_552) + sealed.copyOfRange(32, 32 + 65_552)
        assertCorrupted(swapped)
        val otherKeys = CryptKeys.derive("un autre mot de passe".toCharArray())
        val stream = DecryptingInputStream(ByteArrayInputStream(sealed, 32, sealed.size), otherKeys, sealed.copyOfRange(8, 32), 0, "/x")
        assertThrows(StorageException::class.java) { stream.read() }
    }

    /** Ce qui sort avant l'erreur est vrai, et l'erreur se répète : un lecteur qui insiste n'obtient pas une fin de fichier. */
    private fun assertCorrupted(sealed: ByteArray) {
        val stream = DecryptingInputStream(ByteArrayInputStream(sealed, 32, sealed.size), KEYS, sealed.copyOfRange(8, 32), 0, "/x")
        val got = java.io.ByteArrayOutputStream()
        val buf = ByteArray(10_000)
        val e = assertThrows(StorageException::class.java) {
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                got.write(buf, 0, n)
            }
        }
        assertTrue(e.error is StorageError.Undecryptable)
        assertThrows(StorageException::class.java) { stream.read(buf) }
        assertArrayEquals(BIG.copyOf(got.size()), got.toByteArray())
    }

    private fun encrypt(clear: ByteArray) = EncryptingInputStream(ByteArrayInputStream(clear), KEYS).readBytes()

    private fun decrypt(sealed: ByteArray) =
        DecryptingInputStream(ByteArrayInputStream(sealed, 32, sealed.size), KEYS, sealed.copyOfRange(8, 32), 0, "/x").readBytes()

    companion object {
        const val PASSWORD = "Mot de passe ☕ 2026"
        private val KEYS = CryptKeys.derive(PASSWORD.toCharArray())

        /** `rclone cryptdecode --reverse`, ou noms des fichiers copiés par `rclone copy`. */
        private val NAMES = mapOf(
            "vide.txt" to "pap40jva587iuu6ei81j492ics",
            "quinze-octets.t" to "436l4e8igata398rhbssv8gf50",
            "seize-octets.txt" to "godjncmp7nt1fld9ebt155a0ajvmo89e1eh24ap04mk3gh8bek6g",
            "a" to "0hll8vg6e9o8vba36jsl7i8bsc",
            "Été 2026" to "f8kfjrasaheva1caeii17a65rc",
            "photo n°1.jpg" to "52en04d3qtphlpnndfsplg9jj4",
            ".allsync" to "1hjs5o9ffb7medru1n12ij7lug",
            "a".repeat(143) to "6fd3jasjn4uhhpb3jcnj129bd6ici9ffsp6tdmao4ju86lbo4gf11916u03g94o958dc5tu5mnspj93dsfq93ikfkps8mrf6" +
                "3kceg23h7q8p09gsndcdd5975b0sjc24gjmd154p8fi11t4ik1m56mr583t4k31qb3dr8mr6a736rtvrh2vnte7k8f3omtjbp9b8sk72sq1q" +
                "bamtr1l2rdpuqgjgeltafcuhv7o",
        )

        /** « Bonjour AllSync\n » chiffré par `rclone copy`. */
        private const val SMALL =
            "UkNMT05FAADELX0eliyiils64ilxG6ha8XmrMgl4N2YyTTSW3K/eExuvUeVhFrXE+PZFcvRaTj25Cl+ARAJ21A=="

        /** 131 082 octets (2 blocs et 10 octets) chiffrés par `rclone copy` : l'en-tête, et l'empreinte du fichier entier. */
        private val BIG = ByteArray(2 * 65_536 + 10) { (it % 251).toByte() }
        private const val BIG_HEADER = "UkNMT05FAABpeEQYq3zA4JvD8DQnyjcujCNolbd7WFs="
        private const val BIG_SHA256 = "3a98d8c389125b1e230e699f7427a22d7de6e6912dc4dd7187c23d679394052e"
    }
}
