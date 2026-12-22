package com.allsync.storage.tls

import com.allsync.storage.StorageError
import com.allsync.storage.StorageException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.PortUnreachableException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.security.cert.CertificateException
import javax.net.ssl.SSLException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

/**
 * Traduction des erreurs réseau communes à WebDAV et FTP (docs/spec/etape2.md §4.3) : connexion, réseau local refusé,
 * TLS et épinglage. Renvoie null si [e] n'est pas une erreur de ce genre (au client de décider).
 */
object NetErrors {
    /** [trust] : celui de la connexion, pour nommer les adresses d'un certificat valide mais fait pour une autre. */
    fun connectionError(e: Throwable, trust: PinningTrustManager? = null): StorageError? {
        if (e is StorageException) return e.error
        pinning(e)?.let { return it }
        // Serveur à plusieurs adresses (IPv6 et IPv4) : OkHttp lance le premier échec et range les autres dans
        // `suppressed`. Une adresse qui ne répond pas ne doit pas cacher le certificat refusé à une autre.
        if (e is SocketException || e is SocketTimeoutException) {
            e.suppressed.firstOrNull { pinning(it) != null || it is SSLPeerUnverifiedException || it is SSLHandshakeException }
                ?.let { return connectionError(it, trust) }
        }
        return when (e) {
            is SSLPeerUnverifiedException -> StorageError.TlsError(e.message, trust?.otherNames.orEmpty())
            is SSLHandshakeException -> StorageError.TlsError(e.message, trust?.otherNames.orEmpty())
            is SSLException ->
                if (causes(e).any { it is CertificateException }) StorageError.TlsError(e.message) else StorageError.Unreachable(e.message)
            is UnknownHostException, is ConnectException, is NoRouteToHostException, is PortUnreachableException,
            is SocketTimeoutException -> if (isEperm(e)) StorageError.LocalNetworkDenied else StorageError.Unreachable(e.message)
            is SocketException -> if (isEperm(e)) StorageError.LocalNetworkDenied else StorageError.Unreachable(e.message)
            is InterruptedIOException -> StorageError.Unreachable(e.message)
            else -> null
        }
    }

    /** Le refus de l'épinglage, s'il est dans la chaîne des causes. */
    fun pinning(e: Throwable): StorageError? = causes(e).filterIsInstance<PinningException>().firstOrNull()?.error

    /** Android 17 : connexion à une adresse locale sans l'autorisation « réseau local » → EPERM. */
    fun isEperm(e: Throwable): Boolean = causes(e).any {
        val m = it.message ?: return@any false
        "EPERM" in m || "Operation not permitted" in m
    }

    fun causes(e: Throwable): Sequence<Throwable> = generateSequence(e) { it.cause.takeIf { c -> c !== it } }.take(12)

    /** Toute autre IOException : [StorageError.Io]. */
    fun io(e: IOException): StorageError = StorageError.Io(e.message ?: e.javaClass.simpleName)
}
