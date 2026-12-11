package app.openshelf.core.tunnel

import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress

object TunnelLogParser {
    private val urlPattern = Regex("""https://[A-Za-z0-9-]+\.trycloudflare\.com""")
    private val ansiCsi = Regex("""\u001B\[[0-9;?]*[ -/]*[@-~]""")
    private val ansiOsc = Regex("""\u001B\][^\u0007]*?(?:\u0007|\u001B\\)""")

    /** Strip ANSI color and hyperlink sequences so a URL split by escapes still matches. */
    fun clean(line: String): String {
        val withoutOsc = ansiOsc.replace(line, "")
        return ansiCsi.replace(withoutOsc, "").replace("\r", "")
    }

    fun findUrl(line: String): String? = urlPattern.find(clean(line))?.value

    /** Matches cloudflared's log message when a named tunnel establishes a connection to Cloudflare edge. */
    fun isNamedTunnelConnected(line: String): Boolean {
        val text = clean(line)
        return text.contains("Registered tunnel connection", ignoreCase = true) ||
            text.contains("Connection registered", ignoreCase = true)
    }
}

object TunnelUrl {
    /**
     * Normalizes a user-supplied custom domain/URL for a Cloudflare Named Tunnel.
     * Accepts "phone.example.com" or "https://phone.example.com/" and returns "https://phone.example.com".
     * Returns null if blank or invalid.
     */
    fun normalizeCustomUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) {
            return null
        }
        val withScheme = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "https://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "https://" + trimmed.substring(7)
            trimmed.contains("://") -> return null
            else -> "https://$trimmed"
        }
        val cleaned = withScheme.trimEnd('/')
        val hostPart = cleaned.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (hostPart.isEmpty() || hostPart.any { it.isWhitespace() || it == '@' || it == '\\' }) {
            return null
        }
        if (!hostPart.contains('.')) {
            return null
        }
        return "https://$hostPart"
    }
}

object EdgeIp {
    const val V4 = "4"
    const val V6 = "6"
    const val AUTO = "auto"

    /**
     * Prefer IPv4 whenever the active network has a usable IPv4 address so
     * IPv4-only Wi-Fi does not stall on IPv6. Use IPv6 only when the network
     * is IPv6-only. Otherwise leave the choice to cloudflared.
     */
    fun select(hasIpv4: Boolean, hasIpv6: Boolean): String = when {
        hasIpv4 -> V4
        hasIpv6 -> V6
        else -> AUTO
    }

    fun selectFrom(addresses: Iterable<InetAddress>): String {
        var hasIpv4 = false
        var hasIpv6 = false
        for (address in addresses) {
            if (isUsefulIpv4(address)) {
                hasIpv4 = true
            } else if (isUsefulIpv6(address)) {
                hasIpv6 = true
            }
        }
        return select(hasIpv4, hasIpv6)
    }

    private fun isUsefulIpv4(address: InetAddress): Boolean {
        return address is Inet4Address && isRoutable(address)
    }

    private fun isUsefulIpv6(address: InetAddress): Boolean {
        return address is Inet6Address && isRoutable(address)
    }

    /**
     * Private IPv4 (10/8, 172.16/12, 192.168/16) is routable on Wi-Fi.
     * [InetAddress.isSiteLocalAddress] is true for those ranges, so it must not
     * be used as an exclusion. Link-local (169.254/16 and fe80::/10) is not a
     * path to the Cloudflare edge.
     */
    private fun isRoutable(address: InetAddress): Boolean {
        return !address.isLoopbackAddress &&
            !address.isLinkLocalAddress &&
            !address.isAnyLocalAddress &&
            !address.isMulticastAddress
    }
}

object CloudflaredCommand {
    // Quick Tunnel defaults to QUIC. HTTP/2 over TCP is easier to keep up on mobile networks.
    // Pass EdgeIp.selectFrom(active link addresses). Unknown values fall back to auto.
    fun arguments(originUrl: String, edgeIpVersion: String = EdgeIp.AUTO): List<String> {
        require(originUrl.startsWith("http://127.0.0.1:") || originUrl.startsWith("http://localhost:")) {
            "隧道只可以指向本機伺服器"
        }
        val ipVersion = when (edgeIpVersion) {
            EdgeIp.V4, EdgeIp.V6, EdgeIp.AUTO -> edgeIpVersion
            else -> EdgeIp.AUTO
        }
        return listOf(
            "tunnel",
            "--no-autoupdate",
            "--protocol",
            "http2",
            "--edge-ip-version",
            ipVersion,
            "--loglevel",
            "info",
            "--url",
            originUrl,
        )
    }

    /**
     * Builds arguments for a Cloudflare Named Tunnel using a connector token.
     * The token itself is passed via TUNNEL_TOKEN environment variable so it does not appear in process args.
     */
    fun namedArguments(edgeIpVersion: String = EdgeIp.AUTO): List<String> {
        val ipVersion = when (edgeIpVersion) {
            EdgeIp.V4, EdgeIp.V6, EdgeIp.AUTO -> edgeIpVersion
            else -> EdgeIp.AUTO
        }
        return listOf(
            "tunnel",
            "--no-autoupdate",
            "--protocol",
            "http2",
            "--edge-ip-version",
            ipVersion,
            "--loglevel",
            "info",
            "run",
        )
    }
}

object TunnelHealth {
    /**
     * Only HTTP 200 with a JSON {"ok":true} payload proves end-to-end reachability
     * through Cloudflare edge all the way to our local /healthz endpoint.
     * Edge 502/503/530 errors must NOT be treated as healthy.
     */
    fun isHealthyHealthz(statusCode: Int, body: String): Boolean {
        if (statusCode != 200) {
            return false
        }
        return body.contains("\"ok\"") && body.contains("true")
    }
}

enum class HealthVerdict {
    HEALTHY,
    DEGRADED,
    FAILED,
}

class TunnelHealthTracker(
    private val maxConsecutiveFailures: Int = 3,
) {
    private var consecutiveFailures: Int = 0

    @Synchronized
    fun recordSuccess(): HealthVerdict {
        consecutiveFailures = 0
        return HealthVerdict.HEALTHY
    }

    @Synchronized
    fun recordFailure(): HealthVerdict {
        consecutiveFailures += 1
        return if (consecutiveFailures >= maxConsecutiveFailures) {
            HealthVerdict.FAILED
        } else {
            HealthVerdict.DEGRADED
        }
    }

    @Synchronized
    fun reset() {
        consecutiveFailures = 0
    }

    @Synchronized
    fun failures(): Int = consecutiveFailures
}
