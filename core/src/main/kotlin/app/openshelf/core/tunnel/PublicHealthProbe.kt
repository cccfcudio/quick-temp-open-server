package app.openshelf.core.tunnel

import java.io.InputStream
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

data class ProbeResult(
    val statusCode: Int,
    val body: String,
)

/**
 * Orders addresses for a public /healthz probe.
 * When the tunnel was started on IPv4, do not also dial an IPv6 address:
 * a blackholed IPv6 route would consume the whole probe timeout before IPv4.
 */
object ProbeAddresses {
    fun order(addresses: List<InetAddress>, edgeIp: String): List<InetAddress> {
        val v4 = ArrayList<InetAddress>()
        val v6 = ArrayList<InetAddress>()
        for (address in addresses) {
            if (address.isAnyLocalAddress || address.isLinkLocalAddress) {
                continue
            }
            when (address) {
                is Inet4Address -> v4.add(address)
                is Inet6Address -> v6.add(address)
                else -> Unit
            }
        }
        return when (edgeIp) {
            EdgeIp.V6 -> v6 + v4
            EdgeIp.V4 -> if (v4.isNotEmpty()) v4 else v6
            else -> v4 + v6
        }
    }
}

/**
 * GET a public /healthz with a hard deadline. HTTP 200 and the body are
 * returned as-is; the caller decides whether `{"ok":true}` counts.
 * Timeouts, DNS failures, and TLS failures are status 0, not a healthy tunnel.
 */
class PublicHealthProbe(
    private val timeoutMs: Int,
    private val edgeIp: String,
    private val lookup: (String) -> List<InetAddress> = { host ->
        InetAddress.getAllByName(host).toList()
    },
) {
    fun fetch(rawUrl: String): ProbeResult {
        val started = System.nanoTime()
        fun remaining(): Int {
            val spent = ((System.nanoTime() - started) / 1_000_000L).toInt()
            return timeoutMs - spent
        }
        val uri = try {
            URI(rawUrl)
        } catch (_: Exception) {
            return ProbeResult(0, "")
        }
        val host = uri.host ?: return ProbeResult(0, "")
        val https = uri.scheme.equals("https", ignoreCase = true)
        if (!https && !uri.scheme.equals("http", ignoreCase = true)) {
            return ProbeResult(0, "")
        }
        val port = when {
            uri.port > 0 -> uri.port
            https -> 443
            else -> 80
        }
        val path = buildString {
            append(uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/")
            if (!uri.rawQuery.isNullOrEmpty()) {
                append('?').append(uri.rawQuery)
            }
        }
        val budget = remaining()
        if (budget <= 0) {
            return ProbeResult(0, "")
        }
        val addresses = try {
            lookupWithin(host, budget)
        } catch (_: Exception) {
            return ProbeResult(0, "")
        }
        val ordered = ProbeAddresses.order(addresses, edgeIp)
        if (ordered.isEmpty()) {
            return ProbeResult(0, "")
        }
        var last = ProbeResult(0, "")
        for (address in ordered) {
            val slice = remaining()
            if (slice <= 0) {
                break
            }
            last = exchange(address, port, host, path, https, slice)
            if (last.statusCode > 0) {
                return last
            }
        }
        return last
    }

    private fun lookupWithin(host: String, timeoutMs: Int): List<InetAddress> {
        var resolved: List<InetAddress>? = null
        var failed = false
        val worker = Thread({
            try {
                resolved = lookup(host)
            } catch (_: Exception) {
                failed = true
            }
        }, "openshelf-probe-dns")
        worker.isDaemon = true
        worker.start()
        worker.join(timeoutMs.toLong())
        if (worker.isAlive) {
            worker.interrupt()
            return emptyList()
        }
        if (failed) {
            return emptyList()
        }
        return resolved ?: emptyList()
    }

    private fun exchange(
        address: InetAddress,
        port: Int,
        host: String,
        path: String,
        https: Boolean,
        timeoutMs: Int,
    ): ProbeResult {
        var socket: Socket? = null
        return try {
            val tcp = Socket()
            socket = tcp
            tcp.connect(InetSocketAddress(address, port), timeoutMs)
            tcp.soTimeout = timeoutMs
            if (https) {
                val ssl = SSLContext.getDefault().socketFactory.createSocket(tcp, host, port, true) as SSLSocket
                socket = ssl
                val params = ssl.sslParameters
                params.serverNames = listOf(SNIHostName(host))
                ssl.sslParameters = params
                ssl.soTimeout = timeoutMs
                ssl.startHandshake()
                val verified = HttpsURLConnection.getDefaultHostnameVerifier().verify(host, ssl.session)
                if (!verified) {
                    return ProbeResult(0, "")
                }
            }
            val connected = socket ?: return ProbeResult(0, "")
            writeRequest(connected, host, path)
            readResponse(connected.getInputStream())
        } catch (_: Exception) {
            ProbeResult(0, "")
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
                // The probe is finished either way.
            }
        }
    }

    private fun writeRequest(socket: Socket, host: String, path: String) {
        val request = "GET $path HTTP/1.1\r\nHost: $host\r\nConnection: close\r\nAccept: application/json\r\n\r\n"
        val output = socket.getOutputStream()
        output.write(request.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    private fun readResponse(input: InputStream): ProbeResult {
        val header = readHeader(input) ?: return ProbeResult(0, "")
        val lines = header.split("\r\n")
        val status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: return ProbeResult(0, "")
        var length = 0
        for (line in lines.drop(1)) {
            val colon = line.indexOf(':')
            if (colon <= 0) {
                continue
            }
            val name = line.substring(0, colon).trim()
            if (name.equals("Content-Length", ignoreCase = true)) {
                length = line.substring(colon + 1).trim().toIntOrNull() ?: 0
            }
        }
        val body = if (length > 0) {
            readLimited(input, length.coerceAtMost(MAX_BODY))
        } else {
            readLimited(input, MAX_BODY)
        }
        return ProbeResult(status, body)
    }

    private fun readHeader(input: InputStream): String? {
        val out = ByteArray(MAX_HEADER)
        var size = 0
        while (size < MAX_HEADER) {
            val value = input.read()
            if (value < 0) {
                return if (size == 0) null else String(out, 0, size, Charsets.ISO_8859_1)
            }
            out[size] = value.toByte()
            size += 1
            if (size >= 4 &&
                out[size - 4] == '\r'.code.toByte() &&
                out[size - 3] == '\n'.code.toByte() &&
                out[size - 2] == '\r'.code.toByte() &&
                out[size - 1] == '\n'.code.toByte()
            ) {
                return String(out, 0, size, Charsets.ISO_8859_1)
            }
        }
        return null
    }

    private fun readLimited(input: InputStream, max: Int): String {
        if (max <= 0) {
            return ""
        }
        val out = ByteArray(max)
        var offset = 0
        while (offset < max) {
            val count = input.read(out, offset, max - offset)
            if (count < 0) {
                break
            }
            offset += count
        }
        return if (offset == 0) "" else String(out, 0, offset, Charsets.UTF_8)
    }

    private companion object {
        const val MAX_HEADER = 8192
        const val MAX_BODY = 512
    }
}
