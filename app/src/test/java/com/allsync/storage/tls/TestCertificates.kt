package com.allsync.storage.tls

import java.io.File
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

/** Certificat auto-signé de test, généré par `keytool` du JDK (PKCS12) une fois par JVM. */
object TestCertificates {
    const val PASSWORD = "allsync-test"

    val keystore: File by lazy { generate("localhost") }

    /** Un deuxième certificat (pour simuler un serveur dont l'identité a changé). */
    val otherKeystore: File by lazy { generate("autre") }

    /** Certificat sans nom valable pour 127.0.0.1 (NAS auto-signé typique) : seule l'empreinte peut l'identifier. */
    val noNameKeystore: File by lazy { generate("nas-maison", san = false) }

    private fun generate(cn: String, san: Boolean = true): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "allsync-certs-${ProcessHandle.current().pid()}").apply { mkdirs() }
        val f = File(dir, "$cn.p12")
        if (f.exists()) return f
        val keytool = File(System.getProperty("java.home"), "bin/keytool").takeIf { it.exists() }?.path ?: "keytool"
        val p = ProcessBuilder(
            keytool, "-genkeypair", "-alias", "srv", "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
            "-dname", "CN=$cn", *(if (san) arrayOf("-ext", "SAN=dns:localhost,ip:127.0.0.1") else emptyArray()),
            "-keystore", f.path, "-storetype", "PKCS12", "-storepass", PASSWORD, "-keypass", PASSWORD,
        ).redirectErrorStream(true).start()
        val out = p.inputStream.readBytes().decodeToString()
        check(p.waitFor(60, TimeUnit.SECONDS) && p.exitValue() == 0) { "keytool : $out" }
        f.deleteOnExit()
        return f
    }

    fun load(f: File = keystore): KeyStore = KeyStore.getInstance("PKCS12").apply { f.inputStream().use { load(it, PASSWORD.toCharArray()) } }

    fun certificate(f: File = keystore): X509Certificate = load(f).getCertificate("srv") as X509Certificate

    fun fingerprint(f: File = keystore): String = PinningTrustManager.fingerprint(certificate(f))

    fun serverContext(f: File = keystore): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(load(f), PASSWORD.toCharArray())
        return SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, null, null) }
    }
}
