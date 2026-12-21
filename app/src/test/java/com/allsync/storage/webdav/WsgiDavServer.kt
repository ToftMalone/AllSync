package com.allsync.storage.webdav

import org.junit.Assume
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Un vrai serveur WebDAV (wsgidav, Python) lancé pour les tests s'il est installé (`pip install wsgidav cheroot`) ;
 * sinon les tests qui l'utilisent sont ignorés ([assumeInstalled], à appeler dans un `@BeforeClass`).
 *
 * @param share chemin de base publié (comme `/remote.php/dav/files/<user>` chez Nextcloud).
 * @param digest auth Digest (sinon Basic).
 */
class WsgiDavServer(val share: String, digest: Boolean) : AutoCloseable {
    val root: File = Files.createTempDirectory("allsync-dav").toFile()
    val port: Int = ServerSocket(0).use { it.localPort }
    private val process: Process

    init {
        val exe = checkNotNull(executable()) { "wsgidav absent : appeler assumeInstalled() dans un @BeforeClass" }
        val config = File(root.parentFile, "${root.name}.yaml")
        config.writeText(
            """
            host: 127.0.0.1
            port: $port
            verbose: 0
            logging:
              enable: false
            provider_mapping:
              "$share": "${root.path}"
            mutable_live_props:
              - "{DAV:}getlastmodified"
            http_authenticator:
              domain_controller: null
              accept_basic: ${!digest}
              accept_digest: $digest
              default_to_digest: $digest
            simple_dc:
              user_mapping:
                "*":
                  "$USER":
                    password: "$PASSWORD"
            dir_browser:
              enable: false
            """.trimIndent(),
        )
        config.deleteOnExit()
        process = ProcessBuilder(exe, "--config", config.path)
            .redirectErrorStream(true)
            .redirectOutput(File(root.parentFile, "${root.name}.log"))
            .start()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        while (true) {
            if (!process.isAlive) throw IllegalStateException("wsgidav s'est arrêté")
            val up = runCatching { Socket("127.0.0.1", port).close() }.isSuccess
            if (up) break
            check(System.nanoTime() < deadline) { "wsgidav ne répond pas" }
            Thread.sleep(100)
        }
    }

    /** Vide le dossier publié entre deux tests. */
    fun clear() {
        root.listFiles()?.forEach { it.deleteRecursively() }
    }

    override fun close() {
        process.destroy()
        process.waitFor(5, TimeUnit.SECONDS)
        root.deleteRecursively()
    }

    companion object {
        const val USER = "thomas"
        const val PASSWORD = "secret-dav"

        private fun executable(): String? =
            listOf("/usr/local/bin/wsgidav", "/usr/bin/wsgidav").firstOrNull { File(it).canExecute() }
                ?: System.getenv("PATH").orEmpty().split(':').map { File(it, "wsgidav") }
                    .firstOrNull { it.canExecute() }?.path

        /** Avant toute la classe : ignoré dans un test, le nettoyage (`@After`) échouerait faute de serveur. */
        fun assumeInstalled() =
            Assume.assumeTrue("wsgidav absent (pip install wsgidav cheroot)", executable() != null)
    }
}
