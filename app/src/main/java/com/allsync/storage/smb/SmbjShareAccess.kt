// Dans le paquet de smbj pour atteindre ses requêtes asynchrones (paquet-privées dans smbj 0.15.0) : File.readAsync
// et Share.writeAsync/receive. `File.writeAsync` public ne garde pas le statut NT d'un échec (il le remplace par « wrote
// less bytes »), ce qui fausserait la traduction des erreurs (disque plein, accès refusé…).
package com.hierynomus.smbj.share

import com.hierynomus.mssmb2.SMB2Packet
import com.hierynomus.mssmb2.messages.SMB2ReadResponse
import com.hierynomus.mssmb2.messages.SMB2WriteResponse
import com.hierynomus.smbj.io.ArrayByteChunkProvider
import java.util.concurrent.Future

/** Accès d'AllSync aux requêtes asynchrones de smbj ; voir SmbStorageClient. */
internal object AllSyncSmbjShare {
    /** Taille réelle d'une requête READ : min(SmbConfig.readBufferSize, MaxReadSize négocié). */
    fun readBufferSize(share: DiskShare): Int = share.readBufferSize

    /** Taille réelle d'une requête WRITE : min(SmbConfig.writeBufferSize, MaxWriteSize négocié). */
    fun writeBufferSize(share: DiskShare): Int = share.writeBufferSize

    /** Envoie un READ de [length] octets (au plus [readBufferSize]) à [offset] ; la réponse n'est pas vérifiée. */
    fun readAsync(file: File, offset: Long, length: Int): Future<SMB2ReadResponse> = file.readAsync(offset, length)

    /**
     * Envoie un WRITE de [length] octets de [buf] (au plus [writeBufferSize]) à [fileOffset] ; la réponse n'est pas
     * vérifiée. Les octets sont copiés (et chiffrés) avant le retour : [buf] peut être réutilisé aussitôt.
     */
    fun writeAsync(file: File, buf: ByteArray, off: Int, length: Int, fileOffset: Long): Future<SMB2WriteResponse> =
        file.diskShare.writeAsync(file.fileId, ArrayByteChunkProvider(buf, off, length, fileOffset))

    /** Attend la réponse au plus [timeoutMs] ; les erreurs de transport sont enveloppées comme le fait smbj. */
    fun <T : SMB2Packet> receive(file: File, future: Future<T>, timeoutMs: Long): T =
        file.diskShare.receive(future, timeoutMs)
}
