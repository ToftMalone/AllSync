package com.allsync.storage.tls

import com.allsync.storage.StorageError
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * Confiance TLS partagée par WebDAV (HTTPS) et FTPS (docs/spec/etape2.md §4.4 et §4.5) :
 *
 * 1. un certificat reconnu par le système est accepté (renouvellement Let's Encrypt sans rien redemander) ;
 * 2. sinon, il est accepté seulement si l'empreinte SHA-256 de son certificat feuille est celle que l'utilisateur a
 *    acceptée ([pinned], format `AA:BB:…`) ;
 * 3. sinon, refus : [StorageError.FingerprintUnknown] (rien d'épinglé, premier contact) ou
 *    [StorageError.FingerprintChanged] (une autre empreinte était acceptée).
 *
 * Jamais de « tout accepter ». L'empreinte présentée est gardée dans [presented] pour l'afficher (« Tester »).
 *
 * @param system gestionnaire de confiance du système ; celui par défaut de la plateforme si null.
 */
class PinningTrustManager(
    pinned: String?,
    system: X509TrustManager? = null,
) : X509TrustManager {
    private val pinned: String? = pinned?.let(::normalizeFingerprint)?.takeIf { it.isNotEmpty() }
    private val system: X509TrustManager = system ?: systemTrustManager()

    /** Empreinte du dernier certificat feuille présenté par le serveur. */
    @Volatile
    var presented: String? = null
        private set

    /** Vrai si le dernier certificat a été accepté grâce à l'épinglage (le nom d'hôte n'est alors pas vérifié). */
    @Volatile
    var acceptedByPin: Boolean = false
        private set

    /**
     * Le dernier certificat était reconnu mais fait pour d'autres adresses : lesquelles (« nas.exemple.fr »). Vide sinon.
     * Pour le dire à l'utilisateur, jamais pour accepter.
     */
    @Volatile
    var otherNames: List<String> = emptyList()
        private set

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) =
        throw CertificateException("Pas de certificat client")

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        if (chain.isNullOrEmpty()) throw CertificateException("Chaîne de certificats vide")
        val fp = fingerprint(chain[0])
        presented = fp
        acceptedByPin = false
        try {
            system.checkServerTrusted(chain, authType)
            return
        } catch (e: CertificateException) {
            when {
                pinned == fp -> acceptedByPin = true
                pinned != null -> throw PinningException(StorageError.FingerprintChanged(pinned, fp), e)
                else -> throw PinningException(StorageError.FingerprintUnknown(fp), e)
            }
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    /** Contexte TLS qui n'utilise que ce gestionnaire. */
    fun sslContext(): SSLContext = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@PinningTrustManager), null) }

    fun socketFactory(): SSLSocketFactory = sslContext().socketFactory

    /**
     * Vérificateur de nom d'hôte : celui de [fallback] (règles standard) pour un certificat reconnu par le système ;
     * sans vérification de nom pour un certificat épinglé (un NAS en IP locale avec un certificat auto-signé n'a pas de
     * nom valide : c'est l'empreinte qui l'identifie).
     */
    fun hostnameVerifier(fallback: HostnameVerifier): HostnameVerifier = HostnameVerifier { host, session ->
        val ok = pinned != null && sessionFingerprint(session) == pinned || fallback.verify(host, session)
        otherNames = if (ok) emptyList() else runCatching { namesOf(session?.peerCertificates?.firstOrNull()) }.getOrDefault(emptyList())
        ok
    }

    companion object {
        /** Empreinte SHA-256 du certificat, en hexadécimal majuscule séparé par `:`. */
        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString(":") { "%02X".format(it) }

        /** Met une empreinte saisie ou stockée sous la forme `AA:BB:…` (accepte minuscules, espaces, sans `:`). */
        fun normalizeFingerprint(fp: String): String {
            val hex = fp.trim().removePrefix("SHA256:").removePrefix("sha256:").filter { it.isLetterOrDigit() }.uppercase()
            return hex.chunked(2).joinToString(":")
        }

        fun sessionFingerprint(session: SSLSession?): String? =
            (session?.peerCertificates?.firstOrNull() as? X509Certificate)?.let(::fingerprint)

        /** Adresses pour lesquelles le certificat est fait : noms DNS et adresses IP de son « subjectAltName ». */
        internal fun namesOf(cert: java.security.cert.Certificate?): List<String> =
            (cert as? X509Certificate)?.subjectAlternativeNames.orEmpty()
                .filter { it.size >= 2 && (it[0] == SAN_DNS || it[0] == SAN_IP) }
                .mapNotNull { (it[1] as? String)?.trim()?.takeIf(String::isNotEmpty) }
                .distinct().take(MAX_NAMES)

        private const val SAN_DNS = 2
        private const val SAN_IP = 7
        private const val MAX_NAMES = 10

        fun systemTrustManager(): X509TrustManager {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }
    }
}

/** Refus de [PinningTrustManager], retrouvé dans la chaîne des causes d'une `SSLHandshakeException`. */
class PinningException(val error: StorageError, cause: Throwable? = null) : CertificateException(error.toString(), cause)

/** Vérificateur de nom d'hôte standard (celui d'OkHttp, le même que l'HTTPS d'Android), pour FTPS. */
object TlsDefaults {
    val hostnameVerifier: HostnameVerifier by lazy { okhttp3.OkHttpClient.Builder().build().hostnameVerifier }
}
