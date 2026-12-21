// NetBIOS (requête NBSTAT et lecture du nom) adapté de All Radio Tools (https://github.com/ToftMalone/All-Radio-Tools),
// `data/net/LanScan.kt`, GPL-3.0, modifié pour AllSync, 2026-12.
package com.allsync.discovery

import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType

/** Ce qu'un type de service mDNS annonce. */
data class MdnsKind(val type: StorageType, val secure: Boolean)

/** Les règles de la découverte, sans Android (docs/spec/etape2.md §9), testées en JVM. */
object DiscoveryRules {
    /** Types de service mDNS cherchés, dans l'ordre. */
    val mdnsTypes: List<Pair<String, MdnsKind>> = listOf(
        "_smb._tcp" to MdnsKind(StorageType.SMB, false),
        "_sftp-ssh._tcp" to MdnsKind(StorageType.SFTP, true),
        "_ssh._tcp" to MdnsKind(StorageType.SFTP, true),
        "_webdav._tcp" to MdnsKind(StorageType.WEBDAV, false),
        "_webdavs._tcp" to MdnsKind(StorageType.WEBDAV, true),
        "_ftp._tcp" to MdnsKind(StorageType.FTP, false),
    )

    /** Le type de service tel que NsdManager le rend (« _smb._tcp. », « ._smb._tcp ») → notre type. */
    fun kindOf(serviceType: String): MdnsKind? {
        val t = serviceType.trim().trim('.').lowercase()
        return mdnsTypes.firstOrNull { it.first == t }?.second
    }

    /** Chemin du TXT `path=` de `_webdav._tcp` (« /dav », « remote.php/webdav » → « /remote.php/webdav »). */
    fun txtPath(attributes: Map<String, ByteArray?>): String? {
        val raw = attributes.entries.firstOrNull { it.key.equals("path", ignoreCase = true) }?.value ?: return null
        val p = String(raw, Charsets.UTF_8).trim()
        if (p.isEmpty() || p == "/") return null
        return "/" + p.trimStart('/')
    }

    /** Ports sondés et le type qu'ils suggèrent ; 80 et 443 ne comptent qu'après une vérification WebDAV. */
    val probePorts: List<Int> = listOf(445, 22, 21, 80, 443)

    fun typeOfPort(port: Int): StorageType? = when (port) {
        445 -> StorageType.SMB
        22 -> StorageType.SFTP
        21 -> StorageType.FTP
        80, 443 -> StorageType.WEBDAV
        else -> null
    }

    /** Vrai si un `OPTIONS` répond avec un en-tête `DAV:` de classe 1 ou plus. */
    fun isDavHeader(dav: String?): Boolean =
        dav?.split(',')?.map { it.trim() }?.any { it == "1" || it == "2" || it == "3" } == true

    /** Vrai si `PROPFIND /remote.php/dav` répond comme Nextcloud / ownCloud (identifiants demandés ou multi-statut). */
    fun isNextcloudStatus(code: Int): Boolean = code == 401 || code == 207

    /** Adresse IPv4 → entier (null si invalide). */
    fun ipToInt(ip: String): Int? {
        val p = ip.split('.')
        if (p.size != 4) return null
        var v = 0
        for (part in p) {
            val n = part.toIntOrNull() ?: return null
            if (n !in 0..255) return null
            v = (v shl 8) or n
        }
        return v
    }

    fun intToIp(v: Int): String = "${(v ushr 24) and 255}.${(v ushr 16) and 255}.${(v ushr 8) and 255}.${v and 255}"

    /**
     * Adresses à sonder autour de [selfIp] : le sous-réseau, limité à un /24 même si le masque est plus large (un
     * /16 ferait 65 000 adresses), sans l'adresse du réseau, la diffusion ni le téléphone lui-même.
     */
    fun subnetHosts(selfIp: String, prefix: Int): List<String> {
        val self = ipToInt(selfIp) ?: return emptyList()
        val p = prefix.coerceIn(24, 30)
        val mask = -1 shl (32 - p)
        val network = self and mask
        val broadcast = network or mask.inv()
        return ((network + 1) until broadcast).filter { it != self }.map(::intToIp)
    }

    /** Requête NetBIOS « node status » pour « * » (UDP 137). */
    val NbStat: ByteArray = byteArrayOf(0x41, 0x52, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x20) +
        ("CK" + "A".repeat(30)).toByteArray(Charsets.US_ASCII) + byteArrayOf(0x00, 0x00, 0x21, 0x00, 0x01)

    /** Le nom de l'ordinateur (nom unique de type 0x00) dans une réponse « node status ». */
    fun nbName(r: ByteArray): String? {
        if (r.size < 57) return null
        val count = r[56].toInt() and 0xFF
        for (i in 0 until count) {
            val at = 57 + i * 18
            if (at + 18 > r.size) break
            val suffix = r[at + 15].toInt() and 0xFF
            val group = (r[at + 16].toInt() and 0x80) != 0
            if (suffix == 0 && !group) {
                return String(r, at, 15, Charsets.US_ASCII).trim().filter { it.code in 33..126 }.ifEmpty { null }
            }
        }
        return null
    }

    /** Nom mDNS lisible : « NAS\032Salon » (échappement DNS-SD) → « NAS Salon ». */
    fun cleanServiceName(name: String): String =
        Regex("""\\(\d{3})""").replace(name) { m -> m.groupValues[1].toInt().toChar().toString() }.trim()

    /** Nom DNS inverse utile (« nas.local » → « nas »), null s'il ne fait que répéter l'adresse. */
    fun reverseName(name: String?, ip: String): String? {
        val n = name?.trim()?.trimEnd('.') ?: return null
        if (n.isEmpty() || n == ip) return null
        return n.removeSuffix(".local").removeSuffix(".lan").removeSuffix(".home").ifEmpty { null }
    }
}

/** Qualité d'un nom d'appareil : NetBIOS > mDNS > DNS inverse > adresse IP (docs/spec/etape2.md §9). */
enum class NameSource { Ip, ReverseDns, Mdns, NetBios }

/**
 * Les appareils trouvés jusqu'ici, dédoublonnés par (hôte, type). Le meilleur nom connu d'un hôte s'applique à tous
 * ses services. Pas sûr entre fils : appelé sous verrou par [LanDiscovery].
 */
class DeviceBook {
    private val devices = LinkedHashMap<Pair<String, StorageType>, DiscoveredDevice>()
    private val names = HashMap<String, Pair<String, NameSource>>()

    /** Ajoute ou complète un appareil ; vrai si la liste a changé. */
    fun add(device: DiscoveredDevice, nameSource: NameSource): Boolean {
        val nameChanged = setName(device.host, device.name, nameSource)
        val key = device.host to device.type
        val old = devices[key]
        // Port, chemin et chiffrement décrivent une même adresse : jamais le port de l'une avec le https de l'autre. Une
        // adresse chiffrée remplace une adresse en clair ; sinon la première trouvée reste, complétée de son chemin.
        val merged = when {
            old == null -> device
            device.secure && !old.secure -> device
            old.path == null && old.port == device.port && old.secure == device.secure -> old.copy(path = device.path)
            else -> old
        }
        val named = merged.copy(name = names[device.host]?.first ?: merged.name)
        if (old == named && !nameChanged) return false
        devices[key] = named
        if (nameChanged) rename(device.host)
        return true
    }

    /** Un meilleur nom pour [host] (NetBIOS trouvé après coup) ; vrai si la liste a changé. */
    fun setName(host: String, name: String?, source: NameSource): Boolean {
        val n = name?.trim()?.ifEmpty { null } ?: return false
        val old = names[host]
        if (old != null && old.second >= source) return false
        names[host] = n to source
        return true
    }

    fun nameOf(host: String): String? = names[host]?.first

    fun nameSourceOf(host: String): NameSource? = names[host]?.second

    fun rename(host: String) {
        val n = names[host]?.first ?: return
        devices.entries.filter { it.key.first == host }.forEach { it.setValue(it.value.copy(name = n)) }
    }

    /** Liste triée : par nom puis par type. */
    fun snapshot(): List<DiscoveredDevice> =
        devices.values.sortedWith(compareBy({ it.name.lowercase() }, { it.host }, { it.type.ordinal }))
}
