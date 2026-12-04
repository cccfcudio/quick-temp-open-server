package app.openshelf.core.tunnel

object TunnelLogParser {
    private val urlPattern = Regex("""https://[A-Za-z0-9-]+\.trycloudflare\.com""")

    fun findUrl(line: String): String? = urlPattern.find(line)?.value
}

object CloudflaredCommand {
    // Quick Tunnel defaults to QUIC. HTTP/2 over TCP is easier to keep up on mobile networks.
    // Default edge IP version is "auto" so IPv6-only cellular networks work seamlessly.
    fun arguments(originUrl: String, edgeIpVersion: String = "auto"): List<String> {
        require(originUrl.startsWith("http://127.0.0.1:") || originUrl.startsWith("http://localhost:")) {
            "隧道只可以指向本機伺服器"
        }
        val ipVersion = when (edgeIpVersion) {
            "4", "6", "auto" -> edgeIpVersion
            else -> "auto"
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
