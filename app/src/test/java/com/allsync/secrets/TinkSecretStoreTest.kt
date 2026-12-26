package com.allsync.secrets

import com.allsync.storage.StorageSecret
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.aead.PredefinedAeadParameters
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

/** Le coffre avec une vraie clé Tink AES-256-GCM en mémoire (le Keystore n'existe pas en JVM). */
class TinkSecretStoreTest {
    private lateinit var dir: File
    private lateinit var aead: Aead
    private lateinit var store: TinkSecretStore

    @Before
    fun setUp() {
        AeadConfig.register()
        dir = Files.createTempDirectory("secrets").toFile()
        aead = KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM)
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        store = TinkSecretStore(dir) { aead }
    }

    @After
    fun tearDown() {
        dir.deleteRecursively()
    }

    @Test
    fun password_round_trip_and_never_in_clear() = runBlocking {
        store.put(7, StorageSecret.Password("mot de passe é€ secret".toCharArray()))
        val got = store.get(7) as StorageSecret.Password
        assertEquals("mot de passe é€ secret", String(got.value))
        val onDisk = File(dir, "7.bin").readBytes()
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains("secret"))
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".tmp") })
    }

    @Test
    fun ssh_key_with_and_without_passphrase() = runBlocking {
        val key = ByteArray(3000) { (it * 7).toByte() }
        store.put(1, StorageSecret.SshKey(key, "phrase".toCharArray()))
        store.put(2, StorageSecret.SshKey(key, null))
        val a = store.get(1) as StorageSecret.SshKey
        val b = store.get(2) as StorageSecret.SshKey
        assertArrayEquals(key, a.privateKey)
        assertEquals("phrase", String(a.passphrase!!))
        assertArrayEquals(key, b.privateKey)
        assertNull(b.passphrase)
    }

    @Test
    fun replace_then_delete() = runBlocking {
        store.put(3, StorageSecret.Password("a".toCharArray()))
        store.put(3, StorageSecret.Password("b".toCharArray()))
        assertEquals("b", String((store.get(3) as StorageSecret.Password).value))
        store.delete(3)
        assertNull(store.get(3))
        store.delete(3) // absent : sans erreur
    }

    @Test
    fun file_moved_to_another_id_does_not_decrypt() = runBlocking {
        store.put(4, StorageSecret.Password("x".toCharArray()))
        File(dir, "4.bin").copyTo(File(dir, "5.bin"))
        assertNull(store.get(5))
    }

    @Test
    fun corrupted_or_other_key_gives_null() = runBlocking {
        store.put(6, StorageSecret.Password("x".toCharArray()))
        val other = KeysetHandle.generateNew(PredefinedAeadParameters.AES256_GCM)
            .getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        assertNull(TinkSecretStore(dir) { other }.get(6))
        File(dir, "6.bin").writeBytes(byteArrayOf(1, 2, 3))
        assertNull(store.get(6))
    }

    /** Un job et un stockage de même id ont chacun leur secret, et l'un ne se lit jamais à la place de l'autre. */
    @Test
    fun job_password_is_kept_apart_from_storage_secrets() = runBlocking {
        store.put(1, StorageSecret.Password("du stockage".toCharArray()))
        store.putJobPassword(1, StorageSecret.Password("du job é€".toCharArray()))
        store.putJobPassword(2, StorageSecret.Password("d'un autre".toCharArray()))
        assertEquals("du stockage", String((store.get(1) as StorageSecret.Password).value))
        assertEquals("du job é€", String(store.jobPassword(1)!!.value))
        assertFalse(File(dir, "job-1.bin").readBytes().toString(Charsets.ISO_8859_1).contains("job"))

        File(dir, "1.bin").copyTo(File(dir, "job-3.bin"))
        File(dir, "job-1.bin").copyTo(File(dir, "3.bin"))
        File(dir, "job-1.bin").copyTo(File(dir, "job-2.bin"), overwrite = true)
        assertNull(store.jobPassword(3))
        assertNull(store.get(3))
        assertNull(store.jobPassword(2))

        store.delete(1)
        assertEquals("du job é€", String(store.jobPassword(1)!!.value))
        store.deleteJobPassword(1)
        assertNull(store.jobPassword(1))
        store.deleteJobPassword(1)
    }

    @Test
    fun missing_secret_is_null() = runBlocking {
        assertNull(store.get(42))
    }

    @Test
    fun to_string_never_shows_the_secret() {
        assertFalse(StorageSecret.Password("hunter2".toCharArray()).toString().contains("hunter2"))
    }

    @Test
    fun `une cle tink ecrite en clair faute de keystore est effacee et refusee`() {
        var wiped = false
        try {
            TinkSecretStore.requireKeystore(usingKeystore = false) { wiped = true }
            fail("Le coffre aurait dû refuser une clé non protégée")
        } catch (e: java.security.GeneralSecurityException) {
            assertTrue(wiped)
        }
        TinkSecretStore.requireKeystore(usingKeystore = true) { throw AssertionError("rien à effacer") }
    }
}
