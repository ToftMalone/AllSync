// La recherche mDNS (résolution sérialisée) suit All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools),
// `data/net/LanScan.kt`, GPL-3.0, modifié pour AllSync, 2026-12.
package com.allsync.discovery

import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.time.Duration
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Recherche des NAS et serveurs du réseau local (docs/spec/etape2.md §9) :
 * - mDNS / DNS-SD (`_smb._tcp`, `_sftp-ssh._tcp`, `_ssh._tcp`, `_webdav._tcp`, `_webdavs._tcp`, `_ftp._tcp`) ;
 * - sondage borné du sous-réseau Wi-Fi / Ethernet (/24 au plus) sur 445, 22, 21, 80, 443 (300 ms, 64 en parallèle,
 *   8 s au total) ; 80 / 443 ne donnent WebDAV qu'après un `OPTIONS` qui répond `DAV:` ou un Nextcloud reconnu ;
 * - nom : NetBIOS, sinon mDNS, sinon DNS inverse, sinon l'adresse.
 *
 * Aucun identifiant n'est jamais envoyé. Sans Wi-Fi ni Ethernet, ou sans l'autorisation « réseau local »
 * (Android 17), la liste est vide et le flux se termine.
 */
class LanDiscovery(private val context: Context) : DeviceDiscovery {
    private val http by lazy {
        OkHttpClient.Builder()
            .connectTimeout(Duration.ofMillis(800))
            .readTimeout(Duration.ofMillis(1200))
            .callTimeout(Duration.ofMillis(2000))
            .followRedirects(false)
            .retryOnConnectionFailure(false)
            .build()
    }

    override fun discover(): Flow<List<DiscoveredDevice>> = channelFlow {
        val lan = if (localNetworkAllowed()) currentLan() else null
        if (lan == null) {
            send(emptyList())
            return@channelFlow
        }
        val book = DeviceBook()
        val lock = Mutex()
        suspend fun publish(change: DeviceBook.() -> Boolean) {
            val snapshot = lock.withLock { if (book.change()) book.snapshot() else null }
            if (snapshot != null) send(snapshot)
        }

        val multicast = multicastLock()
        try {
            withTimeoutOrNull(TOTAL_MS) {
                coroutineScope {
                    launch {
                        withTimeoutOrNull(MDNS_MS) {
                            mdns().collect { found -> publish { add(found, NameSource.Mdns) } }
                        }
                    }
                    launch {
                        probeSubnet(lan.first, lan.second) { device, nameSource -> publish { add(device, nameSource) } }
                    }
                }
            }
        } finally {
            runCatching { multicast?.release() }
        }
        send(lock.withLock { book.snapshot() })
    }.flowOn(Dispatchers.IO)

    // ---- Réseau local -----------------------------------------------------------------------------------------------

    private fun localNetworkAllowed(): Boolean =
        Build.VERSION.SDK_INT < 37 ||
            context.checkSelfPermission(LOCAL_NETWORK) == PackageManager.PERMISSION_GRANTED

    /** Adresse IPv4 du téléphone et longueur du préfixe, sur le Wi-Fi ou l'Ethernet seulement. */
    private fun currentLan(): Pair<String, Int>? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return null
        val network = cm.activeNetwork ?: return null
        val caps = cm.getNetworkCapabilities(network) ?: return null
        val lan = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
        if (!lan) return null
        val address = cm.getLinkProperties(network)?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address && !it.address.isLoopbackAddress } ?: return null
        address.address.hostAddress!! to address.prefixLength
    }.getOrNull()

    /** Laisse le Wi-Fi remettre les paquets multicast (mDNS) à l'app pendant la recherche. */
    private fun multicastLock(): WifiManager.MulticastLock? = runCatching {
        context.applicationContext.getSystemService(WifiManager::class.java)
            ?.createMulticastLock("allsync-discovery")
            ?.apply { setReferenceCounted(false); acquire() }
    }.getOrNull()

    // ---- mDNS ---------------------------------------------------------------------------------------------------------

    private fun mdns(): Flow<DiscoveredDevice> = callbackFlow {
        val mgr = context.getSystemService(NsdManager::class.java) ?: run { awaitClose { }; return@callbackFlow }
        val resolveLock = Mutex()
        val scope = this
        val listeners = DiscoveryRules.mdnsTypes.map { (type, kind) ->
            type to object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit
                override fun onDiscoveryStopped(serviceType: String) = Unit
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
                override fun onServiceLost(info: NsdServiceInfo) = Unit
                override fun onServiceFound(info: NsdServiceInfo) {
                    scope.launch {
                        val resolved = resolveLock.withLock { resolve(mgr, info) } ?: return@launch
                        val host = resolved.ip
                        trySend(
                            DiscoveredDevice(
                                name = DiscoveryRules.cleanServiceName(resolved.name).ifEmpty { host },
                                type = kind.type,
                                host = host,
                                port = resolved.port.takeIf { it > 0 && it != kind.type.defaultPort(kind.secure) },
                                path = if (kind.type == StorageType.WEBDAV) DiscoveryRules.txtPath(resolved.attributes) else null,
                                secure = kind.secure,
                            ),
                        )
                    }
                }
            }
        }
        listeners.forEach { (type, l) -> runCatching { mgr.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, l) } }
        awaitClose { listeners.forEach { (_, l) -> runCatching { mgr.stopServiceDiscovery(l) } } }
    }

    private class Resolved(val ip: String, val name: String, val port: Int, val attributes: Map<String, ByteArray?>)

    /** NsdManager ne résout qu'un service à la fois, d'où le verrou de l'appelant. */
    @Suppress("DEPRECATION")
    private suspend fun resolve(mgr: NsdManager, info: NsdServiceInfo): Resolved? = withTimeoutOrNull(3_000) {
        suspendCancellableCoroutine { cont ->
            runCatching {
                mgr.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onServiceResolved(s: NsdServiceInfo) {
                        val host = s.host
                        val r = if (host is Inet4Address) {
                            Resolved(host.hostAddress!!, s.serviceName.orEmpty(), s.port, s.attributes.orEmpty())
                        } else null
                        if (cont.isActive) cont.resume(r)
                    }
                })
            }.onFailure { if (cont.isActive) cont.resume(null) }
        }
    }

    // ---- Sondage du sous-réseau ---------------------------------------------------------------------------------------

    private suspend fun probeSubnet(
        selfIp: String,
        prefix: Int,
        onFound: suspend (DiscoveredDevice, NameSource) -> Unit,
    ) {
        val hosts = DiscoveryRules.subnetHosts(selfIp, prefix)
        val permits = Semaphore(PARALLEL)
        withTimeoutOrNull(PROBE_MS) {
            coroutineScope {
                hosts.map { ip ->
                    async {
                        val open = DiscoveryRules.probePorts.filter { port -> permits.withPermit { tcpOpen(ip, port) } }
                        if (open.isEmpty()) return@async
                        val found = open.mapNotNull { port -> confirm(ip, port) }
                        if (found.isEmpty()) return@async
                        val (name, source) = nameOf(ip)
                        found.forEach { onFound(it.copy(name = name), source) }
                    }
                }.awaitAll()
            }
        }
    }

    private fun tcpOpen(ip: String, port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(ip, port), CONNECT_MS) }
        true
    }.getOrDefault(false)

    /** Un port ouvert devient un appareil ; 80 / 443 seulement si le serveur parle WebDAV. */
    private fun confirm(ip: String, port: Int): DiscoveredDevice? {
        val type = DiscoveryRules.typeOfPort(port) ?: return null
        if (type != StorageType.WEBDAV) return DiscoveredDevice(name = ip, type = type, host = ip)
        val secure = port == 443
        val base = (if (secure) "https://" else "http://") + ip
        val dav = runCatching {
            http.newCall(Request.Builder().url("$base/").method("OPTIONS", null).build()).execute().use { it.header("DAV") }
        }.getOrNull()
        if (DiscoveryRules.isDavHeader(dav)) return DiscoveredDevice(name = ip, type = type, host = ip, secure = secure)
        val code = runCatching {
            http.newCall(
                Request.Builder().url("$base/remote.php/dav/").header("Depth", "0").method("PROPFIND", null).build(),
            ).execute().use { it.code }
        }.getOrNull() ?: return null
        return if (DiscoveryRules.isNextcloudStatus(code)) {
            DiscoveredDevice(name = ip, type = type, host = ip, path = "/remote.php/dav", secure = secure)
        } else null
    }

    private fun nameOf(ip: String): Pair<String, NameSource> {
        netBiosName(ip)?.let { return it to NameSource.NetBios }
        val reverse = runCatching { InetAddress.getByName(ip).canonicalHostName }.getOrNull()
        DiscoveryRules.reverseName(reverse, ip)?.let { return it to NameSource.ReverseDns }
        return ip to NameSource.Ip
    }

    private fun netBiosName(ip: String): String? = runCatching {
        DatagramSocket().use { socket ->
            socket.soTimeout = NETBIOS_MS
            val addr = InetAddress.getByName(ip)
            socket.send(DatagramPacket(DiscoveryRules.NbStat, DiscoveryRules.NbStat.size, addr, 137))
            val buf = ByteArray(1024)
            val packet = DatagramPacket(buf, buf.size)
            socket.receive(packet)
            DiscoveryRules.nbName(buf.copyOf(packet.length))
        }
    }.getOrNull()

    companion object {
        /** `Manifest.permission.ACCESS_LOCAL_NETWORK` (API 37). */
        const val LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
        private const val TOTAL_MS = 10_000L
        private const val MDNS_MS = 9_000L
        private const val PROBE_MS = 8_000L
        private const val PARALLEL = 64
        private const val CONNECT_MS = 300
        private const val NETBIOS_MS = 500
    }
}

/** Port par défaut d'un type (WebDAV : 80 ou 443 selon [secure]), pour ne pas répéter un port annoncé standard. */
private fun StorageType.defaultPort(secure: Boolean): Int? = when (this) {
    StorageType.WEBDAV -> if (secure) 443 else 80
    else -> defaultPort
}
