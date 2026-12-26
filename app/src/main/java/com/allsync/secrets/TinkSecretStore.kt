package com.allsync.secrets

import android.content.Context
import android.util.Log
import com.allsync.storage.StorageSecret
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.GeneralSecurityException
import java.security.KeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Le coffre de l'app (docs/spec/etape2.md §8) : un fichier chiffré par stockage dans `noBackupFilesDir/secrets/<id>.bin`,
 * et un par job chiffré (`job-<id>.bin`), en AES-256-GCM (Tink), avec la clé Tink elle-même chiffrée par une clé maîtresse de l'Android Keystore
 * (`allsync_master`, non exportable, sans authentification de l'utilisateur pour que les synchros tournent en
 * arrière-plan).
 *
 * - Données associées = `allsync-secret:<id>` ou `allsync-job-password:<id>` : un fichier copié sous un autre id ne se déchiffre pas.
 * - Écriture atomique (fichier temporaire, synchronisé, puis renommé).
 * - Déchiffrement impossible (clé perdue après une restauration, fichier abîmé) : [get] renvoie null et l'interface
 *   redemande le mot de passe ; rien n'est jamais écrit en clair, journalisé ni exporté.
 *
 * @param aead fournisseur de la primitive (Keystore dans l'app, clé en mémoire dans les tests). Son argument
 *   `forWrite` vaut vrai pour [put] : seul un enregistrement peut remplacer une clé devenue illisible (une lecture
 *   ratée, peut-être passagère, ne doit jamais effacer la clé et perdre tous les mots de passe).
 */
class TinkSecretStore(
    private val dir: File,
    private val aead: (forWrite: Boolean) -> Aead,
) : SecretStore {
    private val lock = Mutex()

    override suspend fun put(storageId: Long, secret: StorageSecret) = write(storageEntry(storageId), secret)

    override suspend fun get(storageId: Long): StorageSecret? = read(storageEntry(storageId))

    override suspend fun delete(storageId: Long) = remove(storageEntry(storageId))

    override suspend fun putJobPassword(jobId: Long, password: StorageSecret.Password) = write(jobEntry(jobId), password)

    override suspend fun jobPassword(jobId: Long): StorageSecret.Password? = read(jobEntry(jobId)) as? StorageSecret.Password

    override suspend fun deleteJobPassword(jobId: Long) = remove(jobEntry(jobId))

    /** Un secret : son fichier, et les données associées qui le lient à son stockage ou à son job. */
    private class Entry(val file: File, val associatedData: ByteArray)

    private fun storageEntry(id: Long) = Entry(File(dir, "$id.bin"), associatedData(id))

    private fun jobEntry(id: Long) = Entry(File(dir, "job-$id.bin"), jobAssociatedData(id))

    private suspend fun write(entry: Entry, secret: StorageSecret) = withContext(Dispatchers.IO) {
        lock.withLock {
            val plain = encode(secret)
            try {
                val cipher = aead(true).encrypt(plain, entry.associatedData)
                writeAtomically(entry.file, cipher)
            } finally {
                plain.fill(0)
            }
        }
    }

    private suspend fun read(entry: Entry): StorageSecret? = withContext(Dispatchers.IO) {
        lock.withLock {
            if (!entry.file.isFile) return@withLock null
            val plain = try {
                aead(false).decrypt(entry.file.readBytes(), entry.associatedData)
            } catch (e: GeneralSecurityException) {
                // Clé perdue ou fichier abîmé : l'interface redemandera le secret (rien n'est journalisé).
                return@withLock null
            } catch (e: IOException) {
                return@withLock null
            }
            try {
                decode(plain)
            } catch (e: IOException) {
                null
            } finally {
                plain.fill(0)
            }
        }
    }

    private suspend fun remove(entry: Entry) = withContext(Dispatchers.IO) {
        lock.withLock {
            entry.file.delete()
            Unit
        }
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, ".${target.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(bytes)
            out.fd.sync()
        }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val TAG = "AllSyncSecrets"
        private const val VERSION = 1
        private const val TYPE_PASSWORD = 1
        private const val TYPE_SSH_KEY = 2
        private const val KEYSET_PREFS = "allsync_keyset"
        private const val KEYSET_NAME = "allsync_keyset"
        private const val MASTER_KEY_ALIAS = "allsync_master"
        private const val MASTER_KEY_URI = "android-keystore://$MASTER_KEY_ALIAS"

        fun associatedData(storageId: Long): ByteArray = "allsync-secret:$storageId".toByteArray(Charsets.UTF_8)

        fun jobAssociatedData(jobId: Long): ByteArray = "allsync-job-password:$jobId".toByteArray(Charsets.UTF_8)

        /** Le coffre de l'app, avec la clé Tink protégée par l'Android Keystore. */
        fun create(context: Context): TinkSecretStore {
            val app = context.applicationContext
            val holder = KeystoreAead(app)
            return TinkSecretStore(File(app.noBackupFilesDir, "secrets")) { forWrite -> holder.get(forWrite) }
        }

        /** La primitive, gardée une fois obtenue ; un échec n'est pas gardé (nouvel essai au prochain appel). */
        private class KeystoreAead(private val context: Context) {
            @Volatile private var cached: Aead? = null

            @Synchronized
            fun get(forWrite: Boolean): Aead {
                cached?.let { return it }
                AeadConfig.register()
                val aead = try {
                    build()
                } catch (e: Exception) {
                    if (e !is GeneralSecurityException && e !is IOException) throw e
                    // Clé maîtresse toujours là : panne peut-être passagère, on n'efface rien.
                    if (!forWrite || masterKeyExists()) throw GeneralSecurityException("clé du coffre illisible", e)
                    // La clé maîtresse ne déchiffre plus la clé Tink (restauration sur un autre téléphone, Keystore
                    // effacé) : les secrets existants sont déjà illisibles. Pour enregistrer le nouveau, on repart d'une
                    // clé neuve ; l'interface redemandera les autres mots de passe (SecretMissing).
                    Log.w(TAG, "Clé du coffre illisible : nouvelle clé")
                    context.getSharedPreferences(KEYSET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
                    build()
                }
                cached = aead
                return aead
            }

            private fun masterKeyExists(): Boolean = runCatching {
                KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(MASTER_KEY_ALIAS)
            }.getOrDefault(true)

            private fun build(): Aead {
                val manager = AndroidKeysetManager.Builder()
                    .withSharedPref(context, KEYSET_NAME, KEYSET_PREFS)
                    .withKeyTemplate(KeyTemplates.get("AES256_GCM"))
                    .withMasterKeyUri(MASTER_KEY_URI)
                    .build()
                requireKeystore(manager.isUsingKeystore) {
                    Log.w(TAG, "Keystore indisponible : clé du coffre refusée")
                    context.getSharedPreferences(KEYSET_PREFS, Context.MODE_PRIVATE).edit().clear().commit()
                }
                return manager.keysetHandle.getPrimitive(RegistryConfiguration.get(), Aead::class.java)
            }
        }

        /**
         * Tink se rabat sans rien dire sur une clé écrite en clair quand le Keystore ne répond pas : elle ne protégerait
         * rien (elle est posée à côté des secrets). Elle est effacée ([wipe]) et le coffre refuse de servir ; les mots
         * de passe seront redemandés.
         */
        internal fun requireKeystore(usingKeystore: Boolean, wipe: () -> Unit) {
            if (usingKeystore) return
            wipe()
            throw GeneralSecurityException("Keystore indisponible")
        }

        /** Sérialise le secret (le tableau rendu est à effacer après usage). */
        internal fun encode(secret: StorageSecret): ByteArray {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).use { out ->
                out.writeByte(VERSION)
                when (secret) {
                    is StorageSecret.Password -> {
                        out.writeByte(TYPE_PASSWORD)
                        writeChars(out, secret.value)
                    }
                    is StorageSecret.SshKey -> {
                        out.writeByte(TYPE_SSH_KEY)
                        out.writeInt(secret.privateKey.size)
                        out.write(secret.privateKey)
                        val pass = secret.passphrase
                        if (pass == null) out.writeInt(-1) else writeChars(out, pass)
                    }
                }
            }
            return bytes.toByteArray()
        }

        internal fun decode(plain: ByteArray): StorageSecret {
            DataInputStream(plain.inputStream()).use { input ->
                if (input.readUnsignedByte() != VERSION) throw IOException("version inconnue")
                return when (input.readUnsignedByte()) {
                    TYPE_PASSWORD -> StorageSecret.Password(readChars(input) ?: CharArray(0))
                    TYPE_SSH_KEY -> {
                        val size = input.readInt()
                        if (size < 0 || size > plain.size) throw IOException("taille invalide")
                        val key = ByteArray(size).also { input.readFully(it) }
                        StorageSecret.SshKey(key, readChars(input))
                    }
                    else -> throw IOException("type inconnu")
                }
            }
        }

        private fun writeChars(out: DataOutputStream, chars: CharArray) {
            val buf = Charsets.UTF_8.newEncoder().encode(CharBuffer.wrap(chars))
            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
            // Le tampon de l'encodeur peut garder une copie : on l'efface aussi.
            if (buf.hasArray()) buf.array().fill(0)
            out.writeInt(bytes.size)
            out.write(bytes)
            bytes.fill(0)
        }

        private fun readChars(input: DataInputStream): CharArray? {
            val size = input.readInt()
            if (size < 0) return null
            val bytes = ByteArray(size).also { input.readFully(it) }
            val chars = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes))
            val out = CharArray(chars.remaining()).also { chars.get(it) }
            if (chars.hasArray()) chars.array().fill('\u0000')
            bytes.fill(0)
            return out
        }
    }
}
