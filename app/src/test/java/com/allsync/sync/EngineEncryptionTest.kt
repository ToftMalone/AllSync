package com.allsync.sync

import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.RunFailure
import com.allsync.data.model.SyncMethod
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.crypt.CryptKeys
import com.allsync.storage.crypt.CryptStorageClient
import com.allsync.testing.MemoryStorage
import java.io.ByteArrayInputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** Un job chiffré dans le moteur : rien en clair sur le stockage, et rien de touché quand il ne se déchiffre pas. */
class EngineEncryptionTest : EngineTestBase() {
    private fun vault(password: String?) { encryptionPassword = password }

    private fun <T> remote(password: String = PASSWORD, block: suspend (CryptStorageClient) -> T): T = runBlocking {
        block(CryptStorageClient(dst.client(), "/Backup", KEYS.getOrPut(password) { CryptKeys.derive(password.toCharArray()) }))
    }

    private fun putRemote(name: String, content: String, password: String = PASSWORD) = remote(password) {
        it.mkdirs("/Backup/$name".substringBeforeLast('/'))
        it.upload("/Backup/$name", ByteArrayInputStream(content.toByteArray()), content.toByteArray().size.toLong())
        it.setModified("/Backup/$name", now - 3_600_000)
    }

    private fun readRemote(name: String): String? = remote { c ->
        if (c.stat("/Backup/$name") == null) null else c.openRead("/Backup/$name").use { it.readBytes() }.decodeToString()
    }

    private fun MemoryStorage.snapshot() = files.mapValues { it.value.bytes.toList() to it.value.modifiedAt } to dirs.toSet()

    private fun assertNothingClear() {
        for ((path, file) in dst.files) {
            assertTrue(path, path.removePrefix("/Backup/").split('/').all { Regex("[0-9a-v]{26,}").matches(it) })
            assertEquals(path, "RCLONE", file.bytes.copyOf(6).decodeToString())
        }
        assertTrue(dst.dirs.filter { it.startsWith("/Backup/") }.all { d -> d.removePrefix("/Backup/").split('/').all { Regex("[0-9a-v]{26,}").matches(it) } })
    }

    /** Beaucoup de fichiers : aucun transfert, même en parallèle, ne passe à côté du chiffrement. */
    @Test
    fun `quarante fichiers, sous-dossiers, versions - rien en clair a aucun moment`() {
        vault(PASSWORD)
        repeat(40) { src.write("/Photos/d${it % 4}/IMG_$it.jpg", "photo $it", now - 3_600_000) }
        val job = job(SyncMethod.TwoWay, encrypt = true)
        assertEquals(RunState.Success, sync(job).state)
        assertNothingClear()
        repeat(40) { assertEquals("photo $it", readRemote("d${it % 4}/IMG_$it.jpg")) }

        repeat(10) { src.write("/Photos/d${it % 4}/IMG_$it.jpg", "photo $it retouchée", now) }
        putRemote("d0/ordinateur.txt", "écrit ailleurs")
        assertEquals(RunState.Success, sync(job).state)
        assertNothingClear()
        assertEquals("photo 3 retouchée", readRemote("d3/IMG_3.jpg"))
        assertEquals("écrit ailleurs", src.read("/Photos/d0/ordinateur.txt"))
        val versions = remote { c -> c.list("/Backup/.allsync/versions").map { it.name } }
        assertTrue("$versions", versions.isNotEmpty())

        val again = run(sync(job).runId)
        assertEquals(0, again.sent + again.received)
    }

    @Test
    fun `sans mot de passe - la synchro et l'analyse echouent sans rien toucher`() {
        vault(null)
        src.write("/Photos/a.jpg", "A", now - 3_600_000)
        for (method in SyncMethod.entries) assertRefused(job(method, encrypt = true), RunFailure.ENCRYPTION_PASSWORD_MISSING, StorageError.EncryptionPasswordMissing)
        vault("")
        assertRefused(job(SyncMethod.SendOnly, encrypt = true), RunFailure.ENCRYPTION_PASSWORD_MISSING, StorageError.EncryptionPasswordMissing)
    }

    @Test
    fun `mauvais mot de passe - la synchro et l'analyse echouent sans rien toucher, quelle que soit la methode`() {
        putRemote("a.jpg", "A du serveur")
        putRemote("sous/b.jpg", "B du serveur")
        src.write("/Photos/a.jpg", "A", now - 3_600_000)
        src.write("/Photos/c.jpg", "C", now - 3_600_000)
        vault("un autre mot de passe")
        for (method in SyncMethod.entries) {
            assertRefused(job(method, encrypt = true), RunFailure.ENCRYPTED_FOLDER_UNREADABLE, StorageError.EncryptedFolderUnreadable("/Backup"))
        }
    }

    @Test
    fun `dossier de fichiers en clair - refuse sans rien toucher`() {
        vault(PASSWORD)
        dst.write("/Backup/en clair.jpg", "en clair", now)
        src.write("/Photos/a.jpg", "A", now - 3_600_000)
        for (method in SyncMethod.entries) {
            assertRefused(job(method, encrypt = true), RunFailure.ENCRYPTED_FOLDER_UNREADABLE, StorageError.EncryptedFolderUnreadable("/Backup"))
        }
    }

    @Test
    fun `job non chiffre sur un dossier chiffre - refuse sans rien toucher, quelle que soit la methode`() {
        putRemote("a.jpg", "A du serveur")
        putRemote("sous/b.jpg", "B du serveur")
        src.write("/Photos/c.jpg", "C", now - 3_600_000)
        for (method in SyncMethod.entries) assertRefused(job(method), RunFailure.FOLDER_ENCRYPTED, StorageError.FolderEncrypted("/Backup"))
        // Un job qui synchronisait déjà ce dossier tel quel continue.
        val job = job(SyncMethod.ReceiveOnly)
        runBlocking { db.jobs().setLastSuccessAt(job, now - 1_000) }
        assertEquals(RunState.Success, sync(job).state)
    }

    private fun assertRefused(job: Long, failure: String, error: StorageError) {
        val before = src.snapshot() to dst.snapshot()
        val outcome = sync(job)
        assertEquals(RunState.Failed, outcome.state)
        assertEquals(RunFailure.Unexpected(failure), outcome.failure)
        try {
            analyze(job)
            fail("l'analyse aurait dû échouer")
        } catch (e: StorageException) {
            assertEquals(error, e.error)
        }
        assertEquals(before, src.snapshot() to dst.snapshot())
        // Ce n'est pas la faute du stockage : il reste en ligne.
        assertFalse(runBlocking { db.storages().get(2)!!.status } == "Offline")
    }

    @Test
    fun `fichier en clair pose dans le dossier chiffre - signale, ni copie ni supprime`() {
        vault(PASSWORD)
        src.write("/Photos/a.jpg", "A", now - 3_600_000)
        val job = job(SyncMethod.SendMirror, encrypt = true)
        assertEquals(RunState.Success, sync(job).state)
        dst.write("/Backup/pose là.jpg", "en clair", now)
        dst.write("/Backup/a.jpg", "en clair", now)
        dst.write("/Backup/.DS_Store", "x", now)

        src.write("/Photos/b.jpg", "B", now - 3_600_000)
        val outcome = sync(job)
        assertEquals("B", readRemote("b.jpg"))
        assertEquals("A", readRemote("a.jpg"))
        assertEquals("en clair", dst.read("/Backup/pose là.jpg"))
        assertEquals("en clair", dst.read("/Backup/a.jpg"))
        assertEquals("x", dst.read("/Backup/.DS_Store"))
        val errors = runBlocking { db.runs().items(outcome.runId) }.filter { it.errorKind == FileErrorKind.Undecryptable.name }
        assertEquals(listOf("a.jpg (illisible)", "pose là.jpg (illisible)"), errors.map { it.path.trimStart('/') }.sorted())
        assertEquals(setOf("a.jpg", "b.jpg"), tree(src, "/Photos").keys)
    }

    @Test
    fun `fichier abime sur le stockage - jamais ecrit sur le telephone, les autres passent`() {
        vault(PASSWORD)
        putRemote("bon.txt", "bon")
        putRemote("abime.txt", "nouveau contenu")
        putRemote("coupe.bin", "x".repeat(100_000))
        src.write("/Photos/abime.txt", "ancien contenu du téléphone", now - 90_000_000)
        val job = job(SyncMethod.ReceiveOnly, encrypt = true)
        for ((name, change) in listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "abime.txt" to { b -> b.copyOf().also { it[40] = (it[40] + 1).toByte() } },
            "coupe.bin" to { b -> b.copyOf(80_000) },
        )) {
            val key = dst.files.entries.single { (_, f) -> f.bytes.size == ENCRYPTED.getValue(name) }.key
            dst.files[key] = MemoryStorage.File(change(dst.files.getValue(key).bytes), now - 3_600_000)
        }
        val outcome = sync(job)
        assertEquals("bon", src.read("/Photos/bon.txt"))
        assertTrue(src.read("/Photos/abime.txt").let { it == null || it == "ancien contenu du téléphone" })
        assertNull(src.read("/Photos/coupe.bin"))
        assertTrue(src.files.keys.none { it.endsWith("allsync-part") && src.files[it]!!.bytes.size == 100_000 })
        assertTrue(run(outcome.runId).errors > 0)
        assertNull(src.files.values.firstOrNull { it.bytes.decodeToString().startsWith("RCLONE") })
    }

    @Test
    fun `mot de passe change pendant la synchro - elle s'arrete, rien n'est ecrit avec deux mots de passe`() {
        vault(PASSWORD)
        repeat(12) { src.write("/Photos/f$it.txt", "f$it", now - 3_600_000) }
        var sent = 0
        hooks.upload = { c, path, input, length, append ->
            c.upload(path, input, length, append)
            if (++sent == 3) vault("un autre mot de passe")
        }
        val job = job(SyncMethod.SendOnly, encrypt = true)
        assertEquals(RunState.Failed, sync(job).state)
        assertTrue("$sent", sent < 12)
        assertNothingClear()
        remote { c -> assertTrue(c.list("/Backup").all { it.skipped == null }) }
    }

    @Test
    fun `envoi coupe - repris du debut, sans reste ni fichier faux`() {
        vault(PASSWORD)
        src.write("/Photos/gros.bin", "0123456789".repeat(30_000), now - 3_600_000)
        var cut = true
        hooks.upload = { c, path, input, length, append ->
            assertFalse("jamais de reprise d'un envoi chiffré", append)
            if (cut) {
                cut = false
                c.upload(path, ByteArrayInputStream(input.readNBytes(150_000)), 150_000)
                throw StorageException(StorageError.Io("coupé"))
            }
            c.upload(path, input, length, append)
        }
        val job = job(SyncMethod.SendOnly, encrypt = true)
        assertEquals(RunState.Success, sync(job).state)
        assertEquals("0123456789".repeat(30_000), readRemote("gros.bin"))
        assertNothingClear()
        assertEquals(1, dst.files.size)
    }

    @Test
    fun `comparaison par empreinte - sur le contenu en clair`() {
        vault(PASSWORD)
        src.write("/Photos/pareil.txt", "pareil", now - 3_600_000)
        src.write("/Photos/autre.txt", "un", now - 3_600_000)
        putRemote("pareil.txt", "pareil")
        putRemote("autre.txt", "de")
        remote { it.setModified("/Backup/pareil.txt", now - 99_000_000) }
        val plan = analyze(job(SyncMethod.TwoWay, compareByHash = true, encrypt = true))
        assertEquals(1, plan.identical)
        assertEquals(1, plan.conflicts.size)
    }

    @Test
    fun `nom trop long une fois chiffre - ce fichier seul n'est pas copie`() {
        vault(PASSWORD)
        src.write("/Photos/" + "a".repeat(143), "tient", now - 3_600_000)
        src.write("/Photos/" + "b".repeat(144), "ne tient pas", now - 3_600_000)
        val outcome = sync(job(SyncMethod.SendOnly, encrypt = true))
        assertEquals("tient", readRemote("a".repeat(143)))
        assertEquals(1, dst.files.size)
        assertEquals(1, run(outcome.runId).errors)
    }

    private companion object {
        const val PASSWORD = "un mot de passe à moi"
        val KEYS = HashMap<String, CryptKeys>()

        /** Taille chiffrée des fichiers du test des fichiers abîmés, pour les retrouver sans leur nom. */
        val ENCRYPTED = mapOf("abime.txt" to 32 + 16 + 15, "coupe.bin" to 32 + 2 * 16 + 100_000)
    }
}
