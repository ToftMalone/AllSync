package com.allsync.storage.local

import com.allsync.storage.StorageClient
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.contract.StorageClientContract
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.net.URI
import java.nio.file.AccessMode
import java.nio.file.CopyOption
import java.nio.file.DirectoryIteratorException
import java.nio.file.DirectoryStream
import java.nio.file.FileStore
import java.nio.file.FileSystem
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.OpenOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.FileAttributeView
import java.nio.file.spi.FileSystemProvider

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
        val (names, skipped) = client.list("/").partition { it.skipped == null }.let { (a, b) -> a.associateBy { it.name } to b }
        assertEquals(setOf("boucle", "casse"), skipped.map { it.name }.toSet()) // signalés, pas « absents »
        assertEquals(setOf("vrai.txt", "dir", "lien.txt"), names.keys)
        assertEquals(7L, names.getValue("lien.txt").size)
    }

    @Test
    fun aFolderThatOpensButCannotBeReadIsAStorageError() {
        // Le dossier s'ouvre, puis la lecture de son contenu échoue : Java enveloppe alors l'erreur dans une autre.
        for ((cause, check) in listOf<Pair<java.io.IOException, (StorageError) -> Boolean>>(
            java.nio.file.AccessDeniedException("x") to { it is StorageError.AccessDenied },
            java.io.IOException("I/O error") to { it is StorageError.Io },
        )) {
            val broken = object : File(root.path) {
                override fun toPath(): Path = brokenFolder(super.toPath(), cause)
            }
            val e = runCatching { runBlocking { LocalStorageClient(broken) { true }.list("/") } }.exceptionOrNull()
            assertTrue("$e", e is StorageException && check(e.error))
        }
    }

    /** [real], dont le contenu ne se lit pas : [cause] dès le premier élément. */
    private fun brokenFolder(real: Path, cause: java.io.IOException): Path {
        val stream = object : DirectoryStream<Path> {
            override fun iterator() = object : MutableIterator<Path> {
                override fun hasNext(): Boolean = throw DirectoryIteratorException(cause)
                override fun next(): Path = throw NoSuchElementException()
                override fun remove() = Unit
            }
            override fun close() = Unit
        }
        val provider = BrokenProvider(real, stream)
        val fs = object : FileSystem() {
            override fun provider(): FileSystemProvider = provider
            override fun close() = Unit
            override fun isOpen() = true
            override fun isReadOnly() = false
            override fun getSeparator() = "/"
            override fun getRootDirectories() = emptyList<Path>()
            override fun getFileStores() = emptyList<FileStore>()
            override fun supportedFileAttributeViews() = emptySet<String>()
            override fun getPath(first: String, vararg more: String): Path = real
            override fun getPathMatcher(syntaxAndPattern: String?) = throw UnsupportedOperationException()
            override fun getUserPrincipalLookupService() = throw UnsupportedOperationException()
            override fun newWatchService() = throw UnsupportedOperationException()
        }
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Path::class.java)) { _, m, args ->
            if (m.name == "getFileSystem") fs else m.invoke(real, *(args ?: emptyArray()))
        } as Path
    }

    private class BrokenProvider(private val real: Path, private val stream: DirectoryStream<Path>) : FileSystemProvider() {
        private val p = real.fileSystem.provider()
        override fun newDirectoryStream(dir: Path, filter: DirectoryStream.Filter<in Path>) = stream
        override fun <A : BasicFileAttributes> readAttributes(path: Path, type: Class<A>, vararg o: LinkOption): A =
            p.readAttributes(real, type, *o)
        override fun getScheme() = "casse"
        override fun newFileSystem(uri: URI, env: Map<String, *>) = throw UnsupportedOperationException()
        override fun getFileSystem(uri: URI) = throw UnsupportedOperationException()
        override fun getPath(uri: URI) = throw UnsupportedOperationException()
        override fun newByteChannel(path: Path, o: Set<OpenOption>, vararg a: FileAttribute<*>) = throw UnsupportedOperationException()
        override fun createDirectory(dir: Path, vararg a: FileAttribute<*>) = throw UnsupportedOperationException()
        override fun delete(path: Path) = throw UnsupportedOperationException()
        override fun copy(a: Path, b: Path, vararg o: CopyOption) = throw UnsupportedOperationException()
        override fun move(a: Path, b: Path, vararg o: CopyOption) = throw UnsupportedOperationException()
        override fun isSameFile(a: Path, b: Path) = a == b
        override fun isHidden(path: Path) = false
        override fun getFileStore(path: Path) = throw UnsupportedOperationException()
        override fun checkAccess(path: Path, vararg m: AccessMode) = Unit
        override fun <V : FileAttributeView> getFileAttributeView(path: Path, t: Class<V>, vararg o: LinkOption): V? = null
        override fun readAttributes(path: Path, a: String, vararg o: LinkOption) = throw UnsupportedOperationException()
        override fun setAttribute(path: Path, a: String, v: Any?, vararg o: LinkOption) = throw UnsupportedOperationException()
    }

    @Test
    fun anEndlessSourceIsCutAtTheAnnouncedLength(): Unit = runBlocking {
        val endless = object : java.io.InputStream() {
            override fun read() = 0
            override fun read(b: ByteArray, off: Int, len: Int) = len
        }
        expect<StorageError.Io> { runBlocking { client.upload("/.x.allsync-part", endless, 1_000_000) } }
        assertTrue(!File(root, ".x.allsync-part").exists())
        // Exactement la taille annoncée : accepté.
        client.upload("/y", java.io.ByteArrayInputStream(ByteArray(1_000_000)), 1_000_000)
        assertEquals(1_000_000L, File(root, "y").length())
    }

    @Test
    fun aFileBiggerThanTheFreeSpaceIsRefusedBeforeWriting(): Unit = runBlocking {
        File(root, "z").writeText("ancien")
        expect<StorageError.NoSpace> {
            runBlocking { client.upload("/z", java.io.ByteArrayInputStream(ByteArray(1)), Long.MAX_VALUE / 2) }
        }
        assertEquals("ancien", File(root, "z").readText())
    }

    @Test
    fun uploadWritesTheExactPathOnly(): Unit = runBlocking {
        put("/x.txt", "x")
        assertEquals(listOf("x.txt"), root.list()!!.toList())
    }
}
