package com.allsync.sync

import com.allsync.data.model.Side
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Une suppression confirmée : ce fichier-là (taille, date), de ce côté. Un dossier compte par son seul nom. */
internal data class ConfirmedDeletion(val type: ActionType, val key: String, val isDirectory: Boolean, val size: Long, val modifiedAt: Long?)

/**
 * Ce que l'utilisateur a confirmé depuis l'Analyse pour une synchro pas encore finie.
 *
 * @property runId l'exécution qui le fait : la confirmation passe à celle qui la reprend, à aucune autre.
 * @property at heure de la confirmation ; [setup] : réglages du job et adresses des stockages à ce moment-là.
 */
internal data class Confirmation(
    val runId: Long,
    val at: Long,
    val setup: String,
    val emptiedSides: Set<Side>,
    val deletions: List<ConfirmedDeletion>,
)

/**
 * Les confirmations en cours, un petit fichier par job dans [dir] : une synchro confirmée que le système ou le réseau coupe
 * se reprend sans les redemander, même dans un autre processus. Illisible ou pas écrite : elles seront redemandées.
 */
class ConfirmedDeletions(private val dir: File) {
    internal fun get(jobId: Long): Confirmation? {
        val file = fileOf(jobId)
        if (!file.isFile) return null
        return try {
            DataInputStream(file.inputStream().buffered()).use { read(it) }
        } catch (e: IOException) {
            null
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    internal fun put(jobId: Long, confirmation: Confirmation) {
        val tmp = File(dir, "$jobId.tmp")
        try {
            dir.mkdirs()
            // Celles de jobs supprimés ou de synchros jamais reprises ne servent plus.
            dir.listFiles().orEmpty().filter { confirmation.at - it.lastModified() > DefaultSyncEngine.RESUME_WINDOW_MS }.forEach { it.delete() }
            FileOutputStream(tmp).use { file ->
                val out = DataOutputStream(file.buffered())
                write(out, confirmation)
                out.flush()
                file.fd.sync()
            }
            Files.move(tmp.toPath(), fileOf(jobId).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            // Mémoire pleine : l'ancienne ne vaut plus non plus.
            tmp.delete()
            clear(jobId)
        }
    }

    internal fun clear(jobId: Long) {
        fileOf(jobId).delete()
    }

    private fun fileOf(jobId: Long) = File(dir, "$jobId.bin")

    private fun write(out: DataOutputStream, c: Confirmation) {
        out.writeInt(VERSION)
        out.writeLong(c.runId)
        out.writeLong(c.at)
        out.writeUTF(c.setup)
        out.writeInt(c.emptiedSides.size)
        c.emptiedSides.forEach { out.writeUTF(it.name) }
        out.writeInt(c.deletions.size)
        for (d in c.deletions) {
            out.writeUTF(d.type.name)
            out.writeUTF(d.key)
            out.writeBoolean(d.isDirectory)
            out.writeLong(d.size)
            out.writeLong(d.modifiedAt ?: Long.MIN_VALUE)
        }
    }

    private fun read(from: DataInputStream): Confirmation {
        if (from.readInt() != VERSION) throw IOException("version inconnue")
        return Confirmation(
            runId = from.readLong(),
            at = from.readLong(),
            setup = from.readUTF(),
            emptiedSides = List(from.readInt()) { Side.valueOf(from.readUTF()) }.toSet(),
            deletions = List(from.readInt()) {
                ConfirmedDeletion(
                    ActionType.valueOf(from.readUTF()), from.readUTF(), from.readBoolean(), from.readLong(),
                    from.readLong().takeIf { it != Long.MIN_VALUE },
                )
            },
        )
    }

    private companion object {
        const val VERSION = 1
    }
}
