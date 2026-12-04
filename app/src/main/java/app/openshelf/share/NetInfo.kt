package app.openshelf.share

import android.content.Context
import android.net.ConnectivityManager
import app.openshelf.core.tunnel.EdgeIp
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface

object NetInfo {
    fun lanHosts(): List<String> {
        val hosts = ArrayList<String>()
        val interfaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
        for (iface in interfaces) {
            if (!iface.isUp || iface.isLoopback) {
                continue
            }
            for (address in iface.inetAddresses) {
                if (address is Inet4Address && !address.isLoopbackAddress) {
                    val host = address.hostAddress ?: continue
                    if (host != "0.0.0.0") {
                        hosts.add(host)
                    }
                }
            }
        }
        return hosts.distinct().sortedByDescending { privateLan(it) }
    }

    /**
     * IPv4 when the active network has a usable IPv4 address, IPv6 when it is
     * IPv6-only, otherwise cloudflared's auto selection.
     */
    fun edgeIpVersion(context: Context): String {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return EdgeIp.AUTO
            val network = cm.activeNetwork ?: return EdgeIp.AUTO
            val props = cm.getLinkProperties(network) ?: return EdgeIp.AUTO
            val addresses = ArrayList<InetAddress>()
            for (link in props.linkAddresses) {
                addresses.add(link.address)
            }
            EdgeIp.selectFrom(addresses)
        } catch (_: Exception) {
            EdgeIp.AUTO
        }
    }

    fun dnsServers(context: Context): List<String> {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
            val network = cm.activeNetwork ?: return emptyList()
            val props = cm.getLinkProperties(network) ?: return emptyList()
            props.dnsServers.mapNotNull { addr ->
                if (addr.isLoopbackAddress || addr.isAnyLocalAddress) {
                    return@mapNotNull null
                }
                val raw = addr.hostAddress?.substringBefore('%')?.trim().orEmpty()
                if (raw.isEmpty()) {
                    null
                } else if (addr is Inet6Address) {
                    "[$raw]:53"
                } else {
                    "$raw:53"
                }
            }.distinct()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun privateLan(ip: String): Boolean {
        if (ip.startsWith("10.") || ip.startsWith("192.168.")) {
            return true
        }
        if (!ip.startsWith("172.")) {
            return false
        }
        val second = ip.split('.').getOrNull(1)?.toIntOrNull() ?: return false
        return second in 16..31
    }
}
