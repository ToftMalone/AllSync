package com.allsync.storage.ftp

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.RemoteEntry
import com.allsync.storage.SkippedEntry
import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import com.allsync.storage.StorageSecret
import com.allsync.storage.tls.PinningTrustManager
import com.allsync.storage.tls.TestCertificates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager
import kotlin.concurrent.thread

private fun expectFtp(block: suspend () -> Unit): StorageError {
    try {
        runBlocking { block() }
    } catch (e: StorageException) {
        return e.error
    }
    fail("StorageException attendue")
    error("inaccessible")
}

/** Serveurs FTP au comportement particulier, joués par un petit serveur à réponses écrites d'avance. */
class FtpFaultsTest {
    /** Réponse à une commande : une ligne de contrôle, ou des données entre « 150 » et « 226 ». */
    private class Script : AutoCloseable {
        private val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val port = socket.localPort
        val commands: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        var features = listOf("MLST type*;size*;modify*;", "MDTM", "SIZE")

        /** Octets à envoyer sur la connexion de données pour une commande, null : [reply] répond. */
        var data: (String) -> ByteArray? = { null }
        var reply: (String) -> String? = { null }

        /** Joue un envoi : reçoit la connexion de données, rend la réponse finale ; null : [data] et [reply] répondent. */
        @Volatile var store: ((Socket) -> String)? = null

        /** Non nul : accepte `AUTH TLS`, puis chiffre aussi les données. */
        var tls: SSLContext? = null

        // Le nom est donné : Conscrypt, laissé en place par Robolectric, le chercherait sinon par un accès interdit au JDK.
        private fun encrypted(s: Socket): Socket = (tls!!.socketFactory.createSocket(s, "127.0.0.1", s.port, true) as SSLSocket)
            .apply { useClientMode = false; startHandshake() }

        init {
            thread(isDaemon = true) { runCatching { while (true) socket.accept().let { s -> thread(isDaemon = true) { runCatching { serve(s) } } } } }
        }

        private fun serve(s: Socket) = s.use {
            var out = s.getOutputStream()
            fun say(line: String) = out.write((line + "\r\n").toByteArray()).also { out.flush() }
            var passive: ServerSocket? = null
            say("220 script")
            var input = s.getInputStream().bufferedReader(Charsets.UTF_8)
            while (true) {
                val cmd = input.readLine() ?: return
                commands += cmd
                val verb = cmd.substringBefore(' ')
                val scripted = reply(cmd)
                if (scripted != null) {
                    say(scripted)
                    continue
                }
                val store = store
                if (store != null && verb in setOf("STOR", "APPE")) {
                    say("150 ok")
                    say(passive!!.accept().use { store(if (tls == null) it else encrypted(it)) })
                    continue
                }
                when (verb) {
                    "AUTH" -> {
                        say("234 ok")
                        val secured = encrypted(s)
                        out = secured.getOutputStream()
                        input = secured.getInputStream().bufferedReader(Charsets.UTF_8)
                    }
                    "PBSZ", "PROT" -> say("200 ok")
                    "USER" -> say("331 mot de passe")
                    "PASS", "TYPE", "OPTS", "CWD" -> say("250 ok")
                    "FEAT" -> say("211-Features\r\n" + features.joinToString("") { " $it\r\n" } + "211 End")
                    "SYST" -> say("215 UNIX Type: L8")
                    "PWD" -> say("257 \"/\"")
                    "PASV" -> {
                        passive = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
                        val p = passive.localPort
                        say("227 Entering Passive Mode (127,0,0,1,${p / 256},${p % 256})")
                    }
                    else -> {
                        val bytes = data(cmd)
                        if (bytes == null) {
                            say("550 absent")
                        } else {
                            say("150 ok")
                            passive!!.accept().use { it.getOutputStream().write(bytes) }
                            say("226 ok")
                        }
                    }
                }
            }
        }

        override fun close() = socket.close()
    }

    private val script = Script()
    private val client = FtpStorageClient(
        Storage(id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = script.port, username = "u", auth = StorageAuth.Password),
        StorageSecret.Password("p".toCharArray()),
    )

    private val release = CountDownLatch(1)

    @After
    fun stop() {
        release.countDown()
        client.close()
        script.close()
    }

    private fun lines(vararg l: String) = l.joinToString("") { "$it\r\n" }.toByteArray(Charsets.UTF_8)

    private fun list(): List<RemoteEntry> = runBlocking { client.list("/") }

    @Test
    fun `MLSD avec des liens OS-unix - suivis ou signales, le dossier reste lisible`() {
        script.data = { cmd ->
            when (cmd.substringBefore(' ')) {
                "MLSD" -> lines(
                    "type=file;size=3;modify=20240102030405; .vu",
                    "type=OS.unix=slink:/ailleurs;modify=20240102030405; lien vers dossier",
                    "type=OS.unix=symlink;modify=20240102030405; casse",
                    "Type=OS.unix=slink:/f;modify=20240102030405; bon",
                    "type=OS.unix=chr-1/2;modify=20240102030405; tty",
                )
                "LIST" -> lines("-rw-r--r--   1 u g   3 Jan 02  2024 .vu")
                else -> null
            }
        }
        script.reply = { cmd ->
            when {
                cmd == "CWD /casse" || cmd == "CWD /bon" -> "550 non"
                cmd == "SIZE /casse" -> "550 non"
                cmd == "SIZE /bon" -> "213 42"
                cmd == "MDTM /bon" -> "213 20240102030405"
                cmd == "MLST /bon" -> "250-Listing\r\n type=OS.unix=slink:/f;modify=20240102030405; /bon\r\n250 End"
                cmd == "MLST /casse" -> "250-Listing\r\n type=OS.unix=slink:/x;modify=20240102030405; /casse\r\n250 End"
                else -> null
            }
        }
        val l = list().associateBy { it.name }
        assertEquals(setOf(".vu", "lien vers dossier", "casse", "bon", "tty"), l.keys)
        assertEquals(setOf("lien vers dossier", "casse", "tty"), l.values.filter { it.skipped == SkippedEntry.NotFollowed }.map { it.name }.toSet())
        assertEquals(42L, l.getValue("bon").size)
        runBlocking {
            assertEquals(42L, client.stat("/bon")!!.size)
            assertNull(client.stat("/casse"))
        }
        // Un lien, même cassé, n'est jamais écrasé par un renommage.
        script.reply = script.reply.let { base -> { cmd -> if (cmd == "MLST /.vu") "250-Listing\r\n type=file;size=3; /.vu\r\n250 End" else base(cmd) } }
        assertEquals(StorageError.AlreadyExists("/casse"), expectFtp { client.rename("/.vu", "/casse") })
        assertTrue(script.commands.none { it.startsWith("RNTO") })
    }

    @Test
    fun `une ligne MLSD vraiment illisible fait toujours echouer le dossier`() {
        script.data = { if (it.startsWith("MLSD")) lines("type=file;size=3; .vu", "n'importe quoi") else null }
        assertTrue(expectFtp { client.list("/") } is StorageError.Protocol)
    }

    @Test
    fun `noms qui ne sont pas de l'UTF-8 - signales un par un`() {
        script.data = {
            if (it.startsWith("LIST")) {
                lines("-rw-r--r--   1 u g   1 Jan 02  2024 .vu")
            } else if (it.startsWith("MLSD")) {
                "type=file;size=1;modify=20240102030405; .vu\r\ntype=file;size=1;modify=20240102030405; été.jpg\r\ntype=file;size=1;modify=20240102030405; ètè.jpg\r\n"
                    .toByteArray(Charsets.ISO_8859_1)
            } else {
                null
            }
        }
        val l = list()
        assertEquals(listOf(".vu"), l.filter { it.skipped == null }.map { it.name })
        assertEquals(2, l.count { it.skipped == SkippedEntry.UndecodableName })
    }

    @Test
    fun `MLSD masque les fichiers caches et LIST est refuse - echec, jamais une liste incomplete`() {
        var refuse: String? = null
        script.data = { cmd ->
            when (cmd.substringBefore(' ')) {
                "MLSD" -> lines("type=file;size=1;modify=20240102030405; a")
                "LIST" -> lines("-rw-r--r--   1 u g   1 Jan 02  2024 a", "-rw-r--r--   1 u g   1 Jan 02  2024 .nomedia")
                else -> null
            }
        }
        script.reply = { cmd ->
            when {
                cmd.startsWith("LIST") -> refuse
                cmd == "MLST /.nomedia" -> "250-Listing\r\n type=file;size=1;modify=20240102030405; /.nomedia\r\n250 End"
                else -> null
            }
        }
        refuse = "425 Can't open data connection"
        assertTrue(expectFtp { client.list("/") } is StorageError.Unreachable) // avant même de savoir s'il en masque
        refuse = null
        assertEquals(setOf("a", ".nomedia"), list().map { it.name }.toSet())
        refuse = "451 erreur locale"
        assertTrue(expectFtp { client.list("/") } is StorageError.Protocol)
        refuse = "502 LIST not implemented"
        assertTrue(expectFtp { client.list("/") } is StorageError.Unsupported)
        refuse = "450 No files found"
        assertEquals(listOf("a"), list().map { it.name })
    }

    @Test
    fun `serveur sans LIST - MLSD suffit`() {
        script.data = { if (it.startsWith("MLSD")) lines("type=file;size=1;modify=20240102030405; a") else null }
        script.reply = { if (it.startsWith("LIST")) "502 LIST not implemented" else null }
        assertEquals(listOf("a"), list().map { it.name })
    }

    @Test
    fun `LIST complementaire en francais - sans importance, sauf s'il porte un nom cache`() {
        var hidden = false
        script.data = { cmd ->
            when (cmd.substringBefore(' ')) {
                "MLSD" -> lines("type=dir;modify=20240102030405; Photos")
                "LIST" -> lines(
                    "drwxr-xr-x   2 u g 4096 juin 25 2026 .", "drwxr-xr-x   2 u g 4096 juin 25 2026 Photos",
                    *(if (hidden) arrayOf("-rw-r--r--   1 u g 12 juin 25 2026 .config") else emptyArray()),
                )
                else -> null
            }
        }
        assertEquals(listOf("Photos"), list().map { it.name })
        hidden = true
        assertTrue(expectFtp { client.list("/") } is StorageError.Protocol)
    }

    @Test
    fun `sans MLST - un LIST refuse n'est pas une absence, et ne laisse pas ecraser`() {
        script.features = emptyList()
        script.data = { if (it.startsWith("LIST")) lines("-rw-r--r--   1 u g   1 Jan 02  2024 a") else null }
        script.reply = { if (it.startsWith("LIST")) "425 Can't open data connection" else null }
        assertTrue(expectFtp { client.stat("/b") } is StorageError.Unreachable)
        assertTrue(expectFtp { client.rename("/a", "/b") } is StorageError.Unreachable)
        assertTrue(script.commands.none { it.startsWith("RN") })
        script.reply = { null }
        assertNull(runBlocking { client.stat("/b") })
        script.reply = { if (it == "CWD /absent") "550 No such directory" else null }
        assertNull(runBlocking { client.stat("/absent/x") })
    }

    @Test
    fun `reprise sur un serveur sans REST - relit depuis le debut`() {
        val content = ByteArray(200_000) { (it / 7).toByte() }
        script.data = { if (it.startsWith("RETR")) content else null }
        script.reply = { if (it.startsWith("REST")) "502 REST not implemented" else null }
        val tail = runBlocking { client.openRead("/f", 150_000).use { it.readBytes() } }
        assertArrayEquals(content.copyOfRange(150_000, content.size), tail)
        assertTrue(expectFtp { client.openRead("/f", 300_000).use { it.readBytes() } } is StorageError.Io)
    }

    // -- envoi --

    /** [test] en FTP, puis en FTPS (où fermer la prise TLS ne débloquerait rien). */
    private fun clearThenTls(test: (FtpStorageClient) -> Unit) {
        test(client)
        script.tls = TestCertificates.serverContext()
        FtpStorageClient(
            Storage(
                id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = script.port, username = "u", secure = true,
                auth = StorageAuth.Password, pinnedFingerprint = TestCertificates.fingerprint(),
            ),
            StorageSecret.Password("p".toCharArray()),
        ).use(test)
    }

    /** Plus que ce que les tampons des prises peuvent avaler. */
    private fun big() = ByteArrayInputStream(ByteArray(64 shl 20))

    @Test(timeout = 60_000)
    fun `envoi - un serveur qui ne lit plus est injoignable, pas une attente sans fin`() = clearThenTls { c ->
        script.store = { release.await(); "226 ok" }
        c.stallMs = 1_000
        assertTrue(expectFtp { c.upload("/f", big()) } is StorageError.Unreachable)
        // La connexion suivante est neuve.
        script.store = { it.getInputStream().readBytes(); "226 ok" }
        runBlocking { c.upload("/g", ByteArrayInputStream(ByteArray(10))) }
    }

    @Test(timeout = 60_000)
    fun `envoi - l'arret demande est pris en compte meme si le serveur ne lit plus`() = clearThenTls { c ->
        script.store = { release.await(); "226 ok" }
        c.stopGraceMs = 300
        runBlocking {
            val sent = AtomicLong()
            val up = async(Dispatchers.IO) { c.upload("/f", big()) { sent.set(it) } }
            var before = -1L
            while (sent.get() == 0L || sent.get() != before) { // jusqu'à ce que plus rien ne parte
                before = sent.get()
                delay(300)
            }
            val t0 = System.nanoTime()
            up.cancelAndJoin()
            assertTrue(up.isCancelled)
            assertTrue("arrêt trop long", System.nanoTime() - t0 < 10_000_000_000)
        }
    }

    @Test(timeout = 60_000)
    fun `envoi - le temps de la source ne compte pas`() = clearThenTls { c ->
        var received = 0
        script.store = { received = it.getInputStream().readBytes().size; "226 ok" }
        c.stallMs = 300
        val slow = object : ByteArrayInputStream(ByteArray(600_000)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos in 1 until count) Thread.sleep(1_500)
                return super.read(b, off, len)
            }
        }
        runBlocking { c.upload("/f", slow) }
        assertEquals(600_000, received)
    }

    @Test(timeout = 60_000)
    fun `envoi - disque plein annonce apres la coupure des donnees`() = clearThenTls { c ->
        fun cutThen(reply: String) = { s: Socket ->
            // Pas readNBytes : il finit par une lecture de 0 octet, où Conscrypt (laissé en place par Robolectric) boucle sans fin.
            DataInputStream(s.getInputStream()).readFully(ByteArray(100_000))
            reply
        }
        script.store = cutThen("552 Exceeded storage allocation")
        assertEquals(StorageError.NoSpace, expectFtp { c.upload("/f", big()) })
        script.store = cutThen("451 /f: No space left on device")
        assertEquals(StorageError.NoSpace, expectFtp { c.upload("/f", big()) })
        // Toute autre raison reste une coupure de ce fichier : ni disque plein, ni serveur injoignable.
        script.store = cutThen("426 Connection closed; transfer aborted")
        assertTrue(expectFtp { c.upload("/f", big()) } is StorageError.Io)
        // Petit fichier, avalé en entier avant le refus.
        script.store = { it.getInputStream().readBytes(); "552 Exceeded storage allocation" }
        assertEquals(StorageError.NoSpace, expectFtp { c.upload("/f", ByteArrayInputStream(ByteArray(10))) })
        script.store = { it.getInputStream().readBytes(); "226 ok" }
        runBlocking { c.upload("/g", ByteArrayInputStream(ByteArray(10))) }
    }

    @Test(timeout = 60_000)
    fun `envoi - une source en erreur ne passe pas pour un disque plein`() {
        script.store = { it.getInputStream().readBytes(); "552 Exceeded storage allocation" }
        val broken = object : ByteArrayInputStream(ByteArray(100)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                if (pos == 0) super.read(b, off, len) else throw StorageException(StorageError.NotFound("/photo"))
        }
        assertEquals(StorageError.NotFound("/photo"), expectFtp { client.upload("/f", broken) })
    }

    @Test
    fun `reponses de dossier vide et noms caches`() {
        assertTrue(FtpStorageClient.isEmptyFolderReply(450, "450 No files found"))
        assertTrue(FtpStorageClient.isEmptyFolderReply(550, "550 Directory is empty"))
        assertFalse(FtpStorageClient.isEmptyFolderReply(550, "550 -a: No such file or directory"))
        assertFalse(FtpStorageClient.isEmptyFolderReply(425, "425 no files"))
        assertFalse(FtpStorageClient.mayHideAName("drwxr-xr-x 2 u g 4096 juin 25 2026 .."))
        assertFalse(FtpStorageClient.mayHideAName("-rw-r--r-- 1 u g 4096 juin 25 2026 a.txt"))
        assertTrue(FtpStorageClient.mayHideAName("-rw-r--r-- 1 u g 4096 juin 25 2026 .a b"))
    }
}

/** Connexion perdue juste après un envoi complet. */
class FtpLostReplyTest {
    @Test
    fun `reponse finale jamais recue - le fichier entier est reconnu`() = runBlocking {
        TestFtpServer().use { server ->
            val c = FtpStorageClient(
                Storage(id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = server.port, username = TestFtpServer.USER, auth = StorageAuth.Password),
                StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray()),
            )
            c.use {
                server.dropAfterUpload = true
                val data = ByteArray(300_000) { it.toByte() }
                c.upload("/f", ByteArrayInputStream(data), data.size.toLong())
                assertArrayEquals(data, File(server.root, "f").readBytes())
                assertEquals(data.size.toLong(), c.stat("/f")!!.size)
            }
        }
    }
}

/** FTPS : un certificat reconnu par le système mais qui n'est pas celui du serveur, sur la connexion de données seulement. */
class FtpsDataChannelIdentityTest {
    /** Gestionnaire « système » qui reconnaît [trusted], comme une autorité publique. */
    private fun system(trusted: File): X509TrustManager {
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", TestCertificates.certificate(trusted)) }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    private fun check(dataKeystore: File, block: suspend (FtpStorageClient, TestFtpServer) -> Unit) = runBlocking {
        TestFtpServer(TestFtpServer.Tls.Explicit, dataKeystore = dataKeystore).use { server ->
            val pin = TestCertificates.fingerprint()
            FtpStorageClient(
                Storage(
                    id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = server.port, username = TestFtpServer.USER,
                    secure = true, auth = StorageAuth.Password, pinnedFingerprint = pin,
                ),
                StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray()),
            ).use { c ->
                c.trust = PinningTrustManager(pin, system(dataKeystore))
                block(c, server)
            }
        }
    }

    @Test
    fun `serveur sans TLS - dit comme tel, sans repli en clair`() = runBlocking {
        TestFtpServer(TestFtpServer.Tls.None).use { server ->
            val storage = Storage(
                id = 1, type = StorageType.FTP, name = "FTP", host = "127.0.0.1", port = server.port, username = TestFtpServer.USER,
                secure = true, auth = StorageAuth.Password,
            )
            FtpStorageClient(storage, StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray())).use { c ->
                assertEquals(StorageError.TlsError(StorageError.TlsError.UNSUPPORTED), expectFtp { c.testConnection() })
            }
        }
    }

    @Test
    fun `certificat d'un autre domaine - refuse avant le premier octet`() = check(TestCertificates.noNameKeystore) { c, server ->
        File(server.root, "f").writeText("secret")
        assertTrue(expectFtp { c.list("/") } is StorageError.TlsError)
        assertTrue(expectFtp { c.openRead("/f") } is StorageError.TlsError)
        assertTrue(expectFtp { c.upload("/g", ByteArrayInputStream("photo".toByteArray())) } is StorageError.TlsError)
        assertEquals("", File(server.root, "g").takeIf { it.exists() }?.readText().orEmpty())
        assertTrue(c.stat("/f") != null) // le canal de commande, reconnecté, reste bon
    }

    @Test
    fun `autre certificat reconnu et au nom du serveur - accepte`() = check(TestCertificates.otherKeystore) { c, _ ->
        c.upload("/g", ByteArrayInputStream("photo".toByteArray()))
        assertEquals(listOf("g"), c.list("/").map { it.name })
        assertEquals(TestCertificates.fingerprint(), c.testConnection().fingerprint) // celle du canal de commande
    }
}
