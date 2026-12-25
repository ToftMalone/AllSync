package com.allsync.storage.webdav

import com.allsync.data.model.FileErrorKind
import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.storage.tls.TestCertificates
import com.allsync.sync.DefaultSyncEngine
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream

/** Réponses de serveurs réelles (Nextcloud, Apache mod_dav) rejouées par MockWebServer. */
class WebDavScriptedTest {
    private lateinit var server: MockWebServer

    @Before
    fun start() {
        server = MockWebServer()
        server.start()
    }

    /** Remplace le serveur par un serveur HTTPS (certificat auto-signé de test). */
    private fun startHttps(keystore: java.io.File = TestCertificates.keystore) {
        server.close()
        server = MockWebServer()
        server.useHttps(TestCertificates.serverContext(keystore).socketFactory)
        server.start()
    }

    @After
    fun stop() = server.close()

    private fun storage(secure: Boolean = false, pinned: String? = null, auth: StorageAuth = StorageAuth.Password) = Storage(
        id = 4, type = StorageType.WEBDAV, name = "Nextcloud", host = "127.0.0.1", port = server.port,
        username = "thomas", share = "/remote.php/dav/files/thomas", secure = secure, auth = auth, pinnedFingerprint = pinned,
    )

    private fun client(secure: Boolean = false, pinned: String? = null) =
        WebDavStorageClient(storage(secure, pinned), StorageSecret.Password("secret".toCharArray()))

    /** Sans authentification : pas de PROPFIND préalable avant un PUT. */
    private fun anonymous() = WebDavStorageClient(storage(auth = StorageAuth.None), null)

    private fun multistatus(body: String) = MockResponse.Builder().code(207)
        .addHeader("Content-Type", "application/xml; charset=utf-8").body(body).build()

    private fun code(c: Int) = MockResponse.Builder().code(c).build()

    private inline fun <reified E : StorageError> expect(block: () -> Unit): E {
        try {
            block()
        } catch (e: StorageException) {
            if (e.error is E) return e.error
            fail("Attendu ${E::class.simpleName}, reçu ${e.error}")
        }
        fail("Aucune erreur")
        throw AssertionError()
    }

    private val nextcloudListing = """<?xml version="1.0"?>
<d:multistatus xmlns:d="DAV:" xmlns:s="http://sabredav.org/ns" xmlns:oc="http://owncloud.org/ns" xmlns:nc="http://nextcloud.org/ns">
 <d:response><d:href>/remote.php/dav/files/thomas/Photos/</d:href>
  <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getlastmodified>Sat, 19 Dec 2026 10:00:00 GMT</d:getlastmodified><d:getetag>&quot;abc&quot;</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
  <d:propstat><d:prop><d:getcontentlength/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
 </d:response>
 <d:response><d:href>/remote.php/dav/files/thomas/Photos/%C3%89t%C3%A9%202026/</d:href>
  <d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:getlastmodified>Sat, 19 Dec 2026 10:00:00 GMT</d:getlastmodified></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
 </d:response>
 <d:response><d:href>http://127.0.0.1/remote.php/dav/files/thomas/Photos/IMG%201%2B2.jpg</d:href>
  <d:propstat><d:prop><d:resourcetype/><d:getcontentlength>2048</d:getcontentlength><d:getlastmodified>Sun, 20 Dec 2026 08:30:15 GMT</d:getlastmodified><d:getetag>"e1"</d:getetag></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>
 </d:response>
</d:multistatus>"""

    @Test
    fun parsesANextcloudListing(): Unit = runBlocking {
        server.enqueue(multistatus(nextcloudListing))
        val entries = client().list("/Photos").associateBy { it.path }
        assertEquals(setOf("/Photos/Été 2026", "/Photos/IMG 1+2.jpg"), entries.keys)
        assertTrue(entries.getValue("/Photos/Été 2026").isDirectory)
        val img = entries.getValue("/Photos/IMG 1+2.jpg")
        assertEquals(2048L, img.size)
        assertEquals(1_797_755_415_000L, img.modifiedAt) // 20/12/2026 08:30:15 UTC
        assertEquals("\"e1\"", img.etag)
        val req = server.takeRequest()
        assertEquals("PROPFIND", req.method)
        assertEquals("1", req.headers["Depth"])
        assertEquals("/remote.php/dav/files/thomas/Photos/", req.target)
    }

    @Test
    fun encodesPathSegments(): Unit = runBlocking {
        server.enqueue(code(404))
        assertNull(client().stat("/Été 2026/a#b?c%.txt"))
        assertEquals("/remote.php/dav/files/thomas/%C3%89t%C3%A9%202026/a%23b%3Fc%25.txt", server.takeRequest().target)
    }

    @Test
    fun digestAuthenticationThenPreemptive(): Unit = runBlocking {
        val challenge = MockResponse.Builder().code(401)
            .addHeader("WWW-Authenticate", "Basic realm=\"x\"")
            .addHeader("WWW-Authenticate", "Digest realm=\"dav\", nonce=\"n0nce\", qop=\"auth\", algorithm=MD5, opaque=\"op\"")
            .build()
        server.enqueue(challenge)
        server.enqueue(code(404))
        server.enqueue(code(201))
        val c = client()
        assertNull(c.stat("/x.txt"))
        c.upload("/x.txt", ByteArrayInputStream("abc".toByteArray()), 3)
        assertNull(server.takeRequest().headers["Authorization"])
        val second = server.takeRequest().headers["Authorization"]!!
        assertTrue(second, second.startsWith("Digest ") && "username=\"thomas\"" in second && "nc=00000001" in second && "opaque=\"op\"" in second)
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertTrue(put.headers["Authorization"]!!.contains("nc=00000002"))
        assertEquals("abc", put.body!!.utf8())
    }

    @Test
    fun noFallbackFromDigestToBasicOverHttp(): Unit = runBlocking {
        server.enqueue(
            MockResponse.Builder().code(401)
                .addHeader("WWW-Authenticate", "Digest realm=\"dav\", nonce=\"n0nce\", qop=\"auth\", algorithm=MD5").build(),
        )
        server.enqueue(code(404))
        val c = client()
        assertNull(c.stat("/x.txt"))
        // Un intermédiaire répond ensuite « Basic » pour obtenir le mot de passe en clair.
        repeat(3) { server.enqueue(MockResponse.Builder().code(401).addHeader("WWW-Authenticate", "Basic realm=\"x\"").build()) }
        expect<StorageError.AuthFailed> { runBlocking { c.stat("/y.txt") } }
        val sent = (1..server.requestCount).map { server.takeRequest().headers["Authorization"].orEmpty() }
        assertTrue(sent.toString(), sent.none { it.startsWith("Basic ") })
    }

    @Test
    fun basicIsSentPreemptivelyBeforeAStreamedPut(): Unit = runBlocking {
        server.enqueue(MockResponse.Builder().code(401).addHeader("WWW-Authenticate", "Basic realm=\"x\"").build())
        server.enqueue(multistatus(nextcloudListing)) // PROPFIND du dossier parent, juste pour s'authentifier
        server.enqueue(code(201))
        client().upload("/Photos/.a.jpg.allsync-part", ByteArrayInputStream(ByteArray(10)), 10)
        server.takeRequest()
        server.takeRequest()
        val put = server.takeRequest()
        assertEquals("PUT", put.method)
        assertTrue(put.headers["Authorization"]!!.startsWith("Basic "))
    }

    @Test
    fun rejectedPasswordIsAuthFailed() {
        repeat(3) { server.enqueue(MockResponse.Builder().code(401).addHeader("WWW-Authenticate", "Basic realm=\"x\"").build()) }
        expect<StorageError.AuthFailed> { runBlocking { client().testConnection() } }
    }

    @Test
    fun noPasswordIsSecretMissing() {
        val c = WebDavStorageClient(storage(), null)
        expect<StorageError.SecretMissing> { runBlocking { c.stat("/") } }
    }

    @Test
    fun moveSendsDestinationAndOverwrite(): Unit = runBlocking {
        val file = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/.a.allsync-part</d:href>
<d:propstat><d:prop><d:resourcetype/><d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        server.enqueue(multistatus(file)) // stat(from)
        server.enqueue(code(412))
        val c = client()
        expect<StorageError.AlreadyExists> { runBlocking { c.rename("/.a.allsync-part", "/a b.txt") } }
        server.takeRequest()
        val move = server.takeRequest()
        assertEquals("MOVE", move.method)
        assertEquals("F", move.headers["Overwrite"])
        assertEquals("http://127.0.0.1:${server.port}/remote.php/dav/files/thomas/a%20b.txt", move.headers["Destination"])

        server.enqueue(multistatus(file)) // stat(from)
        server.enqueue(multistatus(file.replace(".a.allsync-part", "a%20b.txt"))) // stat(to) : un fichier
        server.enqueue(code(204))
        c.rename("/.a.allsync-part", "/a b.txt", replace = true)
        server.takeRequest(); server.takeRequest()
        assertEquals("T", server.takeRequest().headers["Overwrite"])
    }

    @Test
    fun deleteRefusesANonEmptyCollection(): Unit = runBlocking {
        val dir = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/Photos/</d:href>
<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>"""
        server.enqueue(multistatus(dir))
        server.enqueue(multistatus(nextcloudListing))
        expect<StorageError.DirectoryNotEmpty> { runBlocking { client().delete("/Photos") } }
        assertEquals(2, server.requestCount) // jamais de DELETE envoyé
    }

    @Test
    fun httpStatusesMapToStorageErrors() {
        server.enqueue(code(507))
        expect<StorageError.NoSpace> { runBlocking { anonymous().upload("/x", ByteArrayInputStream(ByteArray(1)), 1) } }
        server.enqueue(code(409))
        expect<StorageError.NotFound> { runBlocking { anonymous().upload("/absent/x", ByteArrayInputStream(ByteArray(1)), 1) } }
        server.enqueue(code(423))
        expect<StorageError.Busy> { runBlocking { anonymous().upload("/x", ByteArrayInputStream(ByteArray(1)), 1) } }
        server.enqueue(code(403))
        expect<StorageError.AccessDenied> { runBlocking { anonymous().openRead("/x") } }
        server.enqueue(code(404))
        expect<StorageError.ShareNotFound> { runBlocking { client().testConnection() } }
        expect<StorageError.Unsupported> { runBlocking { anonymous().upload("/x", ByteArrayInputStream(ByteArray(1)), append = true) } }
    }

    @Test
    fun tooLargeForTheServerIsNotRetriedNorShownAsANetworkError() {
        server.enqueue(code(413))
        val e: StorageError = expect<StorageError.TooLarge> { runBlocking { anonymous().upload("/x", ByteArrayInputStream(ByteArray(1)), 1) } }
        assertFalse(e.transient || e.connectionLevel)
        assertEquals(FileErrorKind.TooLarge, DefaultSyncEngine.kindOf(e))
    }

    @Test
    fun undecodableNamesAreReportedOneByOne(): Unit = runBlocking {
        fun file(name: String) = "<d:response><d:href>/remote.php/dav/files/thomas/$name</d:href><d:propstat><d:prop><d:resourcetype/>" +
            "<d:getcontentlength>1</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
        // « café » et « cafè » en Latin-1, le premier aussi en UTF-8, et un vrai caractère U+FFFD.
        server.enqueue(
            multistatus(
                "<?xml version=\"1.0\"?><d:multistatus xmlns:d=\"DAV:\">" + file("caf%E9.jpg") + file("caf%E8.jpg") +
                    file("caf%C3%A9.jpg") + file("a%ef%bf%bd.jpg") + "</d:multistatus>",
            ),
        )
        val l = anonymous().list("/")
        assertEquals(listOf("/café.jpg", "/a\uFFFD.jpg"), l.filter { it.skipped == null }.map { it.path })
        assertEquals(2, l.count { it.skipped == SkippedEntry.UndecodableName })
    }

    @Test
    fun rangeIsUsedToResumeAndIgnoredRangeIsSkipped(): Unit = runBlocking {
        server.enqueue(MockResponse.Builder().code(206).body("6789").build())
        assertEquals("6789", client().openRead("/f", 6).use { it.readBytes().decodeToString() })
        assertEquals("bytes=6-", server.takeRequest().headers["Range"])
        server.enqueue(MockResponse.Builder().code(200).body("0123456789").build())
        assertEquals("6789", client().openRead("/f", 6).use { it.readBytes().decodeToString() })
    }

    @Test
    fun quotaGivesSpace(): Unit = runBlocking {
        server.enqueue(
            multistatus(
                """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/</d:href>
<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:quota-available-bytes>1000</d:quota-available-bytes><d:quota-used-bytes>3000</d:quota-used-bytes></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
            ),
        )
        val info = client().testConnection()
        assertEquals(1000L, info.space!!.freeBytes)
        assertEquals(4000L, info.space.totalBytes)
    }

    @Test
    fun unlimitedNextcloudQuotaIsUnknown(): Unit = runBlocking {
        server.enqueue(
            multistatus(
                """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/</d:href>
<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype><d:quota-available-bytes>-3</d:quota-available-bytes></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
            ),
        )
        assertNull(client().space("/"))
    }

    @Test
    fun setModifiedIsVerifiedAndFalseWhenRefused(): Unit = runBlocking {
        val refused = """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/f</d:href>
<d:propstat><d:prop><d:lastmodified/></d:prop><d:status>HTTP/1.1 403 Forbidden</d:status></d:propstat></d:response></d:multistatus>"""
        server.enqueue(multistatus(refused))
        server.enqueue(multistatus(refused.replace("lastmodified", "getlastmodified")))
        assertFalse(client().setModified("/f", 1_700_000_000_000))
        val body = server.takeRequest().body!!.utf8()
        assertTrue(body, "<d:lastmodified>1700000000</d:lastmodified>" in body)
        assertTrue("Tue, 14 Nov 2023 22:13:20 GMT" in server.takeRequest().body!!.utf8())
    }

    @Test
    fun selfSignedHttpsNeedsTheFingerprint() {
        startHttps()
        server.enqueue(code(207))
        val e = expect<StorageError.FingerprintUnknown> { runBlocking { client(secure = true).testConnection() } }
        assertEquals(TestCertificates.fingerprint(), e.fingerprint)
        val other = TestCertificates.fingerprint(TestCertificates.otherKeystore)
        expect<StorageError.FingerprintChanged> { runBlocking { client(secure = true, pinned = other).testConnection() } }
    }

    @Test
    fun pinnedHttpsWorks(): Unit = runBlocking {
        startHttps()
        server.enqueue(
            multistatus(
                """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:"><d:response><d:href>/remote.php/dav/files/thomas/</d:href>
<d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response></d:multistatus>""",
            ),
        )
        val pin = TestCertificates.fingerprint().lowercase().replace(":", "") // forme saisie à la main
        val info = client(secure = true, pinned = pin).testConnection()
        assertEquals(TestCertificates.fingerprint(), info.fingerprint)
    }

    @Test
    fun pinnedCertificateWithoutAValidNameIsAccepted(): Unit = runBlocking {
        startHttps(TestCertificates.noNameKeystore)
        server.enqueue(code(404))
        val pin = TestCertificates.fingerprint(TestCertificates.noNameKeystore)
        assertNull(client(secure = true, pinned = pin).stat("/x"))
    }

    @Test
    fun nextcloudUrlHelpers() {
        val p = WebDavUrl.parse("cloud.maison.lan:8443/remote.php/dav/files/thom%C3%A1s/")!!
        assertEquals(WebDavUrl.Parts(true, "cloud.maison.lan", 8443, "/remote.php/dav/files/thomás"), p)
        assertEquals(WebDavUrl.Parts(false, "192.168.1.20", 80, "/"), WebDavUrl.parse("http://192.168.1.20"))
        assertTrue(WebDavUrl.isNextcloud("/remote.php/dav/files/x"))
    }
}
