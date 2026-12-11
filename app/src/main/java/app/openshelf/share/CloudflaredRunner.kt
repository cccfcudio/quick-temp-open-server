package app.openshelf.share

import android.content.Context
import app.openshelf.core.tunnel.CloudflaredCommand
import app.openshelf.core.tunnel.EdgeIp
import app.openshelf.core.tunnel.TunnelLogParser
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class CloudflaredRunner(private val context: Context) {
    @Volatile
    private var process: Process? = null
    private val lock = Any()

    fun start(
        originUrl: String,
        dnsServers: List<String> = emptyList(),
        edgeIpVersion: String = EdgeIp.AUTO,
        onLog: (String) -> Unit,
        onUrl: (String) -> Unit,
        onExit: (Int) -> Unit,
    ) {
        launchProcess(
            args = CloudflaredCommand.arguments(originUrl, edgeIpVersion),
            dnsServers = dnsServers,
            edgeIpVersion = edgeIpVersion,
            extraEnv = emptyMap(),
            onLog = { line ->
                onLog(line)
                val url = TunnelLogParser.findUrl(line)
                if (url != null) {
                    onUrl(url)
                }
            },
            onExit = onExit,
        )
    }

    fun startNamed(
        token: String,
        dnsServers: List<String> = emptyList(),
        edgeIpVersion: String = EdgeIp.AUTO,
        onLog: (String) -> Unit,
        onConnected: () -> Unit,
        onExit: (Int) -> Unit,
    ) {
        require(token.isNotBlank()) { "Tunnel token missing" }
        var signaled = false
        launchProcess(
            args = CloudflaredCommand.namedArguments(edgeIpVersion),
            dnsServers = dnsServers,
            edgeIpVersion = edgeIpVersion,
            extraEnv = mapOf("TUNNEL_TOKEN" to token.trim()),
            onLog = { line ->
                onLog(line)
                if (!signaled && TunnelLogParser.isNamedTunnelConnected(line)) {
                    signaled = true
                    onConnected()
                }
            },
            onExit = onExit,
        )
    }

    private fun launchProcess(
        args: List<String>,
        dnsServers: List<String>,
        edgeIpVersion: String,
        extraEnv: Map<String, String>,
        onLog: (String) -> Unit,
        onExit: (Int) -> Unit,
    ) {
        val binary = binaryFile(context) ?: throw IOException("cloudflared missing")
        val home = File(context.filesDir, "cloudflared").apply { mkdirs() }
        val command = ArrayList<String>()
        command.add(binary.absolutePath)
        command.addAll(args)
        val started = ProcessBuilder(command)
            .directory(home)
            .redirectErrorStream(true)
            .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
            .apply {
                val env = environment()
                env["HOME"] = home.absolutePath
                env["TMPDIR"] = context.cacheDir.absolutePath
                env["OPENSHELF_EDGE_IP"] = edgeIpVersion
                if (dnsServers.isNotEmpty()) {
                    env["OPENSHELF_DNS_SERVERS"] = dnsServers.joinToString(",")
                }
                for ((k, v) in extraEnv) {
                    env[k] = v
                }
            }
            .start()
        val previous = synchronized(lock) {
            val old = process
            process = started
            old
        }
        if (previous != null) {
            terminate(previous)
        }
        Thread {
            try {
                started.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line -> onLog(line) }
                }
            } catch (error: IOException) {
                onLog(error.message ?: "讀取隧道輸出失敗")
            } finally {
                val code = try {
                    started.waitFor()
                } catch (error: InterruptedException) {
                    Thread.currentThread().interrupt()
                    -1
                }
                val isCurrent = synchronized(lock) {
                    if (process === started) {
                        process = null
                        true
                    } else {
                        false
                    }
                }
                if (isCurrent) {
                    onExit(code)
                }
            }
        }.apply {
            isDaemon = true
            name = "openshelf-cloudflared"
            start()
        }
    }

    fun isAlive(): Boolean {
        val current = process ?: return false
        return try {
            current.isAlive
        } catch (error: Exception) {
            false
        }
    }

    fun stop() {
        val current = synchronized(lock) {
            val running = process
            process = null
            running
        } ?: return
        terminate(current)
    }

    private fun terminate(target: Process) {
        try {
            target.destroy()
            if (!target.waitFor(2, TimeUnit.SECONDS)) {
                target.destroyForcibly()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            target.destroyForcibly()
        } catch (_: Exception) {
            target.destroyForcibly()
        }
    }

    companion object {
        fun binaryFile(context: Context): File? {
            val file = File(context.applicationInfo.nativeLibraryDir, "libcloudflared.so")
            return if (file.isFile) file else null
        }
    }
}
