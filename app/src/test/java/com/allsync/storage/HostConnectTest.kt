package com.allsync.storage

import com.allsync.data.model.Storage
import com.allsync.data.model.StorageAuth
import com.allsync.data.model.StorageType
import com.allsync.storage.ftp.FtpStorageClient
import com.allsync.storage.ftp.TestFtpServer
import com.allsync.storage.tls.NetErrors
import com.allsync.storage.tls.PinningTrustManager
import com.allsync.storage.tls.TestCertificates
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import java.net.InetAddress
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.KeyStore
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Un nom d'hôte à plusieurs adresses, dont la première ne répond pas. */
class HostConnectTest {
    private val resolve = HostConnect.resolve

    @After
    fun restore() {
        HostConnect.resolve = resolve
    }

    /** Le serveur n'écoute que sur 127.0.0.1 ; 127.0.0.2, donnée d'abord, refuse. */
    private fun twoAddresses() {
        HostConnect.resolve = { listOf("127.0.0.2", "127.0.0.1").map(InetAddress::getByName) }
    }

    /** Prise dont la connexion réussit (null) ou échoue avec [outcome]. */
    private class FakeSocket(private val outcome: IOException?, private val limits: MutableList<Int>) : Socket() {
        override fun connect(endpoint: SocketAddress?, timeout: Int) {
            limits += timeout
            outcome?.let { throw it }
        }
    }

    /** Joue les [outcomes] dans l'ordre, une adresse chacun ; rend l'erreur (null : connecté) et les délais. */
    private fun play(vararg outcomes: IOException?): Pair<IOException?, List<Int>> {
        HostConnect.resolve = { outcomes.map { InetAddress.getByName("127.0.0.1") } }
        val limits = mutableListOf<Int>()
        var i = 0
        val error = try {
            HostConnect.connect("nas", 1, 30_000) { _: FakeSocket? -> FakeSocket(outcomes[i++], limits) }
            null
        } catch (e: IOException) {
            e
        }
        return error to limits
    }

    @Test
    fun `delai entier pour une seule adresse, partage pour plusieurs`() {
        assertEquals(listOf(30_000), play(null).second)
        val (error, limits) = play(SocketTimeoutException(), null)
        assertEquals(null, error)
        assertEquals(10_000, limits[0])
        assertTrue("$limits", limits[1] in 25_000..30_000) // rien n'a été attendu pour la première
    }

    @Test
    fun `toutes echouent - le refus du reseau local avant un delai depasse`() {
        val eperm = SocketException("connect failed: EPERM (Operation not permitted)")
        val timeout = SocketTimeoutException("délai")
        assertSame(eperm, play(eperm, timeout).first)
        assertSame(eperm, play(timeout, eperm).first)
        assertEquals(StorageError.LocalNetworkDenied, NetErrors.connectionError(play(timeout, eperm).first!!))
        assertTrue(play(timeout, ConnectException("refusé")).first is ConnectException)
    }

    @Test
    fun `une prise refusee arrete les essais`() {
        HostConnect.resolve = { List(3) { InetAddress.getByName("127.0.0.1") } }
        val first = SocketException("fermée")
        var opened = 0
        try {
            HostConnect.connect("nas", 1, 30_000) { failed: FakeSocket? ->
                opened++
                if (failed != null) throw IOException("plus de prise")
                FakeSocket(first, mutableListOf())
            }
            fail("exception attendue")
        } catch (e: IOException) {
            assertSame(first, e)
        }
        assertEquals(2, opened)
    }

    private fun ftp(server: TestFtpServer, host: String) = FtpStorageClient(
        Storage(
            id = 1, type = StorageType.FTP, name = "FTP", host = host, port = server.port, username = TestFtpServer.USER,
            secure = server.tls != TestFtpServer.Tls.None, implicitTls = server.tls == TestFtpServer.Tls.Implicit, auth = StorageAuth.Password,
        ),
        StorageSecret.Password(TestFtpServer.PASSWORD.toCharArray()),
    )

    @Test
    fun `FTP - la deuxieme adresse sert, transferts compris`() = runBlocking {
        twoAddresses()
        TestFtpServer().use { server ->
            ftp(server, "nas.test").use { c ->
                c.testConnection()
                c.upload("/f", "photo".byteInputStream())
                assertEquals("photo", c.openRead("/f").use { it.readBytes().decodeToString() })
            }
        }
    }

    @Test
    fun `FTPS - le certificat est toujours verifie contre le nom saisi`() = runBlocking {
        twoAddresses()
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", TestCertificates.certificate()) }
        val system = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()
        for (tls in listOf(TestFtpServer.Tls.Explicit, TestFtpServer.Tls.Implicit)) TestFtpServer(tls).use { server ->
            ftp(server, "localhost").use { c -> // le certificat est à ce nom
                c.trust = PinningTrustManager(null, system)
                c.testConnection()
            }
            ftp(server, "nas.test").use { c ->
                c.trust = PinningTrustManager(null, system)
                try {
                    c.testConnection()
                    fail("certificat d'un autre nom accepté")
                } catch (e: StorageException) {
                    assertTrue("${e.error}", (e.error as? StorageError.TlsError)?.names.orEmpty().contains("localhost"))
                }
            }
        }
    }
}
