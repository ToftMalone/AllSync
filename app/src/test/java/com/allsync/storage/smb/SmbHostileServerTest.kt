package com.allsync.storage.smb

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.HostConnect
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
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Le client face à un faux serveur qui ne connaît pas le mot de passe, comme un tiers sur le même Wi-Fi. */
class SmbHostileServerTest {
    private var server: FakeServer? = null
    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previous: Thread.UncaughtExceptionHandler? = null

    @Before
    fun setUp() {
        previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught += e }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previous)
        server?.close()
    }

    /** Erreur de [SmbStorageClient.testConnection] face à [s]. */
    private fun errorAgainst(s: FakeServer, auth: StorageAuth = StorageAuth.Password): StorageError {
        server = s
        val storage = Storage(
            id = 3, type = StorageType.SMB, name = "NAS", host = "127.0.0.1", port = s.port,
            username = "thomas", share = "Photos", auth = auth,
        )
        val secret = if (auth == StorageAuth.Password) StorageSecret.Password("S3cret".toCharArray()) else null
        SmbStorageClient(storage, secret).use { c ->
            try {
                runBlocking { c.testConnection() }
            } catch (e: StorageException) {
                return e.error
            }
        }
        fail("connexion acceptée")
        error("inaccessible")
    }

    private fun assertRejectedAtOnce(s: FakeServer) {
        val t0 = System.nanoTime()
        val e = errorAgainst(s)
        assertTrue("$e", e is StorageError.Unreachable)
        assertTrue("attente du délai", System.nanoTime() - t0 < 15_000_000_000)
        assertFalse("requête après la réponse forgée", CREATE in s.clearCommands)
        assertEquals(emptyList<Throwable>(), uncaught)
    }

    @Test
    fun `mot de passe donne, session invitee ou anonyme refusee`() {
        for (dialect in listOf(SMB_302, SMB_21)) for (flags in listOf(IS_GUEST, IS_NULL)) {
            val s = FakeServer(dialect, flags)
            assertEquals(StorageError.AuthFailed, errorAgainst(s))
            assertFalse(TREE_CONNECT in s.clearCommands)
            s.close()
        }
    }

    @Test
    fun `reponse en clair refusee dans une session chiffree`() {
        assertRejectedAtOnce(FakeServer(SMB_302, 0))
        // Le chiffrement imposé par le serveur fait lever à smbj l'exigence de signature.
        assertRejectedAtOnce(FakeServer(SMB_302, ENCRYPT_DATA))
        // Cas que smbj laisse passer même avec la signature exigée.
        assertRejectedAtOnce(FakeServer(SMB_302, 0, replySession = 0))
        assertRejectedAtOnce(FakeServer(SMB_302, 0, replySession = 0, signedFlag = true))
    }

    @Test
    fun `serveur sans chiffrement, reponse non signee refusee`() {
        assertRejectedAtOnce(FakeServer(SMB_21, 0))
        assertRejectedAtOnce(FakeServer(SMB_302, 0, encryption = false))
        assertRejectedAtOnce(FakeServer(SMB_21, 0, replySession = 0))
        assertRejectedAtOnce(FakeServer(SMB_21, 0, replySession = 999))
        assertRejectedAtOnce(FakeServer(SMB_21, 0, replySession = 0, signedFlag = true))
    }

    @Test
    fun `invite voulu par l'utilisateur, toujours permis`() {
        val s = FakeServer(SMB_302, IS_GUEST)
        assertEquals(StorageError.AccessDenied("/"), errorAgainst(s, StorageAuth.None))
        assertTrue(TREE_CONNECT in s.clearCommands && CREATE in s.clearCommands)
    }

    @Test
    fun `paquet malforme, connexion coupee sans arreter l'application`() {
        // Signé dans une session sans clé : smbj lance une NullPointerException sur son fil de lecture.
        assertTrue(errorAgainst(FakeServer(SMB_302, IS_GUEST, signedFlag = true), StorageAuth.None) is StorageError.Unreachable)
        assertEquals(emptyList<Throwable>(), uncaught)
    }

    @Test
    fun `liens sans fin, erreur sans arreter l'application`() {
        val e = errorAgainst(FakeServer(SMB_21, IS_GUEST, symlinks = true), StorageAuth.None)
        assertTrue("$e", e is StorageError.Protocol && "liens" in e.detail)
        assertEquals(emptyList<Throwable>(), uncaught)
    }

    @Test
    fun `une seule socket par connexion`() {
        ServerSocket(0).use { s ->
            val w = SmbWire()
            w.socketFactory.createSocket("127.0.0.1", s.localPort).use {
                assertNull(runCatching { w.socketFactory.createSocket("127.0.0.1", s.localPort) }.getOrNull())
            }
        }
    }

    @Test
    fun `nom a deux adresses - la deuxieme sert, puis plus aucune socket`() {
        val resolve = HostConnect.resolve
        HostConnect.resolve = { listOf("127.0.0.2", "127.0.0.1").map(InetAddress::getByName) }
        try {
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { s ->
                val w = SmbWire()
                w.socketFactory.createSocket("nas.test", s.localPort).use {
                    assertEquals("127.0.0.1", it.inetAddress.hostAddress)
                    assertNull(runCatching { w.socketFactory.createSocket("autre.test", s.localPort) }.getOrNull())
                }
            }
            // Aucune ne répond : la place de la dernière reste prise, pas de nouvelle connexion avec ce mot de passe.
            val w = SmbWire()
            val closed = ServerSocket(0).use { it.localPort }
            assertTrue(runCatching { w.socketFactory.createSocket("nas.test", closed) }.exceptionOrNull() is ConnectException)
            ServerSocket(0, 5, InetAddress.getByName("127.0.0.1")).use { s ->
                assertNull(runCatching { w.socketFactory.createSocket("nas.test", s.localPort) }.getOrNull())
            }
        } finally {
            HostConnect.resolve = resolve
        }
    }

    /**
     * Répond en clair à tout : défi NTLM quelconque, puis « succès » avec [flags]. [replySession] et [signedFlag] :
     * session et drapeau « signé » (sans signature valable) des réponses qui suivent.
     */
    private class FakeServer(
        private val dialect: Int,
        private val flags: Int,
        private val encryption: Boolean = true,
        private val replySession: Long = SESSION,
        private val signedFlag: Boolean = false,
        private val symlinks: Boolean = false,
    ) : AutoCloseable {
        private val socket = ServerSocket(0)
        val port: Int = socket.localPort
        val clearCommands = CopyOnWriteArrayList<Int>()

        init {
            thread(isDaemon = true) { runCatching { while (true) serve() } }
        }

        override fun close() = socket.close()

        private fun serve() = socket.accept().use { s ->
            val input = DataInputStream(s.getInputStream())
            val out = s.getOutputStream()
            var setups = 0
            var message = 0L
            runCatching {
                while (true) {
                    val q = ByteArray(input.readInt() and 0xFFFFFF).also { input.readFully(it) }
                    val clear = q[0] == 0xFE.toByte()
                    val h = ByteBuffer.wrap(q).order(ByteOrder.LITTLE_ENDIAN)
                    // Requête chiffrée : illisible, mais les numéros se suivent et après l'identification vient TREE_CONNECT.
                    val cmd = if (clear) h.getShort(12).toInt() else TREE_CONNECT
                    message = if (clear) h.getLong(24) else message + 1
                    if (clear) clearCommands += cmd
                    out.write(
                        when (cmd) {
                            NEGOTIATE -> reply(cmd, message, 0, negotiateBody(), 0, false)
                            SESSION_SETUP -> if (++setups == 1) {
                                reply(cmd, message, MORE_PROCESSING, setupBody(0, challenge()), SESSION, false)
                            } else {
                                reply(cmd, message, 0, setupBody(flags, ByteArray(0)), SESSION, false)
                            }
                            TREE_CONNECT -> reply(cmd, message, 0, le(16) { putShort(16).put(1).put(0).putInt(0).putInt(0).putInt(0x1F01FF) })
                            CREATE -> if (symlinks) {
                                reply(cmd, message, STOPPED_ON_SYMLINK, symlinkBody("l$message"))
                            } else {
                                reply(cmd, message, ACCESS_DENIED, le(9) { putShort(9) })
                            }
                            else -> reply(cmd, message, ACCESS_DENIED, le(9) { putShort(9) })
                        },
                    )
                    out.flush()
                }
            }
            Unit
        }

        private fun reply(
            cmd: Int, message: Long, status: Int, body: ByteArray, session: Long = replySession, signed: Boolean = signedFlag,
        ): ByteArray = ByteBuffer.allocate(4 + 64 + body.size).putInt(64 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(0xFE.toByte(), 'S'.code.toByte(), 'M'.code.toByte(), 'B'.code.toByte()))
            .putShort(64).putShort(1).putInt(status).putShort(cmd.toShort()).putShort(64)
            .putInt(if (signed) 9 else 1).putInt(0).putLong(message).putInt(0).putInt(5).putLong(session)
            .put(ByteArray(16)).put(body).array()

        private fun negotiateBody() = le(65) {
            putShort(65).putShort(1).putShort(dialect.toShort()).putShort(0).put(ByteArray(16))
            putInt(if (encryption && dialect != SMB_21) 0x40 else 0)
            putInt(1 shl 20).putInt(1 shl 20).putInt(1 shl 20).putLong(0).putLong(0).putShort(128).putShort(0).putInt(0)
        }

        private fun setupBody(flags: Int, token: ByteArray) = le(8 + maxOf(1, token.size)) {
            putShort(9).putShort(flags.toShort()).putShort(72).putShort(token.size.toShort()).put(token)
        }

        private fun symlinkBody(target: String): ByteArray {
            val name = target.toByteArray(Charsets.UTF_16LE)
            val data = 28 + name.size
            return le(8 + data) {
                putShort(9).putShort(0).putInt(data)
                putInt(data - 4).putInt(0x4C4D5953).putInt(0xA000000C.toInt()).putShort((12 + name.size).toShort()).putShort(0)
                putShort(0).putShort(name.size.toShort()).putShort(0).putShort(name.size.toShort()).putInt(1).put(name)
            }
        }

        private fun challenge(): ByteArray {
            val name = "NAS".toByteArray(Charsets.UTF_16LE)
            val info = le(24) {
                putShort(2).putShort(6).put(name).putShort(1).putShort(6).put(name).putInt(0)
            }
            val ntlm = le(56 + 6 + 24) {
                put("NTLMSSP\u0000".toByteArray()).putInt(2).putShort(6).putShort(6).putInt(56).putInt(0xE28A8215.toInt())
                putLong(0x0807060504030201).putLong(0).putShort(24).putShort(24).putInt(62)
                put(byteArrayOf(10, 0, 0, 0, 0, 0, 0, 15)).put(name).put(info)
            }
            val oid = byteArrayOf(0xA1.toByte(), 12, 6, 10, 43, 6, 1, 4, 1, 130.toByte(), 55, 2, 2, 10)
            return tlv(0xA1, tlv(0x30, byteArrayOf(0xA0.toByte(), 3, 10, 1, 1) + oid + tlv(0xA2, tlv(4, ntlm))))
        }

        private fun tlv(tag: Int, v: ByteArray) = ByteArrayOutputStream().apply {
            write(tag)
            if (v.size < 128) write(v.size) else { write(0x82); write(v.size shr 8); write(v.size) }
            write(v)
        }.toByteArray()

        private fun le(size: Int, fill: ByteBuffer.() -> Unit): ByteArray =
            ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN).apply(fill).array()
    }

    private companion object {
        const val SMB_21 = 0x210
        const val SMB_302 = 0x302
        const val IS_GUEST = 1
        const val IS_NULL = 2
        const val ENCRYPT_DATA = 4
        const val SESSION = 77L
        const val NEGOTIATE = 0
        const val SESSION_SETUP = 1
        const val TREE_CONNECT = 3
        const val CREATE = 5
        val MORE_PROCESSING = 0xC0000016.toInt()
        val ACCESS_DENIED = 0xC0000022.toInt()
        val STOPPED_ON_SYMLINK = 0x8000002D.toInt()
    }
}
