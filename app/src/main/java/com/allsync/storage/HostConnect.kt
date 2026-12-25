package com.allsync.storage

import com.allsync.storage.tls.NetErrors
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Connexion à un nom d'hôte, pour SMB, SFTP et FTP : ses adresses sont essayées l'une après l'autre, dans l'ordre du
 * système (OkHttp le fait déjà pour WebDAV). Un nom a souvent une IPv6 et une IPv4, et Android donne l'IPv6 d'abord : si
 * la box la bloque ou que le service n'écoute qu'en IPv4, la première adresse seule faisait dire « injoignable ».
 */
internal object HostConnect {
    /** Attente par adresse quand il y en a plusieurs ; la dernière a au moins ce temps, et tout ce qui reste du délai. */
    private const val SHARED_MS = 10_000

    /** Remplacé seulement par les tests. */
    @Volatile var resolve: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() }

    /**
     * Une prise connectée à [host]:[port] ; [timeoutMs] s'il n'a qu'une adresse. [open] crée la prise de chaque essai et
     * reçoit celle de l'essai raté, déjà fermée (null au premier) ; si elle refuse, aucune autre adresse n'est essayée.
     */
    fun <S : Socket> connect(host: String, port: Int, timeoutMs: Int, open: (failed: S?) -> S): S {
        val addresses = resolve(host)
        val start = System.nanoTime()
        val failures = ArrayList<IOException>()
        var failed: S? = null
        for ((i, address) in addresses.withIndex()) {
            val socket = try {
                open(failed)
            } catch (e: IOException) {
                if (failures.isEmpty()) throw e
                break
            }
            val left = timeoutMs - ((System.nanoTime() - start) / 1_000_000).toInt()
            val limit = when {
                addresses.size == 1 -> timeoutMs
                i == addresses.lastIndex -> maxOf(left, SHARED_MS)
                else -> SHARED_MS
            }
            try {
                socket.connect(InetSocketAddress(address, port), limit)
                return socket
            } catch (e: Throwable) {
                runCatching { socket.close() }
                failures += e as? IOException ?: throw e
                failed = socket
            }
        }
        // Le refus d'Android (« réseau local ») dit quoi faire ; il ne doit pas être caché par un délai dépassé.
        val shown = failures.firstOrNull(NetErrors::isEperm) ?: failures.last()
        failures.forEach { if (it !== shown) shown.addSuppressed(it) }
        throw shown
    }
}
