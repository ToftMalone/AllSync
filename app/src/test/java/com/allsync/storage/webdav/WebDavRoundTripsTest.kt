package com.allsync.storage.webdav

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

/** Nombre de requêtes WebDAV par fichier : chacune attend sa réponse (sur Nextcloud, PHP et la base à chaque fois). */
class WebDavRoundTripsTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun client() = WebDavStorageClient(
        Storage(
            id = 4, type = StorageType.WEBDAV, name = "Nextcloud", host = "127.0.0.1", port = server.port,
            share = "/remote.php/dav/files/thomas", auth = StorageAuth.None,
        ),
        null,
    )

    private fun code(c: Int) = MockResponse.Builder().code(c).build()

    private fun multistatus(body: String) = MockResponse.Builder().code(207)
        .addHeader("Content-Type", "application/xml; charset=utf-8").body(body).build()

    private fun entry(path: String, dir: Boolean, lastModified: String = "Tue, 14 Nov 2023 22:13:20 GMT") = multistatus(
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas$path</d:href>
<d:propstat><d:prop><d:resourcetype>${if (dir) "<d:collection/>" else ""}</d:resourcetype><d:getcontentlength>1</d:getcontentlength>
<d:getlastmodified>$lastModified</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
    )

    private fun patched(prop: String, status: Int) = multistatus(
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/f</d:href>
<d:propstat><d:prop><d:$prop/></d:prop><d:status>HTTP/1.1 $status X</d:status></d:propstat></d:response></d:multistatus>""",
    )

    private fun methods(n: Int) = (1..n).map { server.takeRequest().method }

    @Test
    fun `date - verifiee une fois, puis une seule requete par fichier`(): Unit = runBlocking {
        val c = client()
        server.enqueue(patched("lastmodified", 200))
        server.enqueue(entry("/a", dir = false)) // relecture : la date a été appliquée
        assertTrue(c.setModified("/a", 1_700_000_000_000))
        assertEquals(listOf("PROPPATCH", "PROPFIND"), methods(2))
        server.enqueue(patched("lastmodified", 200))
        assertTrue(c.setModified("/b", 1_700_000_000_000))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `date - acceptee sans effet par les deux proprietes, plus redemandee`(): Unit = runBlocking {
        val c = client()
        // Apache mod_dav : `lastmodified` gardée comme propriété morte, `getlastmodified` protégée.
        server.enqueue(patched("lastmodified", 200))
        server.enqueue(entry("/a", dir = false, lastModified = "Sat, 19 Dec 2026 10:00:00 GMT"))
        server.enqueue(patched("getlastmodified", 403))
        assertFalse(c.setModified("/a", 1_700_000_000_000))
        assertFalse(c.setModified("/b", 1_700_000_000_000))
        assertEquals(3, server.requestCount)
    }

    @Test
    fun `date - un incident ponctuel ne fait pas abandonner`(): Unit = runBlocking {
        val c = client()
        server.enqueue(code(423))
        server.enqueue(code(423))
        assertFalse(c.setModified("/a", 1_700_000_000_000))
        server.enqueue(patched("lastmodified", 200))
        server.enqueue(entry("/b", dir = false))
        assertTrue(c.setModified("/b", 1_700_000_000_000))
        assertEquals(4, server.requestCount)
    }

    @Test
    fun `renommer un fichier qu'on vient d'envoyer - MOVE seul`(): Unit = runBlocking {
        val c = client()
        server.enqueue(code(201))
        c.upload("/.a.allsync-part", ByteArrayInputStream(byteArrayOf(1)), 1)
        server.enqueue(code(201))
        c.rename("/.a.allsync-part", "/a")
        assertEquals(listOf("PUT", "MOVE"), methods(2))
        // Ensuite, /a n'est plus un envoi connu : relu avant d'être déplacé.
        server.enqueue(entry("/a", dir = false))
        server.enqueue(code(201))
        c.rename("/a", "/b")
        assertEquals(listOf("PROPFIND", "MOVE"), methods(2))
        // Envoi disparu entre-temps : 404 du MOVE.
        server.enqueue(code(201))
        c.upload("/.c.allsync-part", ByteArrayInputStream(byteArrayOf(1)), 1)
        server.enqueue(code(404))
        try {
            c.rename("/.c.allsync-part", "/c")
            fail("StorageException attendue")
        } catch (e: StorageException) {
            assertEquals(StorageError.NotFound("/.c.allsync-part"), e.error)
        }
    }

    @Test
    fun `mkdirs - du plus profond vers la racine`(): Unit = runBlocking {
        val c = client()
        // Existe déjà : une requête.
        server.enqueue(entry("/A/B/C/D", dir = true))
        c.mkdirs("/A/B/C/D")
        assertEquals(1, server.requestCount)
        // /A/B existe, C et D à créer : PROPFIND D, C, B puis MKCOL C, D (avant : A, B, C, D puis MKCOL C, D, +1).
        server.enqueue(code(404))
        server.enqueue(code(404))
        server.enqueue(entry("/A/B", dir = true))
        server.enqueue(code(201))
        server.enqueue(code(201))
        c.mkdirs("/A/B/C/D")
        server.takeRequest()
        val reqs = (1..5).map { server.takeRequest() }
        assertEquals(listOf("PROPFIND", "PROPFIND", "PROPFIND", "MKCOL", "MKCOL"), reqs.map { it.method })
        assertEquals("/remote.php/dav/files/thomas/A/B/C/", reqs[3].url.encodedPath)
        assertEquals("/remote.php/dav/files/thomas/A/B/C/D/", reqs[4].url.encodedPath)
    }
}
