package com.allsync.storage.crypt

import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue

/** Le vrai rclone de la machine, avec un distant `c:` de type crypt sur [folder] : la référence du format. */
class Rclone(private val folder: File, password: String) : AutoCloseable {
    private val dir = Files.createTempDirectory("allsync-rclone").toFile()
    private val config = File(dir, "rclone.conf")

    init {
        val obscured = run(password.toByteArray(), "rclone obscure -").decodeToString().trim()
        // Exactement ce que disent le README et la spec §4.6.
        config.writeText(
            """
            [c]
            type = crypt
            remote = ${folder.path}
            password = $obscured
            filename_encryption = standard
            directory_name_encryption = true
            """.trimIndent() + "\n",
        )
    }

    /** `rclone <args>` ; passe par un script pour que les noms accentués restent en UTF-8 quelle que soit la JVM. */
    fun exec(args: String, input: ByteArray = ByteArray(0)): ByteArray = run(input, "rclone --config '${config.path}' $args")

    /** Chemin en clair → SHA-256 du contenu, tout déchiffré par rclone. */
    fun hashes(): Map<String, String> = exec("hashsum sha256 c: --download").decodeToString().lines().filter { it.isNotBlank() }
        .associate { it.substringAfter("  ") to it.substringBefore("  ") }

    fun write(path: String, content: ByteArray) {
        exec("rcat 'c:$path'", content)
    }

    private fun run(input: ByteArray, command: String): ByteArray {
        val script = File(dir, "cmd.sh").apply { writeText(command + "\n") }
        val stdin = File(dir, "stdin").apply { writeBytes(input) }
        val errors = File(dir, "stderr")
        val p = ProcessBuilder("sh", script.path).redirectInput(stdin).redirectError(errors).start()
        val out = p.inputStream.use { it.readBytes() }
        check(p.waitFor(60, TimeUnit.SECONDS)) { "rclone ne finit pas" }
        check(p.exitValue() == 0) { "rclone (${p.exitValue()}) : ${errors.readText()}" }
        return out
    }

    override fun close() {
        dir.deleteRecursively()
    }

    companion object {
        val installed: Boolean by lazy {
            runCatching { ProcessBuilder("rclone", "version").redirectErrorStream(true).start().also { it.inputStream.readBytes() }.waitFor() == 0 }
                .getOrDefault(false)
        }

        fun assumeInstalled() = assumeTrue("rclone n'est pas installé", installed)
    }
}
