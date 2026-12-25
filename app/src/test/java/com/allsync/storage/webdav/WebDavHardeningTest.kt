package com.allsync.storage.webdav

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.xml.sax.SAXException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.xml.parsers.SAXParserFactory

/** Serveurs hostiles, mal réglés ou inhabituels : listes incomplètes, redirections, Digest, limites. */
class WebDavHardeningTest {
    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null

    @Before
    fun start() {
        server = MockWebServer().also { it.start() }
        other = MockWebServer().also { it.start() }
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
        DigestMemory.forget(ID)
    }

    @After
    fun stop() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        server.close()
        other.close()
    }

    private fun client(user: String? = null) = WebDavStorageClient(
        Storage(
            id = ID, type = StorageType.WEBDAV, name = "NAS", host = "127.0.0.1", port = server.port, share = "/dav",
            username = user, auth = if (user == null) StorageAuth.None else StorageAuth.Password,
        ),
        user?.let { StorageSecret.Password("secret".toCharArray()) },
    )

    private fun code(c: Int, vararg headers: Pair<String, String>) =
        MockResponse.Builder().code(c).apply { headers.forEach { (k, v) -> addHeader(k, v) } }.build()

    private fun multistatus(vararg responses: String) = MockResponse.Builder().code(207)
        .addHeader("Content-Type", "application/xml; charset=utf-8")
        .body("""<?xml version="1.0"?><d:multistatus xmlns:d="DAV:">${responses.joinToString("")}</d:multistatus>""").build()

    private fun file(href: String, size: Long = 1) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype/><d:getcontentlength>$size</d:getcontentlength>" +
            "</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"

    private fun dir(href: String) =
        "<d:response><d:href>$href</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>" +
            "<d:status>HTTP/1.1 200 OK</d:status></d:propstat><d:propstat><d:prop><d:getcontentlength/></d:prop>" +
            "<d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"

    private fun status(href: String, status: Int) =
        "<d:response><d:href>$href</d:href><d:status>HTTP/1.1 $status X</d:status></d:response>"

    private inline fun <reified E : StorageError> expect(crossinline block: suspend () -> Unit): E {
        try {
            runBlocking { block() }
        } catch (e: StorageException) {
            if (e.error is E) return e.error as E
            fail("Attendu ${E::class.simpleName}, reçu ${e.error}")
        }
        fail("Aucune erreur")
        throw AssertionError()
    }

    /** Requêtes reçues depuis le dernier appel. */
    private fun MockWebServer.requests() = generateSequence { takeRequest(0, TimeUnit.MILLISECONDS) }.toList()
    private fun MockWebServer.lines() = requests().map { "${it.method} ${it.target}" }

    // -- listes --

    @Test
    fun `liste - un element illisible fait echouer la liste`() {
        val folder = dir("/dav/d/")
        for (bad in listOf(
            status("/dav/d/b.txt", 500),
            status("/dav/d/b.txt", 403),
            file("/strip/d/b.txt"),
            file("/dav/ailleurs/b.txt"),
            file("/dav/d/a%2Fb.txt"),
            file(""),
            dir("/dav/d/sub/").replaceFirst("200 OK", "500 X"),
            "<d:response><d:href>/dav/d/sub</d:href></d:response>",
        )) {
            server.enqueue(multistatus(folder, file("/dav/d/a.txt"), bad))
            expect<StorageError.Protocol> { client().list("/d") }
        }
        server.enqueue(multistatus())
        expect<StorageError.Protocol> { client().list("/d") }
    }

    @Test
    fun `liste - reponses normales acceptees`(): Unit = runBlocking {
        server.enqueue(
            multistatus(
                dir("http://interne:8080/dav/d/"), file("http://interne:8080/dav/d/a.txt"), dir("/dav/d/s/"),
                status("/dav/d/disparu.txt", 404),
                file("/dav/d/sans-type.txt", 5).replace("<d:resourcetype/>", ""),
            ),
        )
        assertEquals(listOf("/d/a.txt", "/d/s", "/d/sans-type.txt"), client().list("/d").map { it.path })
        server.enqueue(multistatus(dir("/dav/d/")))
        assertTrue(client().list("/d").isEmpty())
    }

    @Test
    fun `stat - une erreur n'est pas une absence`() {
        server.enqueue(multistatus(status("/dav/f", 403)))
        expect<StorageError.AccessDenied> { client().stat("/f") }
        server.enqueue(multistatus(dir("/dav/f").replaceFirst("200 OK", "403 X")))
        expect<StorageError.Protocol> { client().stat("/f") }
    }

    @Test
    fun `suppression - un enfant annonce, quel qu'il soit, protege le dossier`() {
        for (child in listOf(status("/dav/d/x", 500), file("/dav/d/a%2Fb"), file("/strip/d/a.txt"), file(""))) {
            server.enqueue(multistatus(dir("/dav/d/")))
            server.enqueue(multistatus(dir("/dav/d/"), child))
            expect<StorageError.DirectoryNotEmpty> { client().delete("/d") }
        }
        server.enqueue(multistatus(dir("/strip/d/")))
        server.enqueue(multistatus(dir("/strip/d/"), file("/strip/d/a.txt")))
        expect<StorageError.Protocol> { client().delete("/d") }
        assertFalse(server.requests().any { it.method == "DELETE" })
        runBlocking {
            server.enqueue(multistatus(dir("/dav/d/")))
            server.enqueue(multistatus(dir("/dav/d/")))
            server.enqueue(code(204))
            client().delete("/d")
        }
        assertEquals("DELETE", server.requests().last().method)
    }

    @Test
    fun `antislash - reste un caractere du nom`(): Unit = runBlocking {
        val c = client()
        server.enqueue(multistatus(dir("/dav/bs/"), file("/dav/bs/x%5Cy.txt"), file("/dav/bs/brut\\z.txt")))
        assertEquals(listOf("/bs/x\\y.txt", "/bs/brut\\z.txt"), c.list("/bs").map { it.path })
        server.enqueue(multistatus(file("/dav/bs/x%5Cy.txt")))
        server.enqueue(code(201))
        c.rename("/bs/x\\y.txt", "/bs/n\\m.txt")
        val r = server.requests()
        assertEquals("/dav/bs/x%5Cy.txt", r[1].target)
        assertEquals("/dav/bs/x%5Cy.txt", r[2].target)
        assertTrue(r[2].headers["Destination"]!!.endsWith("/dav/bs/n%5Cm.txt"))
    }

    // -- redirections --

    @Test
    fun `redirection - une ecriture n'est jamais rejouee en GET`() {
        val to = other.url("/dav/f").toString()
        for (status in listOf(301, 302, 303, 307, 308)) {
            server.enqueue(code(status, "Location" to to))
            val e = expect<StorageError.Protocol> { client().upload("/f", ByteArrayInputStream(ByteArray(3)), 3) }
            assertEquals(to, e.redirect)
            server.enqueue(multistatus(file("/dav/f")))
            server.enqueue(code(status, "Location" to "/dav/g"))
            expect<StorageError.Protocol> { client().delete("/f") }
            server.enqueue(multistatus(file("/dav/f")))
            server.enqueue(code(status, "Location" to "/dav/g"))
            expect<StorageError.Protocol> { client().rename("/f", "/h") }
            // MKCOL : le dossier est relu, il n'existe toujours pas.
            server.enqueue(code(404))
            server.enqueue(code(status, "Location" to to))
            server.enqueue(code(404))
            expect<StorageError.Protocol> { client().mkdirs("/n") }
        }
        assertFalse(server.requests().any { it.method == "GET" })
        assertEquals(0, other.requestCount)
    }

    @Test
    fun `redirection - le slash final d'un dossier est suivi, sur notre serveur`(): Unit = runBlocking {
        server.enqueue(code(301, "Location" to other.url("/dav/Photos/").toString()))
        server.enqueue(multistatus(dir("/dav/Photos/")))
        assertTrue(client().stat("/Photos")!!.isDirectory)
        assertEquals(listOf("PROPFIND /dav/Photos", "PROPFIND /dav/Photos/"), server.lines())
        assertEquals(0, other.requestCount)
    }

    @Test
    fun `redirection - le test dit ou va l'adresse, et le mot de passe n'y va pas`() {
        server.enqueue(code(307, "Location" to other.url("/dav/?jeton=x").toString()))
        val e = expect<StorageError.Protocol> { client("tom").testConnection() }
        assertEquals(other.url("/dav/").toString(), e.redirect)
        assertEquals(0, other.requestCount)
    }

    @Test
    fun `redirection - une lecture suivie ailleurs part sans identifiants, meme demandes`(): Unit = runBlocking {
        val c = client("tom")
        server.enqueue(code(401, "WWW-Authenticate" to "Basic realm=\"x\""))
        server.enqueue(code(302, "Location" to other.url("/f?sig=1").toString()))
        other.enqueue(code(401, "WWW-Authenticate" to "Basic realm=\"x\""))
        expect<StorageError.AuthFailed> { c.openRead("/f") }
        val req = other.requests().single()
        assertNull(req.headers["Authorization"])
        server.enqueue(code(302, "Location" to other.url("/f?sig=1").toString()))
        other.enqueue(MockResponse.Builder().code(200).body("ok").build())
        assertEquals("ok", c.openRead("/f").use { it.readBytes().decodeToString() })
        assertNull(other.takeRequest().headers["Authorization"])
    }

    @Test
    fun `redirection - une boucle s'arrete`() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = code(302, "Location" to "/dav/f")
        }
        expect<StorageError.Protocol> { client().openRead("/f") }
        assertEquals(6, server.requestCount)
    }

    // -- authentification --

    @Test
    fun `digest - nom et royaume accentues`(): Unit = runBlocking {
        server.enqueue(
            MockResponse.Builder().code(401).setHeaders("Digest realm=\"Médiathèque\", nonce=\"abc\", qop=\"auth\"").build(),
        )
        server.enqueue(code(404))
        server.enqueue(code(404))
        val c = client("jérôme")
        assertNull(c.stat("/a"))
        assertNull(c.stat("/b"))
        val sent = server.requests().drop(1).map { it.headers["Authorization"]!! }
        assertEquals(2, sent.size)
        sent.forEach { assertTrue(it, "username=\"jérôme\"" in it && "realm=\"Médiathèque\"" in it) }
        assertTrue(uncaught.toString(), uncaught.isEmpty())
    }

    private fun MockResponse.Builder.setHeaders(challenge: String) = apply {
        headers(okhttp3.Headers.Builder().addUnsafeNonAscii("WWW-Authenticate", challenge).add("Content-Length", "0").build())
    }

    @Test
    fun `digest - pas de repli vers Basic en clair avec un nouveau client`() {
        server.enqueue(code(401, "WWW-Authenticate" to "Digest realm=\"dav\", nonce=\"n\", qop=\"auth\""))
        server.enqueue(code(404))
        runBlocking { client("tom").stat("/a") }
        server.enqueue(code(401, "WWW-Authenticate" to "Basic realm=\"x\""))
        expect<StorageError.AuthFailed> { client("tom").stat("/a") }
        assertTrue(server.requests().none { it.headers["Authorization"].orEmpty().startsWith("Basic") })
        // Test demandé par l'utilisateur : le serveur a pu vraiment changer.
        DigestMemory.forget(ID)
        server.enqueue(code(401, "WWW-Authenticate" to "Basic realm=\"x\""))
        server.enqueue(code(404))
        assertNull(runBlocking { client("tom").stat("/a") })
    }

    // -- transferts --

    @Test
    fun `envoi - arret pendant une pause sans exception perdue`(): Unit = runBlocking {
        server.enqueue(code(201))
        val paused = MutableStateFlow(false)
        val up = async(Dispatchers.IO) {
            val job = coroutineContext[Job]!!
            // Comme TransferInputStream : en pause, la lecture attend ; à l'arrêt, elle lance CancellationException.
            val input = object : ByteArrayInputStream(ByteArray(8 shl 20)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (pos > 1_500_000) paused.value = true
                    while (paused.value) {
                        if (!job.isActive) throw CancellationException("arrêt")
                        Thread.sleep(100)
                    }
                    return super.read(b, off, len)
                }
            }
            client().upload("/gros", input, 8L shl 20)
        }
        while (!paused.value) delay(10)
        up.cancelAndJoin()
        delay(500) // le fil d'OkHttp se réveille
        assertTrue(uncaught.toString(), uncaught.isEmpty())
        assertTrue(up.isCancelled)
    }

    @Test
    fun `envoi - une exception de la source ressort telle quelle`() {
        server.enqueue(code(201))
        val source = object : java.io.InputStream() {
            override fun read(): Int = throw IllegalStateException("source")
        }
        try {
            runBlocking { client().upload("/f", source, 10) }
            fail("exception attendue")
        } catch (e: IllegalStateException) {
            assertEquals("source", e.message)
        }
        assertTrue(uncaught.toString(), uncaught.isEmpty())
    }

    @Test
    fun `lecture - un fichier gz arrive tel qu'il est stocke`(): Unit = runBlocking {
        val gz = gzip(ByteArray(5_000))
        server.enqueue(MockResponse.Builder().code(200).addHeader("Content-Encoding", "gzip").body(Buffer().write(gz)).build())
        assertTrue(gz.contentEquals(client().openRead("/b.sql.gz").use { it.readBytes() }))
        assertEquals("identity", server.takeRequest().headers["Accept-Encoding"])
    }

    private fun gzip(b: ByteArray) = ByteArrayOutputStream().also { o -> GZIPOutputStream(o).use { it.write(b) } }.toByteArray()

    @Test
    fun `delai de reponse d'un envoi`() {
        assertNull(WebDavStorageClient.responseTimeoutSeconds("PROPFIND", 0))
        assertEquals(300, WebDavStorageClient.responseTimeoutSeconds("PUT", -1))
        assertEquals(600, WebDavStorageClient.responseTimeoutSeconds("PUT", 6_000_000_000))
        assertEquals(1_800, WebDavStorageClient.responseTimeoutSeconds("PUT", Long.MAX_VALUE))
    }

    // -- MOVE derrière un proxy --

    @Test
    fun `deplacement - 502 puis Destination sans hote, retenu ensuite`(): Unit = runBlocking {
        val c = client()
        server.enqueue(multistatus(file("/dav/a")))
        server.enqueue(code(502))
        server.enqueue(multistatus(file("/dav/a"))) // toujours là
        server.enqueue(code(201))
        c.rename("/a", "/b c")
        server.enqueue(multistatus(file("/dav/d")))
        server.enqueue(code(201))
        c.rename("/d", "/e")
        val moves = server.requests().filter { it.method == "MOVE" }.map { it.headers["Destination"] }
        assertEquals(listOf("http://127.0.0.1:${server.port}/dav/b%20c", "/dav/b%20c", "/dav/e"), moves)
    }

    @Test
    fun `deplacement - 502 alors qu'il a eu lieu`(): Unit = runBlocking {
        server.enqueue(multistatus(file("/dav/a", 7)))
        server.enqueue(code(502))
        server.enqueue(code(404))
        server.enqueue(multistatus(file("/dav/b", 7)))
        client().rename("/a", "/b")
        assertEquals(1, server.requests().count { it.method == "MOVE" })
    }

    @Test
    fun `deplacement - 502 deux fois n'est pas un serveur injoignable`() {
        server.enqueue(multistatus(file("/dav/a")))
        server.enqueue(code(502))
        server.enqueue(multistatus(file("/dav/a")))
        server.enqueue(code(502))
        server.enqueue(multistatus(file("/dav/a")))
        expect<StorageError.Protocol> { client().rename("/a", "/b") }
    }

    @Test
    fun `deplacement - 504, seulement relu, jamais redemande`() {
        val c = client().apply { recheckDelaysMs = listOf(0, 0, 0) }
        // Fini un peu après la réponse du proxy.
        server.enqueue(multistatus(file("/dav/a", 7)))
        server.enqueue(code(504))
        server.enqueue(multistatus(file("/dav/a", 7)))
        server.enqueue(code(404))
        server.enqueue(multistatus(file("/dav/b", 7)))
        runBlocking { c.rename("/a", "/b") }
        assertEquals(1, server.requests().count { it.method == "MOVE" })
        // Toujours pas fait : la synchro s'arrête, rien d'autre n'est tenté sur ces fichiers.
        server.enqueue(multistatus(file("/dav/a", 7)))
        server.enqueue(code(504))
        repeat(3) { server.enqueue(multistatus(file("/dav/a", 7))) }
        expect<StorageError.Unreachable> { c.rename("/a", "/b") }
        assertEquals(listOf("PROPFIND", "MOVE", "PROPFIND", "PROPFIND", "PROPFIND"), server.requests().map { it.method })
    }

    // -- PUT derrière un proxy qui n'attend pas le serveur --

    /** Le fichier `/f` tel que le serveur le montre, écrit il y a [ageMs]. */
    private fun shown(size: Long, ageMs: Long = 0): MockResponse {
        val now = System.currentTimeMillis()
        val date = "<d:getlastmodified>${DavXml.formatHttpDate(now - ageMs)}</d:getlastmodified></d:prop>"
        return multistatus(file("/dav/f", size).replaceFirst("</d:prop>", date)).newBuilder()
            .addHeader("Date", DavXml.formatHttpDate(now)).build()
    }

    /** Envoie 10 octets, le proxy répond [code], puis le serveur répond [answers] aux relectures. */
    private suspend fun WebDavStorageClient.uploadAnswered(code: Int, vararg answers: MockResponse) {
        server.enqueue(code(code))
        answers.forEach(server::enqueue)
        upload("/f", ByteArrayInputStream(ByteArray(10)), 10)
    }

    @Test
    fun `envoi - 502 ou 504 du proxy alors que le fichier est arrive`(): Unit = runBlocking {
        val c = client().apply { recheckDelaysMs = listOf(0, 0, 0) }
        c.uploadAnswered(504, shown(10))
        assertEquals(listOf("PUT", "PROPFIND"), server.requests().map { it.method })
        c.uploadAnswered(502, code(404), code(504), shown(10)) // assemblé un peu après
        assertEquals(1, server.requests().count { it.method == "PUT" })
        server.enqueue(code(201)) // connu comme envoyé : déplacé sans être relu
        c.rename("/f", "/g")
        assertEquals(listOf("MOVE"), server.requests().map { it.method })
    }

    @Test
    fun `envoi - 504 et fichier absent, incomplet ou ancien - ce fichier echoue, pas le stockage`() {
        val c = client().apply { recheckDelaysMs = listOf(0, 0, 0) }
        val wrong = listOf(
            "absent" to code(404),
            "incomplet" to shown(9),
            "même taille, mais resté d'un envoi précédent" to shown(10, ageMs = 60_000),
            "sans date" to multistatus(file("/dav/f", 10)),
        )
        for ((why, answer) in wrong) {
            val e: StorageError = expect<StorageError.Unsupported> { c.uploadAnswered(504, answer, answer, answer) }
            assertFalse(why, e.connectionLevel || e.transient)
            assertEquals(why, 1, server.requests().count { it.method == "PUT" })
        }
    }

    @Test
    fun `envoi - 504 et serveur muet, injoignable`() {
        val c = client().apply { recheckDelaysMs = listOf(0, 0, 0) }
        expect<StorageError.Unreachable> { c.uploadAnswered(504, code(404), code(502), code(504)) }
        server.requests()
        expect<StorageError.Unreachable> { c.uploadAnswered(503) } // maintenance : rien à relire
        assertEquals(listOf("PUT"), server.requests().map { it.method })
    }

    // -- XML --

    @Test
    fun `xml - DTD et reponses demesurees refusees`() {
        // Analyseur sans `disallow-doctype-decl`, comme celui d'Android.
        val plain = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser().xmlReader
        val dtd = "<!DOCTYPE x [<!ENTITY a \"b\">]><d:multistatus xmlns:d=\"DAV:\"/>"
        expectThrows<SAXException> { DavXml.parseMultiStatus(dtd.byteInputStream(), reader = plain) }
        expectThrows<SAXException> { DavXml.parseMultiStatus(dtd.byteInputStream()) }
        val head = "<d:multistatus xmlns:d=\"DAV:\"><d:response><d:href>"
        expectThrows<SAXException> { DavXml.parseMultiStatus((head + "a".repeat(100_000)).byteInputStream()) }
        expectThrows<IOException> {
            DavXml.parseMultiStatus(("<d:multistatus xmlns:d=\"DAV:\">" + " ".repeat(5_000) + "</d:multistatus>").byteInputStream(), 1_000)
        }
        val many = "<d:multistatus xmlns:d=\"DAV:\">" + "<d:response/>".repeat(200_001) + "</d:multistatus>"
        expectThrows<SAXException> { DavXml.parseMultiStatus(many.byteInputStream()) }
    }

    private inline fun <reified T : Throwable> expectThrows(block: () -> Unit) {
        try {
            block()
        } catch (e: Throwable) {
            if (e is T) return
            throw e
        }
        fail("${T::class.simpleName} attendue")
    }

    private companion object {
        const val ID = 41L
    }
}
