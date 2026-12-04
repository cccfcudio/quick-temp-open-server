package app.openshelf.core.http

import java.net.URI

/**
 * Cookie-authenticated browser POSTs (pack, download, delete) must be rejected
 * when a third-party page triggered them, and accepted when the user is on this
 * server.
 *
 * Two tunnel/browser facts otherwise look like CSRF:
 * - `Referrer-Policy: no-referrer` makes a same-origin form navigation send
 *   `Origin: null` (Fetch: non-CORS, non-GET). `Sec-Fetch-Site: same-origin`
 *   is still set on HTTPS, including `*.trycloudflare.com`.
 * - cloudflared may rewrite `Host` to `127.0.0.1:<port>` and keep the public
 *   name in `X-Forwarded-Host`. That header is trusted only from loopback,
 *   which is where cloudflared connects.
 */
internal object CrossSite {
    fun isCrossSite(
        headers: Map<String, String>,
        remoteHost: String?,
        tunnelHost: String?,
    ): Boolean {
        when (headers["sec-fetch-site"]?.trim()?.lowercase()) {
            "same-origin", "same-site", "none" -> return false
            "cross-site" -> return true
            null, "" -> Unit
            else -> Unit
        }
        val origin = headers["origin"]?.trim() ?: return false
        if (origin.equals("null", ignoreCase = true)) {
            return true
        }
        val originHost = originHost(origin) ?: return true
        val candidates = ArrayList<String>(3)
        headers["host"]?.let { host ->
            val normalized = normalizeHostHeader(host)
            if (normalized.isNotEmpty()) {
                candidates.add(normalized)
            }
        }
        if (isLoopback(remoteHost)) {
            headers["x-forwarded-host"]?.let { forwarded ->
                val normalized = normalizeHostHeader(forwarded)
                if (normalized.isNotEmpty()) {
                    candidates.add(normalized)
                }
            }
            val trusted = publicHost(tunnelHost)
            if (trusted != null) {
                candidates.add(trusted)
            }
        }
        return candidates.none { it.equals(originHost, ignoreCase = true) }
    }

    fun publicHost(raw: String?): String? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val withScheme = if ("://" in text) text else "https://$text"
        return originHost(withScheme)
    }

    fun isLoopback(remote: String?): Boolean {
        val host = remote?.trim()?.lowercase() ?: return false
        return host == "127.0.0.1" ||
            host == "::1" ||
            host == "0:0:0:0:0:0:0:1" ||
            host == "localhost"
    }

    fun originHost(origin: String): String? {
        val uri = try {
            URI(origin)
        } catch (_: Exception) {
            return null
        }
        val parsed = uri.host?.lowercase() ?: return null
        if (uri.scheme.isNullOrEmpty()) {
            return null
        }
        val explicit = uri.port
        val defaultPort = explicit <= 0 ||
            (uri.scheme.equals("https", ignoreCase = true) && explicit == 443) ||
            (uri.scheme.equals("http", ignoreCase = true) && explicit == 80)
        return if (defaultPort) parsed else "$parsed:$explicit"
    }

    fun normalizeHostHeader(raw: String): String {
        val value = raw.substringBefore(',').trim().lowercase()
        if (value.isEmpty()) {
            return ""
        }
        if (value.startsWith("[")) {
            val end = value.indexOf(']')
            if (end > 0) {
                val host = value.substring(0, end + 1)
                val rest = value.substring(end + 1)
                if (rest.startsWith(":")) {
                    val port = rest.substring(1).toIntOrNull()
                    if (port != null && port != 80 && port != 443) {
                        return "$host:$port"
                    }
                }
                return host
            }
        }
        val colon = value.lastIndexOf(':')
        if (colon > 0 && value.indexOf(':') == colon) {
            val port = value.substring(colon + 1).toIntOrNull()
            if (port == 80 || port == 443) {
                return value.substring(0, colon)
            }
        }
        return value
    }
}
