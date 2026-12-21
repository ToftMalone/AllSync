package com.allsync.discovery

import com.allsync.data.model.DiscoveredDevice
import com.allsync.data.model.StorageType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryRulesTest {
    @Test
    fun mdns_types_map_to_storage_types() {
        assertEquals(MdnsKind(StorageType.SMB, false), DiscoveryRules.kindOf("_smb._tcp."))
        assertEquals(MdnsKind(StorageType.SFTP, true), DiscoveryRules.kindOf("._ssh._tcp"))
        assertEquals(MdnsKind(StorageType.SFTP, true), DiscoveryRules.kindOf("_sftp-ssh._tcp"))
        assertEquals(MdnsKind(StorageType.WEBDAV, false), DiscoveryRules.kindOf("_webdav._tcp"))
        assertEquals(MdnsKind(StorageType.WEBDAV, true), DiscoveryRules.kindOf("_webdavs._tcp"))
        assertEquals(MdnsKind(StorageType.FTP, false), DiscoveryRules.kindOf("_ftp._tcp"))
        assertNull(DiscoveryRules.kindOf("_ipp._tcp"))
    }

    @Test
    fun an_address_never_mixes_two_records() {
        val plain = DiscoveredDevice("nas", StorageType.WEBDAV, "10.0.0.2", port = 5005, path = "/dav")
        val secure = DiscoveredDevice("nas", StorageType.WEBDAV, "10.0.0.2", port = 5006, secure = true)
        for (order in listOf(listOf(plain, secure), listOf(secure, plain))) {
            val book = DeviceBook()
            order.forEach { book.add(it, NameSource.Mdns) }
            // Le port chiffré avec https, sans le chemin de l'adresse en clair.
            assertEquals(listOf(secure), book.snapshot())
        }
        // Le sondage https sans port ne reprend pas le port en clair.
        val book = DeviceBook()
        book.add(plain, NameSource.Mdns)
        book.add(DiscoveredDevice("nas", StorageType.WEBDAV, "10.0.0.2", path = "/remote.php/webdav", secure = true), NameSource.Mdns)
        val d = book.snapshot().single()
        assertNull(d.port)
        assertTrue(d.secure)
        assertEquals("/remote.php/webdav", d.path)
    }

    @Test
    fun txt_path() {
        assertEquals("/remote.php/webdav", DiscoveryRules.txtPath(mapOf("path" to "remote.php/webdav".toByteArray())))
        assertEquals("/dav", DiscoveryRules.txtPath(mapOf("PATH" to "/dav".toByteArray())))
        assertNull(DiscoveryRules.txtPath(mapOf("path" to "/".toByteArray())))
        assertNull(DiscoveryRules.txtPath(mapOf("u" to "x".toByteArray())))
    }

    @Test
    fun subnet_is_capped_to_a_slash_24_without_self() {
        val hosts = DiscoveryRules.subnetHosts("192.168.1.42", 16)
        assertEquals(253, hosts.size)
        assertEquals("192.168.1.1", hosts.first())
        assertEquals("192.168.1.254", hosts.last())
        assertFalse("192.168.1.42" in hosts)
        assertEquals(listOf("10.0.0.1", "10.0.0.3", "10.0.0.4", "10.0.0.5", "10.0.0.6"), DiscoveryRules.subnetHosts("10.0.0.2", 29))
        assertTrue(DiscoveryRules.subnetHosts("pas une ip", 24).isEmpty())
    }

    @Test
    fun webdav_detection() {
        assertTrue(DiscoveryRules.isDavHeader("1, 2, 3"))
        assertTrue(DiscoveryRules.isDavHeader("1,2, access-control"))
        assertFalse(DiscoveryRules.isDavHeader(null))
        assertFalse(DiscoveryRules.isDavHeader("access-control"))
        assertTrue(DiscoveryRules.isNextcloudStatus(401))
        assertTrue(DiscoveryRules.isNextcloudStatus(207))
        assertFalse(DiscoveryRules.isNextcloudStatus(404))
    }

    @Test
    fun netbios_name_is_read_from_a_node_status_answer() {
        val answer = ByteArray(57 + 2 * 18)
        answer[56] = 2
        // 1er nom : groupe « WORKGROUP » (ignoré), 2e : nom unique « NAS-SALON ».
        "WORKGROUP".toByteArray().copyInto(answer, 57)
        for (i in 57 + 9 until 57 + 15) answer[i] = ' '.code.toByte()
        answer[57 + 16] = 0x80.toByte()
        val at = 57 + 18
        "NAS-SALON".padEnd(15).toByteArray().copyInto(answer, at)
        answer[at + 15] = 0
        assertEquals("NAS-SALON", DiscoveryRules.nbName(answer))
        assertNull(DiscoveryRules.nbName(ByteArray(10)))
        assertEquals(50, DiscoveryRules.NbStat.size)
    }

    @Test
    fun names() {
        assertEquals("NAS Salon", DiscoveryRules.cleanServiceName("NAS\\032Salon"))
        assertEquals("nas", DiscoveryRules.reverseName("nas.local.", "192.168.1.2"))
        assertNull(DiscoveryRules.reverseName("192.168.1.2", "192.168.1.2"))
    }

    @Test
    fun device_book_dedups_and_keeps_the_best_name() {
        val book = DeviceBook()
        assertTrue(book.add(DiscoveredDevice("192.168.1.5", StorageType.SMB, "192.168.1.5"), NameSource.Ip))
        assertTrue(book.add(DiscoveredDevice("NAS Salon", StorageType.WEBDAV, "192.168.1.5", path = "/dav"), NameSource.Mdns))
        // Même hôte et même type : pas de doublon, rien ne change.
        assertFalse(book.add(DiscoveredDevice("192.168.1.5", StorageType.SMB, "192.168.1.5"), NameSource.Ip))
        val list = book.snapshot()
        assertEquals(2, list.size)
        assertTrue(list.all { it.name == "NAS Salon" })
        // NetBIOS l'emporte sur mDNS, et le chemin déjà connu est gardé.
        assertTrue(book.add(DiscoveredDevice("NASSALON", StorageType.WEBDAV, "192.168.1.5"), NameSource.NetBios))
        val after = book.snapshot()
        assertTrue(after.all { it.name == "NASSALON" })
        assertEquals("/dav", after.first { it.type == StorageType.WEBDAV }.path)
        // Un nom moins bon ne remplace pas.
        assertFalse(book.add(DiscoveredDevice("nas", StorageType.SMB, "192.168.1.5"), NameSource.ReverseDns))
    }
}
