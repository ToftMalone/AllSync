package com.allsync.storage.ftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/** Commandes FTP par fichier copié : chacune attend sa réponse, et chaque LIST ouvre une connexion de données. */
class FtpRoundTripsTest {
    private val server = TestFtpServer()

    @After
    fun stop() = server.close()

    private fun client(list: Boolean = false) = FtpStorageClient(
        Storage(
            id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = server.port,
            username = TestFtpServer.USER, auth = StorageAuth.Password,
        ),
        StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray()),
    ).also { it.forceList = list }

    /** Suite de copyFile pour un nouveau fichier ; renvoie les commandes envoyées pendant la copie. */
    private fun copyOne(c: FtpStorageClient, i: Int): List<String> = runBlocking {
        val from = server.commands.size
        assertNull(c.stat("/Photos/Mai/$i.jpg"))
        c.mkdirs("/Photos/Mai")
        c.upload("/Photos/Mai/.$i.jpg.allsync-part", ByteArrayInputStream(ByteArray(1000)), 1000)
        c.setModified("/Photos/Mai/.$i.jpg.allsync-part", 1_600_000_000_000)
        assertEquals(1000L, c.stat("/Photos/Mai/.$i.jpg.allsync-part")!!.size)
        c.rename("/Photos/Mai/.$i.jpg.allsync-part", "/Photos/Mai/$i.jpg")
        server.commands.subList(from, server.commands.size).toList()
    }

    @Test
    fun `avec MLST - plus de MLST de la source ni de CWD a chaque renommage`() = runBlocking {
        File(server.root, "Photos/Mai").mkdirs()
        val c = client()
        c.testConnection()
        copyOne(c, 0)
        val cmds = copyOne(c, 1)
        // MLST, MLST (mkdirs), PASV/EPSV + STOR, MFMT, MLST, MLST (cible), RNFR, RNTO (avant : + MLST source + CWD).
        assertEquals("commandes : $cmds", 0, cmds.count { it == "CWD" })
        assertEquals("commandes : $cmds", 4, cmds.count { it == "MLST" })
        assertTrue(File(server.root, "Photos/Mai/1.jpg").isFile)
    }

    @Test
    fun `sans MLST - stat d'un fichier par SIZE et MDTM, sans lister le dossier`() = runBlocking {
        File(server.root, "Photos/Mai").mkdirs()
        val c = client(list = true)
        c.testConnection()
        copyOne(c, 0)
        val cmds = copyOne(c, 1)
        // Un seul LIST : le stat du fichier final absent (repli) ; avant, chaque stat listait tout le dossier parent.
        assertTrue("commandes : $cmds", cmds.count { it == "LIST" } <= 3)
        val before = server.commands.size
        val e = c.stat("/Photos/Mai/1.jpg")!!
        assertEquals(1000L, e.size)
        assertEquals(1_600_000_000_000L, e.modifiedAt)
        assertFalse(e.isDirectory)
        val statCmds = server.commands.subList(before, server.commands.size).toList()
        assertEquals(listOf("CWD", "SIZE", "MDTM"), statCmds)
        // Un dossier passe toujours par LIST (CWD réussi d'abord).
        assertTrue(c.stat("/Photos/Mai")!!.isDirectory)
        assertNull(c.stat("/Photos/absent"))
    }

    @Test
    fun `mkdirs - du plus profond, puis seulement les niveaux manquants`() = runBlocking {
        File(server.root, "A/B").mkdirs()
        val c = client()
        c.testConnection()
        val before = server.commands.size
        c.mkdirs("/A/B/C/D")
        assertTrue(File(server.root, "A/B/C/D").isDirectory)
        val cmds = server.commands.subList(before, server.commands.size).toList()
        assertEquals(listOf("MLST", "MLST", "MLST", "MKD", "MKD"), cmds)
        File(server.root, "A/f").writeText("x")
        try {
            c.mkdirs("/A/f/x")
            fail("StorageException attendue")
        } catch (e: StorageException) {
            assertEquals(StorageError.NotADirectory("/A/f"), e.error)
        }
    }

    @Test
    fun `renommer - source absente et cible presente, memes erreurs qu'avant`() = runBlocking {
        File(server.root, "b").writeText("B")
        val c = client()
        try {
            c.rename("/absent", "/b")
            fail()
        } catch (e: StorageException) {
            assertEquals(StorageError.NotFound("/absent"), e.error)
        }
        try {
            c.rename("/absent", "/c")
            fail()
        } catch (e: StorageException) {
            assertEquals(StorageError.NotFound("/absent"), e.error)
        }
        File(server.root, "a").writeText("A")
        try {
            c.rename("/a", "/b")
            fail()
        } catch (e: StorageException) {
            assertEquals(StorageError.AlreadyExists("/b"), e.error)
        }
        assertEquals("B", File(server.root, "b").readText())
    }
}
