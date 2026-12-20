package com.allsync.storage.smb

import com.hierynomus.security.AEADBlockCipher
import com.hierynomus.security.Cipher
import com.hierynomus.security.DerivationFunction
import com.hierynomus.security.Mac
import com.hierynomus.security.MessageDigest
import com.hierynomus.security.SecurityException
import com.hierynomus.security.SecurityProvider
import com.hierynomus.security.bc.BCSecurityProvider
import com.hierynomus.security.jce.JceSecurityProvider

/**
 * Fournisseur cryptographique de smbj : le chiffrement AES-GCM des paquets SMB 3.1.1 passe par le fournisseur Java par
 * défaut (Conscrypt sur Android, qui utilise les instructions AES du processeur), tout le reste par BouncyCastle comme
 * avant (MD4 et HMAC de NTLM, AES-CCM des serveurs SMB 3.0 que Conscrypt n'a pas, AES-CMAC de la signature,
 * dérivation des clés). Le chiffrement lui-même ne change pas : même algorithme, mêmes clés, mêmes paquets.
 *
 * Si le fournisseur par défaut n'offre pas AES-GCM, BouncyCastle le fait, comme avant.
 */
internal class SmbSecurityProvider(
    private val bc: SecurityProvider = BCSecurityProvider(),
    private val jce: SecurityProvider = JceSecurityProvider(),
) : SecurityProvider {

    @Volatile private var jceGcm = true

    override fun getDigest(name: String): MessageDigest = bc.getDigest(name)

    override fun getMac(name: String): Mac = bc.getMac(name)

    override fun getCipher(name: String): Cipher = bc.getCipher(name)

    override fun getAEADBlockCipher(name: String): AEADBlockCipher {
        if (name == AES_GCM && jceGcm) {
            try {
                return jce.getAEADBlockCipher(name)
            } catch (e: SecurityException) {
                jceGcm = false
            }
        }
        return bc.getAEADBlockCipher(name)
    }

    override fun getDerivationFunction(name: String): DerivationFunction = bc.getDerivationFunction(name)

    companion object {
        /** Nom donné par smbj (SMB3EncryptionCipher.AES_128_GCM). */
        const val AES_GCM = "AES/GCM/NoPadding"
    }
}
