package app.openshelf.share

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import app.openshelf.OpenShelfApp
import app.openshelf.R
import app.openshelf.core.auth.PasswordGenerator
import app.openshelf.core.http.ShareHttpServer
import app.openshelf.core.tunnel.FailureEffect
import app.openshelf.core.tunnel.HealthVerdict
import app.openshelf.core.tunnel.TunnelHealth
import app.openshelf.core.tunnel.TunnelHealthTracker
import app.openshelf.core.tunnel.TunnelSession
import app.openshelf.core.tunnel.TunnelTiming
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ServerPhase {
    STOPPED,
    RUNNING,
}

sealed interface TunnelPhase {
    data object Idle : TunnelPhase
    data object Starting : TunnelPhase
    data object Up : TunnelPhase
    data class Unreachable(val message: String) : TunnelPhase
    data object BinaryMissing : TunnelPhase
    data class Failed(val message: String) : TunnelPhase
}

data class ShareUiState(
    val phase: ServerPhase = ServerPhase.STOPPED,
    val port: Int = 0,
    val lanHosts: List<String> = emptyList(),
    val error: String? = null,
    val tunnelPhase: TunnelPhase = TunnelPhase.Idle,
    val publicUrl: String? = null,
    val tunnelLog: String = "",
)

object ShareHub {
    private lateinit var app: Context
    private lateinit var prefs: ShelfPrefs
    private val main = Handler(Looper.getMainLooper())
    private val stateFlow = MutableStateFlow(ShareUiState())
    private var server: ShareHttpServer? = null
    private var runner: CloudflaredRunner? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var listener: ((ShareUiState) -> Unit)? = null
    private val session = TunnelSession(maxAutoRestarts = MAX_AUTO_RESTARTS)
    private val healthTracker = TunnelHealthTracker(MAX_CONSECUTIVE_FAILURES)
    private val healthExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openshelf-tunnel-health").apply { isDaemon = true }
    }

    val state: StateFlow<ShareUiState> = stateFlow.asStateFlow()

    fun attach(application: OpenShelfApp) {
        app = application.applicationContext
        prefs = application.prefs
    }

    fun setListener(callback: ((ShareUiState) -> Unit)?) {
        listener = callback
    }

    fun invalidateSessions() {
        synchronized(this) {
            server?.invalidateSessions()
        }
    }

    fun ensureServer(): String? = synchronized(this) { ensureServerUnlocked() }

    fun refreshLan() {
        synchronized(this) {
            if (server == null) {
                return
            }
            publish(stateFlow.value.copy(lanHosts = NetInfo.lanHosts()))
        }
    }

    fun startTunnel() {
        startTunnelInternal(isAutoRestart = false)
    }

    private fun startTunnelInternal(isAutoRestart: Boolean) {
        val launchInfo = synchronized(this) {
            if (prefs.currentPassword().isEmpty()) {
                prefs.setPassword(PasswordGenerator.generate())
            }
            val failure = ensureServerUnlocked()
            if (failure != null) {
                return
            }
            if (!isAutoRestart && !session.canStartFresh()) {
                return
            }
            if (CloudflaredRunner.binaryFile(app) == null) {
                publish(stateFlow.value.copy(tunnelPhase = TunnelPhase.BinaryMissing, publicUrl = null))
                return
            }
            val generation = session.beginTunnel(autoRestart = isAutoRestart) ?: return
            healthTracker.reset()
            prefs.setTunnelWanted(true)
            val previousRunner = runner
            runner = null
            publish(
                stateFlow.value.copy(
                    tunnelPhase = TunnelPhase.Starting,
                    publicUrl = null,
                    tunnelLog = session.log,
                    error = null,
                ),
            )
            val port = server?.port ?: return
            Triple("http://127.0.0.1:$port", generation, previousRunner)
        }
        val (origin, generation, previousRunner) = launchInfo
        previousRunner?.stop()
        val dnsServers = NetInfo.dnsServers(app)
        val edgeIpVersion = NetInfo.edgeIpVersion(app)
        val cloudflared = CloudflaredRunner(app)
        synchronized(this) {
            if (!session.isCurrent(generation)) {
                return
            }
            runner = cloudflared
            session.appendLog(generation, "edge-ip-version $edgeIpVersion")
            publish(stateFlow.value.copy(tunnelLog = session.log, publicUrl = session.publicUrl))
            scheduleStartupTimeoutLocked(generation)
        }
        try {
            cloudflared.start(
                originUrl = origin,
                dnsServers = dnsServers,
                edgeIpVersion = edgeIpVersion,
                onLog = { line -> onLog(generation, line) },
                onUrl = { url -> onUrl(generation, url) },
                onExit = { code -> onExit(generation, code) },
            )
        } catch (error: IOException) {
            val work = synchronized(this) {
                captureFailure(
                    generation,
                    FailureKind.PROCESS_EXIT,
                    error.message ?: app.getString(R.string.tunnel_failed),
                )
            }
            finishFailure(work)
        }
    }

    fun stopTunnel() {
        val current = synchronized(this) {
            val stopServer = session.userRequestsStop()
            healthTracker.reset()
            if (stopServer) {
                return@synchronized null to true
            }
            prefs.setTunnelWanted(false)
            val running = runner
            runner = null
            publish(stateFlow.value.copy(tunnelPhase = TunnelPhase.Idle, publicUrl = null, tunnelLog = ""))
            running to false
        }
        if (current.second) {
            // User asked to stop a tunnel that owns this session → stop the local server too.
            release(clearWanted = true, error = null)
            return
        }
        current.first?.stop()
    }

    fun stopAll() {
        release(clearWanted = true)
    }

    fun releaseForRestart() {
        val alreadyStopped = synchronized(this) { server == null && runner == null }
        if (alreadyStopped) {
            return
        }
        release(clearWanted = false)
    }

    private fun release(clearWanted: Boolean, error: String? = null) {
        val current = synchronized(this) {
            session.releaseAll()
            healthTracker.reset()
            if (clearWanted) {
                prefs.setTunnelWanted(false)
            }
            val running = runner
            runner = null
            server?.stop()
            server = null
            releaseLocks()
            publish(ShareUiState(error = error))
            running
        }
        current?.stop()
    }

    private fun ensureServerUnlocked(): String? {
        if (server != null) {
            session.markServerRunning(true)
            return null
        }
        val http = ShareHttpServer(
            store = AndroidFileStore(app) { prefs.currentMounts() },
            password = { prefs.currentPassword() },
            username = { prefs.currentUsername() },
            requestedPort = prefs.currentPort(),
            log = { line -> android.util.Log.i(TAG, line) },
            authFailDelayMs = 200L,
            preview = AndroidJpegPreview.get(app),
        )
        try {
            http.start()
        } catch (error: IOException) {
            val message = app.getString(R.string.error_bind, prefs.currentPort())
            publish(ShareUiState(error = message))
            return message
        }
        server = http
        session.markServerRunning(true)
        acquireLocks()
        publish(
            stateFlow.value.copy(
                phase = ServerPhase.RUNNING,
                port = http.port,
                lanHosts = NetInfo.lanHosts(),
                error = null,
            ),
        )
        return null
    }

    private fun onLog(generation: Int, line: String) {
        synchronized(this) {
            if (!session.appendLog(generation, line)) {
                return
            }
            publish(stateFlow.value.copy(tunnelLog = session.log, publicUrl = session.publicUrl))
        }
    }

    private fun onUrl(generation: Int, url: String) {
        synchronized(this) {
            if (!session.acceptUrl(generation, url)) {
                return
            }
            healthTracker.reset()
            publish(
                stateFlow.value.copy(
                    tunnelPhase = TunnelPhase.Up,
                    publicUrl = url,
                    error = null,
                    tunnelLog = session.log,
                ),
            )
            scheduleHealthCheckLocked(generation = generation, delayMs = HEALTH_INTERVAL_MS)
        }
    }

    private fun onExit(generation: Int, code: Int) {
        val work = synchronized(this) {
            captureFailure(generation, FailureKind.PROCESS_EXIT, app.getString(R.string.tunnel_exit, code))
        }
        finishFailure(work)
    }

    private fun scheduleStartupTimeoutLocked(generation: Int) {
        main.postDelayed(
            {
                val work = synchronized(this) {
                    captureFailure(
                        generation,
                        FailureKind.STARTUP_TIMEOUT,
                        app.getString(R.string.tunnel_startup_timeout),
                    )
                }
                finishFailure(work)
            },
            TunnelTiming.STARTUP_TIMEOUT_MS,
        )
    }

    private fun scheduleHealthCheckLocked(generation: Int, delayMs: Long) {
        main.postDelayed({ runHealthCheck(generation) }, delayMs)
    }

    private fun runHealthCheck(generation: Int) {
        val snapshot = synchronized(this) {
            if (!session.isCurrent(generation) || !session.isEstablished()) {
                return
            }
            val url = session.publicUrl ?: return
            val alive = runner?.isAlive() == true
            Triple(url, alive, generation)
        }
        healthExecutor.execute {
            val (url, processAlive, gen) = snapshot
            if (!processAlive) {
                val work = synchronized(this) {
                    captureFailure(
                        gen,
                        FailureKind.ESTABLISHED,
                        app.getString(R.string.tunnel_health_process_dead),
                    )
                }
                finishFailure(work)
                return@execute
            }
            val healthy = probeHealthz(url)
            if (!healthy) {
                val verdict = healthTracker.recordFailure()
                if (verdict == HealthVerdict.FAILED) {
                    val work = synchronized(this) {
                        captureFailure(
                            gen,
                            FailureKind.ESTABLISHED,
                            app.getString(R.string.tunnel_health_http_fail),
                        )
                    }
                    finishFailure(work)
                    return@execute
                }
                synchronized(this) {
                    if (!session.markDegraded(gen)) {
                        return@synchronized
                    }
                    publish(
                        stateFlow.value.copy(
                            tunnelPhase = TunnelPhase.Unreachable(
                                app.getString(R.string.tunnel_retrying, healthTracker.failures(), MAX_CONSECUTIVE_FAILURES),
                            ),
                            tunnelLog = session.log,
                        ),
                    )
                    scheduleHealthCheckLocked(generation = gen, delayMs = HEALTH_RETRY_MS)
                }
                return@execute
            }
            healthTracker.recordSuccess()
            synchronized(this) {
                val wasUnreachable = stateFlow.value.tunnelPhase is TunnelPhase.Unreachable
                if (!session.markRecovered(gen)) {
                    return@synchronized
                }
                if (wasUnreachable) {
                    publish(
                        stateFlow.value.copy(
                            tunnelPhase = TunnelPhase.Up,
                            error = null,
                            tunnelLog = session.log,
                        ),
                    )
                }
                scheduleHealthCheckLocked(generation = gen, delayMs = HEALTH_INTERVAL_MS)
            }
        }
    }

    private fun probeHealthz(publicUrl: String): Boolean {
        val target = publicUrl.trimEnd('/') + "/healthz"
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(target).openConnection() as HttpURLConnection).apply {
                connectTimeout = HEALTH_TIMEOUT_MS
                readTimeout = HEALTH_TIMEOUT_MS
                requestMethod = "GET"
                instanceFollowRedirects = false
                useCaches = false
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.use { input ->
                val buf = ByteArray(256)
                val read = input.read(buf)
                if (read > 0) String(buf, 0, read, Charsets.UTF_8) else ""
            } ?: ""
            TunnelHealth.isHealthyHealthz(code, body)
        } catch (error: Exception) {
            android.util.Log.i(TAG, "tunnel probe fail $target: ${error.message}")
            false
        } finally {
            connection?.disconnect()
        }
    }

    private fun publish(next: ShareUiState) {
        stateFlow.value = next
        val callback = listener
        if (callback != null) {
            main.post { callback(next) }
        }
    }

    /**
     * Apply a tunnel failure. Caller must hold the ShareHub lock.
     * A start that never produced a public URL keeps the local HTTP server.
     * After the tunnel has been up, limited auto-reconnect still applies, and
     * exhausted retries may stop the bound session.
     */
    private fun captureFailure(generation: Int, kind: FailureKind, reason: String): FailureWork {
        val effect = when (kind) {
            FailureKind.STARTUP_TIMEOUT -> session.onStartupTimeout(generation)
            FailureKind.PROCESS_EXIT -> session.onProcessExit(generation)
            FailureKind.ESTABLISHED -> session.onEstablishedFailure(generation)
        }
        val running = if (effect is FailureEffect.Ignored) {
            null
        } else {
            val current = runner
            runner = null
            current
        }
        when (effect) {
            FailureEffect.Ignored -> Unit
            FailureEffect.KeptServer -> {
                prefs.setTunnelWanted(false)
                publish(
                    stateFlow.value.copy(
                        tunnelPhase = TunnelPhase.Failed(
                            app.getString(R.string.tunnel_start_failed_server_kept, reason),
                        ),
                        publicUrl = null,
                        tunnelLog = session.log,
                        error = null,
                    ),
                )
            }
            is FailureEffect.Restart -> {
                publish(
                    stateFlow.value.copy(
                        tunnelPhase = TunnelPhase.Unreachable(
                            app.getString(R.string.tunnel_reconnecting, effect.attempt, MAX_AUTO_RESTARTS),
                        ),
                        tunnelLog = session.log,
                    ),
                )
            }
            FailureEffect.StoppedBoundSession -> Unit
        }
        return FailureWork(effect, running, reason)
    }

    private fun finishFailure(work: FailureWork) {
        when (val effect = work.effect) {
            FailureEffect.Ignored -> Unit
            FailureEffect.KeptServer -> work.runner?.stop()
            is FailureEffect.Restart -> {
                val nextGen = effect.nextGeneration
                healthExecutor.execute {
                    work.runner?.stop()
                    main.postDelayed(
                        {
                            val shouldRestart = synchronized(this) {
                                nextGen == session.generation && !session.stopRequested && server != null
                            }
                            if (shouldRestart) {
                                startTunnelInternal(isAutoRestart = true)
                            }
                        },
                        AUTO_RESTART_DELAY_MS,
                    )
                }
            }
            FailureEffect.StoppedBoundSession -> {
                work.runner?.stop()
                release(
                    clearWanted = true,
                    error = app.getString(R.string.tunnel_stopped_all, work.reason),
                )
            }
        }
    }

    private fun acquireLocks() {
        try {
            acquireLocksUnsafe()
        } catch (error: RuntimeException) {
            android.util.Log.w(TAG, "wake lock", error)
        }
    }

    private fun acquireLocksUnsafe() {
        if (wakeLock == null) {
            val power = app.getSystemService(PowerManager::class.java)
            val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "openshelf:share")
            lock.setReferenceCounted(false)
            lock.acquire(12L * 60L * 60L * 1000L)
            wakeLock = lock
        }
        if (wifiLock == null) {
            val wifi = app.getSystemService(WifiManager::class.java) ?: return
            val lock = if (android.os.Build.VERSION.SDK_INT >= 29) {
                wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "openshelf")
            } else {
                @Suppress("DEPRECATION")
                wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "openshelf")
            }
            lock.setReferenceCounted(false)
            lock.acquire()
            wifiLock = lock
        }
    }

    private fun releaseLocks() {
        wakeLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
        wakeLock = null
        wifiLock?.let { lock ->
            if (lock.isHeld) {
                lock.release()
            }
        }
        wifiLock = null
    }

    private enum class FailureKind {
        STARTUP_TIMEOUT,
        PROCESS_EXIT,
        ESTABLISHED,
    }

    private data class FailureWork(
        val effect: FailureEffect,
        val runner: CloudflaredRunner?,
        val reason: String,
    )

    private const val TAG = "QuickTemp"
    private const val HEALTH_INTERVAL_MS = 60_000L
    private const val HEALTH_RETRY_MS = 15_000L
    private const val HEALTH_TIMEOUT_MS = 12_000
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val MAX_AUTO_RESTARTS = 2
    private const val AUTO_RESTART_DELAY_MS = 5_000L
}
