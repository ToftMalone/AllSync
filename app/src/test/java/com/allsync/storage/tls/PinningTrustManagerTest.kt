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
