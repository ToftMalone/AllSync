package com.allsync.storage.webdav

import okhttp3.Authenticator
import okhttp3.Challenge
import okhttp3.Credentials
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Authentification HTTP Basic et Digest (RFC 7616 : MD5, SHA-256, variantes `-sess`, `qop=auth`).
 *
 * Le schéma est choisi à la première réponse 401 (Digest de préférence), puis envoyé d'emblée sur les requêtes suivantes
 * ([interceptor]) : un envoi de fichier (PUT en flux, impossible à rejouer) ne doit pas recevoir de 401.
 */
internal class DavAuth(private val user: String, private val password: CharArray?) {
    private sealed interface Scheme {
        data object Basic : Scheme
        class Digest(val params: Map<String, String>) : Scheme {
            var nc = 0
            val algorithm = params["algorithm"]?.uppercase() ?: "MD5"
            val qop: String? = params["qop"]?.split(',')?.map { it.trim().lowercase() }?.let { if ("auth" in it) "auth" else null }
        }
    }

    private var scheme: Scheme? = null

    /** Le serveur a déjà demandé Digest : en http, un 401 « Basic » qui suivrait viendrait d'un intermédiaire. */
    private var digestSeen = false
    private val random = SecureRandom()

    /** Vrai une fois le schéma connu (après un premier échange). */
    val established: Boolean @Synchronized get() = scheme != null

    val interceptor = Interceptor { chain ->
        val req = chain.request()
        if (req.header("Authorization") != null) return@Interceptor chain.proceed(req)
        val h = header(req)
        chain.proceed(if (h != null) req.newBuilder().header("Authorization", h).build() else req)
    }

    val authenticator = Authenticator { _: Route?, response: Response -> onChallenge(response) }

    @Synchronized
    private fun onChallenge(response: Response): Request? {
        if (password == null) return null
        var attempts = 1
        var prior = response.priorResponse
        while (prior != null) {
            attempts++; prior = prior.priorResponse
        }
        if (attempts > 3) return null
        val challenges = response.challenges()
        val previous = response.request.header("Authorization")
        val digest = challenges.firstOrNull { it.scheme.equals("Digest", true) && supported(it) }
        val basic = challenges.firstOrNull { it.scheme.equals("Basic", true) }
        when {
            digest != null -> {
                val stale = digest.authParams["stale"].equals("true", ignoreCase = true)
                if (previous?.startsWith("Digest", true) == true && !stale) return null // mot de passe refusé
                digestSeen = true
                scheme = Scheme.Digest(
                    digest.authParams.entries.mapNotNull { (k, v) -> k?.let { it.lowercase() to v } }.toMap(),
                )
            }
            basic != null -> {
                if (previous?.startsWith("Basic", true) == true) return null
                // Pas de repli de Digest vers Basic en clair : le mot de passe passerait tel quel sur le réseau.
                if (digestSeen && !response.request.url.isHttps) return null
                scheme = Scheme.Basic
            }
            else -> return null
        }
        val h = header(response.request) ?: return null
        return response.request.newBuilder().header("Authorization", h).build()
    }

    private fun supported(c: Challenge): Boolean {
        val alg = c.authParams["algorithm"]?.uppercase() ?: "MD5"
        val qop = c.authParams["qop"]
        return alg in setOf("MD5", "MD5-SESS", "SHA-256", "SHA-256-SESS") &&
            (qop == null || qop.split(',').any { it.trim().equals("auth", true) }) && c.authParams["nonce"] != null
    }

    @Synchronized
    private fun header(req: Request): String? {
        val pw = password ?: return null
        return when (val s = scheme) {
            null -> null
            Scheme.Basic -> Credentials.basic(user, String(pw), Charsets.UTF_8)
            is Scheme.Digest -> digest(s, req.method, req.url.encodedPath + (req.url.encodedQuery?.let { "?$it" } ?: ""), pw)
        }
    }

    private fun digest(s: Scheme.Digest, method: String, uri: String, pw: CharArray): String {
        val realm = s.params["realm"].orEmpty()
        val nonce = s.params["nonce"].orEmpty()
        val alg = s.algorithm
        val h: (String) -> String = { hash(if (alg.startsWith("SHA-256")) "SHA-256" else "MD5", it) }
        val cnonce = ByteArray(12).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        s.nc++
        val nc = "%08x".format(s.nc)
        var ha1 = h("$user:$realm:${String(pw)}")
        if (alg.endsWith("-SESS")) ha1 = h("$ha1:$nonce:$cnonce")
        val ha2 = h("$method:$uri")
        val response = if (s.qop != null) h("$ha1:$nonce:$nc:$cnonce:${s.qop}:$ha2") else h("$ha1:$nonce:$ha2")
        return buildString {
            append("Digest username=\"").append(quote(user)).append("\", realm=\"").append(quote(realm))
            append("\", nonce=\"").append(quote(nonce)).append("\", uri=\"").append(quote(uri))
            append("\", algorithm=").append(s.params["algorithm"] ?: "MD5")
            if (s.qop != null) append(", qop=").append(s.qop).append(", nc=").append(nc).append(", cnonce=\"").append(cnonce).append('"')
            append(", response=\"").append(response).append('"')
            s.params["opaque"]?.let { append(", opaque=\"").append(quote(it)).append('"') }
        }
    }

    private fun quote(v: String) = v.replace("\\", "\\\\").replace("\"", "\\\"")

    private fun hash(alg: String, v: String): String =
        MessageDigest.getInstance(alg).digest(v.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
