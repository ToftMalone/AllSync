package com.allsync.storage.local

import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.contract.StorageClientContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class LocalStorageClientTest : StorageClientContract() {
    private lateinit var root: File
    private var access = true

    override fun newClient(): StorageClient {
        root = Files.createTempDirectory("allsync-local").toFile()
        return LocalStorageClient(root) { access }
    }

    override fun cleanup() {
        root.deleteRecursively()
    }

    @Test
    fun capabilitiesMatchTheSpec() {
        val c = client.capabilities
        assertTrue(c.atomicReplace && c.resumeWrite && c.caseInsensitive && c.setModified)
        assertEquals(2_000L, c.mtimeToleranceMs)
    }

    @Test
    fun everyOperationChecksAllFilesAccess() {
        access = false
        expect<StorageError.AllFilesAccessMissing> { runBlocking { client.stat("/") } }
        expect<StorageError.AllFilesAccessMissing> { runBlocking { client.testConnection() } }
        access = true
        runBlocking { assertNotNull(client.stat("/")) }
    }

    @Test
    fun reportsSpace(): Unit = runBlocking {
        val s = client.testConnection().space!!
        assertTrue(s.freeBytes > 0 && s.totalBytes!! >= s.freeBytes)
        assertNotNull(client.space("/pas/encore/cree"))
    }

    @Test
    fun ignoresDirectorySymlinksButFollowsFileSymlinks(): Unit = runBlocking {
        put("/vrai.txt", "contenu")
        Files.createDirectory(File(root, "dir").toPath())
        Files.createSymbolicLink(File(root, "lien.txt").toPath(), File(root, "vrai.txt").toPath())
        Files.createSymbolicLink(File(root, "boucle").toPath(), root.toPath())
        Files.createSymbolicLink(File(root, "casse").toPath(), File(root, "nulle-part").toPath())
        val names = client.list("/").associateBy { it.name }
        assertEquals(setOf("vrai.txt", "dir", "lien.txt"), names.keys)
        assertEquals(7L, names.getValue("lien.txt").size)
    }

    @Test
    fun uploadWritesTheExactPathOnly(): Unit = runBlocking {
        put("/x.txt", "x")
        assertEquals(listOf("x.txt"), root.list()!!.toList())
    }
}
