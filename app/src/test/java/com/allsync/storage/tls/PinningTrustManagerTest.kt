package com.allsync.storage.tls

import com.allsync.storage.StorageError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException

class PinningTrustManagerTest {
    private val cert = TestCertificates.certificate()
    private val fp = TestCertificates.fingerprint()

    @Test
    fun fingerprintIsUppercaseHexWithColons() {
        assertTrue(fp.matches(Regex("([0-9A-F]{2}:){31}[0-9A-F]{2}")))
        assertEquals(fp, PinningTrustManager.normalizeFingerprint(fp.lowercase().replace(":", " ")))
        assertEquals(fp, PinningTrustManager.normalizeFingerprint("SHA256:" + fp.replace(":", "")))
    }

    @Test
    fun unknownThenPinnedThenChanged() {
        try {
            PinningTrustManager(null).checkServerTrusted(arrayOf(cert), "RSA")
            fail()
        } catch (e: PinningException) {
            assertEquals(StorageError.FingerprintUnknown(fp), e.error)
        }
        val ok = PinningTrustManager(fp)
        ok.checkServerTrusted(arrayOf(cert), "RSA")
        assertTrue(ok.acceptedByPin)
        assertEquals(fp, ok.presented)
        val other = TestCertificates.fingerprint(TestCertificates.otherKeystore)
        try {
            PinningTrustManager(other).checkServerTrusted(arrayOf(cert), "RSA")
            fail()
        } catch (e: PinningException) {
            assertEquals(StorageError.FingerprintChanged(other, fp), e.error)
        }
    }

    @Test
    fun neverTrustsClientsOrEmptyChains() {
        try {
            PinningTrustManager(fp).checkServerTrusted(arrayOf(), "RSA"); fail()
        } catch (_: CertificateException) {
        }
    }

    @Test
    fun aTrustedCertificateForAnotherNameTellsItsNames() {
        val ks = java.security.KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", cert) }
        val system = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(ks) }.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        val trust = PinningTrustManager(null, system)
        val server = mockwebserver3.MockWebServer().apply { useHttps(TestCertificates.serverContext().socketFactory); start() }
        try {
            val http = okhttp3.OkHttpClient.Builder().sslSocketFactory(trust.socketFactory(), trust)
                .hostnameVerifier(trust.hostnameVerifier { _, _ -> false }).build()
            val e = runCatching { http.newCall(okhttp3.Request.Builder().url(server.url("/")).build()).execute() }.exceptionOrNull()!!
            val error = NetErrors.connectionError(e, trust) as StorageError.TlsError
            assertEquals(listOf("localhost", "127.0.0.1"), error.names)
        } finally {
            server.close()
        }
        // Un certificat sans aucune adresse n'en invente pas.
        assertTrue(PinningTrustManager.namesOf(TestCertificates.certificate(TestCertificates.noNameKeystore)).isEmpty())
    }

    /** Nom à deux adresses dont l'IPv6 ne répond pas : OkHttp lance l'échec IPv6 et range celui du certificat à côté. */
    @Test
    fun aDeadIpv6AddressDoesNotHideTheCertificateProblem() {
        val ks = java.security.KeyStore.getInstance("PKCS12").apply { load(null, null); setCertificateEntry("ca", cert) }
        val system = javax.net.ssl.TrustManagerFactory.getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm())
            .apply { init(ks) }.trustManagers.filterIsInstance<javax.net.ssl.X509TrustManager>().first()
        val v4 = java.net.InetAddress.getByName("127.0.0.1")
        val server = mockwebserver3.MockWebServer().apply { useHttps(TestCertificates.serverContext().socketFactory); start(v4, 0) }
        fun errorWith(trust: PinningTrustManager): StorageError? {
            val http = okhttp3.OkHttpClient.Builder().sslSocketFactory(trust.socketFactory(), trust)
                .proxy(java.net.Proxy.NO_PROXY).dns { listOf(java.net.InetAddress.getByName("::1"), v4) }
                .hostnameVerifier(trust.hostnameVerifier { _, _ -> false }).build()
            val url = "https://nas.test:${server.port}/"
            val e = runCatching { http.newCall(okhttp3.Request.Builder().url(url).build()).execute() }.exceptionOrNull()!!
            return NetErrors.connectionError(e, trust)
        }
        try {
            assertEquals(StorageError.FingerprintUnknown(fp), errorWith(PinningTrustManager(null)))
            val named = errorWith(PinningTrustManager(null, system))
            assertEquals(listOf("localhost", "127.0.0.1"), (named as? StorageError.TlsError)?.names)
        } finally {
            server.close()
        }
    }

    @Test
    fun networkErrorsAreTranslated() {
        assertTrue(NetErrors.connectionError(ConnectException("Connection refused")) is StorageError.Unreachable)
        assertTrue(NetErrors.connectionError(SocketTimeoutException("timeout")) is StorageError.Unreachable)
        assertEquals(StorageError.LocalNetworkDenied, NetErrors.connectionError(SocketException("connect failed: EPERM (Operation not permitted)")))
        val pinned = SSLHandshakeException("x").apply { initCause(PinningException(StorageError.FingerprintUnknown(fp))) }
        assertEquals(StorageError.FingerprintUnknown(fp), NetErrors.connectionError(pinned))
        assertTrue(NetErrors.connectionError(SSLHandshakeException("expired")) is StorageError.TlsError)
        assertNull(NetErrors.connectionError(java.io.IOException("autre")))
    }
}
