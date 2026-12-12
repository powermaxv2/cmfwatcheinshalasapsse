package tools.fmc.companion.hub

import org.junit.Assert.*
import org.junit.Test

class HotspotStatsTest {
    @Test fun rejectsStaleHomeWifiNeighborsAndKeepsRealHotspotClient() {
        val neigh = """
            192.168.1.1 dev wlan0 lladdr aa:bb:cc:dd:d7:c5 STALE
            192.168.1.42 dev wlan0 lladdr 11:22:33:44:55:66 STALE
            192.168.1.88 dev wlan0 lladdr 22:33:44:55:66:77 REACHABLE
            192.168.214.12 dev wlan0 lladdr 99:88:77:66:55:44 REACHABLE
            192.168.214.99 dev wlan0 lladdr aa:aa:bb:bb:cc:cc STALE
            fe80::1 dev wlan0 lladdr 99:88:77:66:55:44 REACHABLE
        """.trimIndent()
        val list = NetParsers.parseActiveNeigh(neigh, "192.168.214.1/24", "wlan0")
        assertEquals(1, list.size)
        assertEquals("99:88:77:66:55:44", list[0].mac)
        assertEquals("192.168.214.12", list[0].ip)
    }

    @Test fun extractsZeroClientsWhenSoftApReportsZero() {
        val wifiDump = "mApInterfaceName: wlan2\nmNumConnectedClients: 0\n"
        val clients = NetParsers.extractDumpClients(wifiDump, "")
        assertNotNull(clients)
        assertEquals(0, clients!!.size)
        assertEquals("wlan2", NetParsers.extractSoftApIface(wifiDump, ""))
    }

    @Test fun extractsRealHostnameFromTetheredClient() {
        val tetherDump = "Tethered: [ap0]\nTetheredClient{macAddress=aa:bb:cc:11:22:33, addresses=[AddressInfo{address=192.168.187.44/32, hostname=MacBook-Pro}]}"
        val clients = NetParsers.extractDumpClients("", tetherDump)
        assertNotNull(clients)
        assertEquals(1, clients!!.size)
        assertEquals("MacBook-Pro", clients[0].name)
        assertEquals("ap0", NetParsers.extractSoftApIface("", tetherDump))
    }

    @Test fun sessionDeltaStartsAtZeroEvenWith36GbLifetimeInterfaceCounter() {
        val d = SessionByteTracker()
        // First observation right after hotspot start when lifetime iface counter is 36.5 GB!
        assertEquals(0L, d.update(on = true, iface = "wlan0", ifaceBytes = 39_200_000_000L, mobileBytes = 5_000_000_000L).first)
        // 12 MB transferred afterwards -> must report ~12 MB (12288 KB), NOT 36.5 GB!
        val (kb, src) = d.update(on = true, iface = "wlan0", ifaceBytes = 39_212_582_912L, mobileBytes = 5_012_582_912L)
        assertEquals(12288L, kb)
        assertEquals("wlan0", src)
        // Turn off -> resets cleanly to 0
        assertEquals(0L, d.update(on = false, iface = null, ifaceBytes = 0L, mobileBytes = 5_012_582_912L).first)
    }
}
