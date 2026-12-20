package com.allsync.discovery

import com.allsync.data.model.DiscoveredDevice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * Recherche des NAS et serveurs du réseau local (lot D, `LanDiscovery` : mDNS + sondage borné du sous-réseau +
 * NetBIOS, docs/spec/etape2.md §9).
 */
fun interface DeviceDiscovery {
    /**
     * Liste cumulée des appareils trouvés, réémise à chaque nouveauté (un appareil peut apparaître une fois par type de
     * stockage). Le flux se termine quand la recherche est finie (≈ 10 s) ; l'annuler l'arrête tout de suite. Sans Wi-Fi
     * ni Ethernet, ou sans l'autorisation réseau local, émet une liste vide et se termine.
     */
    fun discover(): Flow<List<DiscoveredDevice>>

    companion object {
        val None = DeviceDiscovery { flowOf(emptyList()) }
    }
}
