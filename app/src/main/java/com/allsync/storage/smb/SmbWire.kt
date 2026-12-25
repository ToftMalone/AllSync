package com.allsync.storage.smb

import com.allsync.storage.HostConnect
import com.hierynomus.mssmb2.SMB2MessageCommandCode
import com.hierynomus.mssmb2.SMB2MessageFlag
import com.hierynomus.mssmb2.SMB2PacketData
import com.hierynomus.mssmb2.SMB3EncryptedPacketData
import com.hierynomus.protocol.transport.PacketFactory
import com.hierynomus.protocol.transport.PacketHandlers
import com.hierynomus.protocol.transport.PacketReceiver
import com.hierynomus.protocol.transport.TransportException
import com.hierynomus.protocol.transport.TransportLayer
import com.hierynomus.smb.SMBPacket
import com.hierynomus.smb.SMBPacketData
import com.hierynomus.smbj.SmbConfig
import com.hierynomus.smbj.transport.TransportLayerFactory
import com.hierynomus.smbj.transport.tcp.direct.DirectTcpTransportFactory
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory

/**
 * La liaison d'une connexion SMB : sa socket, et un filtre placé devant smbj sur tout ce qui en arrive. Une instance par
 * connexion (jamais réutilisée).
 *
 * - **Filtre** ([protect]) : une fois la session ouverte avec un mot de passe, toute réponse doit être chiffrée (session
 *   chiffrée) ou signée pour cette session. smbj laisse passer du clair non signé dans plusieurs cas (session chiffrée,
 *   identifiant de session nul ou inconnu) : un tiers sur le réseau pourrait alors répondre à la place du serveur. La
 *   signature elle-même est vérifiée ensuite par smbj, le déchiffrement aussi.
 * - **Paquets malformés** : smbj laisse sortir des exceptions d'exécution de son fil de lecture, ce qui arrête
 *   l'application ; elles deviennent ici une coupure de la connexion.
 * - **Coupure** ([abort]) : ferme la socket sans passer par les verrous de smbj, qu'une écriture bloquée garde.
 */
internal class SmbWire {
    private class Protection(val sessionId: Long, val encrypted: Boolean)

    @Volatile private var protection: Protection? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var aborted = false
    @Volatile private var lastActivity = System.nanoTime()
    @Volatile private var writingSince = 0L // nanoTime du dernier progrès d'un envoi en cours, 0 = aucun

    /** Une requête n'a pas eu de réponse utilisable : la connexion ne doit plus servir. */
    @Volatile var condemned = false
        private set

    /** À appeler dès l'identification réussie avec un mot de passe, avant toute autre requête. */
    fun protect(sessionId: Long, encrypted: Boolean) {
        protection = Protection(sessionId, encrypted)
    }

    /** Ferme la socket tout de suite : les requêtes en attente et les écritures bloquées échouent aussitôt. */
    fun abort() {
        aborted = true
        condemned = true
        runCatching { socket?.close() }
    }

    /** [abort] dans [ms], sauf si le résultat est annulé avant. */
    fun abortAfter(ms: Long): ScheduledFuture<*> = timer.schedule({ abort() }, ms, TimeUnit.MILLISECONDS)

    /**
     * Le serveur ne répond plus : la connexion est abandonnée, avec un dernier délai commun ([CONDEMNED_MS]) pour les
     * écritures encore en vol et le retour du fichier à son préfixe écrit.
     */
    @Synchronized
    fun condemn() {
        if (condemned) return
        condemned = true
        abortAfter(CONDEMNED_MS)
    }

    /** Millisecondes depuis le dernier octet reçu ou envoyé. */
    fun idleMs(): Long = (System.nanoTime() - lastActivity) / 1_000_000

    /** Depuis combien de temps un envoi est bloqué (fenêtre TCP pleine), 0 si aucun. */
    fun blockedWriteMs(): Long = writingSince.let { if (it == 0L) 0 else (System.nanoTime() - it) / 1_000_000 }

    // ---------------------------------------------------------------- filtre

    val transportFactory = object : TransportLayerFactory<SMBPacketData<*>, SMBPacket<*, *>> {
        private val direct = DirectTcpTransportFactory<SMBPacketData<*>, SMBPacket<*, *>>()
        override fun createTransportLayer(
            handlers: PacketHandlers<SMBPacketData<*>, SMBPacket<*, *>>,
            config: SmbConfig,
        ): TransportLayer<SMBPacket<*, *>> = direct.createTransportLayer(
            PacketHandlers(handlers.serializer, guard(handlers.receiver), guard(handlers.packetFactory)),
            config,
        )
    }

    internal fun guard(delegate: PacketReceiver<SMBPacketData<*>>) = object : PacketReceiver<SMBPacketData<*>> {
        override fun handle(packet: SMBPacketData<*>) {
            lastActivity = System.nanoTime()
            try {
                if (accept(packet)) delegate.handle(packet)
            } catch (e: RuntimeException) {
                throw TransportException("Paquet SMB invalide", e)
            }
        }

        override fun handleError(t: Throwable) {
            // Socket fermée d'abord : smbj tente ensuite de se déconnecter poliment, et attendrait des réponses que plus
            // personne ne lit.
            abort()
            delegate.handleError(t)
        }
    }

    private fun guard(delegate: PacketFactory<SMBPacketData<*>>) = object : PacketFactory<SMBPacketData<*>> {
        override fun canHandle(data: ByteArray): Boolean = delegate.canHandle(data)
        override fun read(data: ByteArray): SMBPacketData<*> = try {
            delegate.read(data)
        } catch (e: RuntimeException) {
            throw TransportException("Paquet SMB illisible", e)
        }
    }

    /** Vrai : à transmettre à smbj ; faux : à ignorer. Lance [TransportException] (coupure) pour un paquet interdit. */
    internal fun accept(packet: SMBPacketData<*>): Boolean {
        val p = protection ?: return true
        if (packet is SMB3EncryptedPacketData) {
            if (p.encrypted && packet.header.sessionId == p.sessionId) return true
            throw TransportException("Réponse SMB chiffrée pour une autre session")
        }
        // Le client n'envoie jamais de requêtes groupées : une réponse groupée en clair n'a pas lieu d'être.
        if (packet is SMB2PacketData && !packet.isCompounded) {
            // « En cours » : permis sans signature par le protocole, ne porte aucun résultat.
            if (packet.isIntermediateAsyncResponse) return true
            // Avis de rupture de bail, jamais signé : aucun bail n'est demandé.
            if (packet.isOplockBreakNotification) return false
            val h = packet.header
            if (!p.encrypted && h.sessionId == p.sessionId && h.isFlagSet(SMB2MessageFlag.SMB2_FLAGS_SIGNED) &&
                h.message != SMB2MessageCommandCode.SMB2_SESSION_SETUP
            ) {
                return true
            }
        }
        throw TransportException(if (p.encrypted) "Réponse SMB en clair dans une session chiffrée" else "Réponse SMB non signée")
    }

    // ---------------------------------------------------------------- socket

    /**
     * Ouvre la socket avec un délai de 30 s (smbj appelle `createSocket(host, port)` sans délai), et sans l'algorithme de
     * Nagle : smbj envoie l'en-tête de 4 octets à part du corps des requêtes de plus de 9 000 octets, et la fin de chaque
     * écriture attendait alors l'accusé retardé du serveur (jusqu'à ~40 ms par requête).
     *
     * Une seule socket : un serveur peut répondre par un lien vers une autre machine, à laquelle smbj se connecterait
     * avec le mot de passe et sans [protect]. Seule exception, les adresses d'un même nom ([HostConnect]) : la place d'un
     * essai raté passe au suivant.
     */
    val socketFactory: SocketFactory = object : SocketFactory() {
        override fun createSocket(): Socket = newSocket(null)

        /** [failed] : la socket fermée d'un essai raté, dont celle-ci prend la place. */
        private fun newSocket(failed: Socket?): Socket {
            val s = WatchedSocket()
            synchronized(this@SmbWire) {
                if (socket !== failed || aborted) {
                    s.close()
                    throw IOException("Connexion SMB supplémentaire refusée")
                }
                socket = s
            }
            // abort() a pu passer juste avant l'affectation.
            if (aborted) s.close()
            s.tcpNoDelay = true
            return s
        }

        private fun open(to: InetSocketAddress, from: InetSocketAddress?): Socket {
            val s = createSocket()
            try {
                if (from != null) s.bind(from)
                s.connect(to, SmbStorageClient.CONNECT_TIMEOUT_MS)
            } catch (e: Throwable) {
                runCatching { s.close() }
                throw e
            }
            return s
        }

        override fun createSocket(host: String, port: Int): Socket =
            HostConnect.connect(host, port, SmbStorageClient.CONNECT_TIMEOUT_MS, ::newSocket)
        override fun createSocket(host: String, port: Int, localHost: InetAddress?, localPort: Int): Socket =
            HostConnect.connect(host, port, SmbStorageClient.CONNECT_TIMEOUT_MS) { failed ->
                newSocket(failed).apply { bind(InetSocketAddress(localHost, localPort)) }
            }
        override fun createSocket(host: InetAddress, port: Int): Socket = open(InetSocketAddress(host, port), null)
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress?, localPort: Int): Socket =
            open(InetSocketAddress(address, port), InetSocketAddress(localAddress, localPort))
    }

    /** Socket dont les envois sont découpés, pour voir s'ils avancent. */
    private inner class WatchedSocket : Socket() {
        override fun getOutputStream(): OutputStream {
            val out = super.getOutputStream()
            return object : OutputStream() {
                override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

                override fun write(b: ByteArray, off: Int, len: Int) {
                    var done = 0
                    try {
                        while (done < len) {
                            writingSince = System.nanoTime()
                            val n = minOf(SEND_CHUNK, len - done)
                            out.write(b, off + done, n)
                            done += n
                            lastActivity = System.nanoTime()
                        }
                    } finally {
                        writingSince = 0
                    }
                }

                override fun flush() = out.flush()
                override fun close() = out.close()
            }
        }
    }

    companion object {
        private const val SEND_CHUNK = 128 * 1024

        /** Délai commun laissé à tout ce qui est encore en vol quand le serveur ne répond plus. */
        const val CONDEMNED_MS = 10_000L

        private val timer = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "smb-coupure").apply { isDaemon = true } }.apply {
            removeOnCancelPolicy = true
            setKeepAliveTime(30, TimeUnit.SECONDS)
            allowCoreThreadTimeOut(true)
        }
    }
}
