package com.allsync.storage.smb

import com.hierynomus.security.AEADBlockCipher
import com.hierynomus.security.Cipher.CryptMode
import com.hierynomus.security.SecurityException
import com.hierynomus.security.SecurityProvider
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.JceAEADCipher
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.spec.GCMParameterSpec
import kotlin.random.Random

class SmbSecurityProviderTest {
    private val key = Random(1).nextBytes(16)
    private val nonce = Random(2).nextBytes(12)
    private val aad = Random(3).nextBytes(32)
    private val plain = Random(4).nextBytes(300_000)

    /** Chiffre comme PacketEncryptor de smbj : AAD puis doFinal (texte chiffré suivi de l'étiquette de 16 octets). */
    private fun encrypt(c: AEADBlockCipher): ByteArray {
        c.init(CryptMode.ENCRYPT, key, GCMParameterSpec(128, nonce))
        c.updateAAD(aad, 0, aad.size)
        return c.doFinal(plain, 0, plain.size)
    }

    /** Déchiffre comme PacketEncryptor : update puis doFinal, sorties mises bout à bout. */
    private fun decrypt(c: AEADBlockCipher, data: ByteArray): ByteArray {
        c.init(CryptMode.DECRYPT, key, GCMParameterSpec(128, nonce))
        c.updateAAD(aad, 0, aad.size)
        val head = c.update(data, 0, data.size) ?: ByteArray(0)
        return head + c.doFinal(ByteArray(0), 0, 0)
    }

    @Test
    fun `AES-GCM passe par le fournisseur Java et reste compatible avec BouncyCastle`() {
        val p = SmbSecurityProvider()
        val bc = BCSecurityProvider()
        val gcm = p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM)
        assertTrue(gcm is JceAEADCipher)
        val byJce = encrypt(gcm)
        val byBc = encrypt(bc.getAEADBlockCipher(SmbSecurityProvider.AES_GCM))
        assertArrayEquals(byBc, byJce)
        assertArrayEquals(plain, decrypt(p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM), byBc))
        assertArrayEquals(plain, decrypt(bc.getAEADBlockCipher(SmbSecurityProvider.AES_GCM), byJce))
    }

    @Test
    fun `AES-GCM refuse un paquet modifié`() {
        val p = SmbSecurityProvider()
        val data = encrypt(p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM))
        data[10] = (data[10].toInt() xor 1).toByte()
        val failed = runCatching { decrypt(p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM), data) }.isFailure
        assertTrue(failed)
    }

    @Test
    fun `le reste reste sur BouncyCastle`() {
        val p = SmbSecurityProvider()
        assertFalse(p.getAEADBlockCipher("AES/CCM/NoPadding") is JceAEADCipher)
        // MD4 (NTLM) n'existe pas dans le fournisseur Java par défaut.
        p.getDigest("MD4")
        p.getMac("HMACMD5")
        p.getMac("AESCMAC")
    }

    @Test
    fun `repli sur BouncyCastle si le fournisseur Java n'a pas AES-GCM`() {
        val bc = BCSecurityProvider()
        var asked = 0
        val broken = object : SecurityProvider by bc {
            override fun getAEADBlockCipher(name: String): AEADBlockCipher {
                asked++
                throw SecurityException(Exception("absent"))
            }
        }
        val p = SmbSecurityProvider(bc = bc, jce = broken)
        val c1 = p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM)
        val c2 = p.getAEADBlockCipher(SmbSecurityProvider.AES_GCM)
        assertFalse(c1 is JceAEADCipher || c2 is JceAEADCipher)
        assertTrue(asked == 1)
        assertArrayEquals(plain, decrypt(c2, encrypt(c1)))
    }
}
