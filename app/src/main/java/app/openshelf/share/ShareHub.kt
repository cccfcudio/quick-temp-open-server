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
import app.openshelf.core.tunnel.EdgeIp
import app.openshelf.core.tunnel.PublicHealthProbe
import app.openshelf.core.tunnel.TunnelHealth
import app.openshelf.core.tunnel.TunnelHealthTracker
import app.openshelf.core.tunnel.TunnelRateLimit
import app.openshelf.core.tunnel.TunnelRunPhase
import app.openshelf.core.tunnel.TunnelSession
import app.openshelf.core.tunnel.TunnelTiming
import java.io.IOException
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
    data object Confirming : TunnelPhase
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
    private var probeSerial: Int = 0
    private var edgeIpVersion: String = EdgeIp.AUTO
    private val healthExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "openshelf-tunnel-health").apply { isDaemon = true }
    }

    val state: StateFlow<ShareUiState> = stateFlow.asStateFlow()

    fun attach(application: OpenShelfApp) {
        app = application.applicationContext
        prefs = application.prefs
        session.restoreRateLimit(prefs.tunnelCooldownUntil(), prefs.tunnelCooldownStrikes())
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
            val blockedFor = session.rateLimitRemainingMs()
            if (blockedFor > 0L) {
                prefs.setTunnelWanted(false)
                publishRateLimitLocked(blockedFor)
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
        val selectedEdge = NetInfo.edgeIpVersion(app)
        val cloudflared = CloudflaredRunner(app)
        synchronized(this) {
            if (!session.isCurrent(generation)) {
                return
            }
            runner = cloudflared
            edgeIpVersion = selectedEdge
            session.appendLog(generation, "edge-ip-version $selectedEdge")
            publish(stateFlow.value.copy(tunnelLog = session.log, publicUrl = session.publicUrl))
            scheduleStartupTimeoutLocked(generation)
        }
        try {
            cloudflared.start(
                originUrl = origin,
                dnsServers = dnsServers,
                edgeIpVersion = selectedEdge,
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
            if (TunnelRateLimit.isProvisioningLimit(line)) {
                prefs.setTunnelCooldown(session.rateLimitedUntilEpochMs, session.rateLimitStrikes)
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
                    tunnelPhase = TunnelPhase.Confirming,
                    publicUrl = url,
                    error = null,
                    tunnelLog = session.log,
                ),
            )
            scheduleHealthCheckLocked(generation = generation, delayMs = TunnelTiming.CONFIRM_INITIAL_DELAY_MS)
        }
    }

    private fun onExit(generation: Int, code: Int) {
        val work = synchronized(this) {
            val remaining = session.rateLimitRemainingMs()
            if (remaining > 0L) {
                captureFailure(
                    generation,
                    FailureKind.PROCESS_EXIT,
                    app.getString(R.string.tunnel_rate_limited, cooldownSeconds(remaining)),
                    standalone = true,
                )
            } else {
                captureFailure(generation, FailureKind.PROCESS_EXIT, app.getString(R.string.tunnel_exit, code))
            }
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
        val serial = ++probeSerial
        main.postDelayed({ runHealthCheck(generation, serial) }, delayMs)
    }

    private fun runHealthCheck(generation: Int, serial: Int) {
        val snapshot = synchronized(this) {
            if (serial != probeSerial || !session.isCurrent(generation)) {
                return
            }
            val url = session.publicUrl ?: return
            val mode = when (session.phase) {
                TunnelRunPhase.CONFIRMING -> ProbeMode.CONFIRM
                TunnelRunPhase.UP, TunnelRunPhase.UNREACHABLE -> ProbeMode.MONITOR
                TunnelRunPhase.IDLE, TunnelRunPhase.STARTING, TunnelRunPhase.FAILED -> return
            }
            val timeoutMs = if (mode == ProbeMode.CONFIRM) {
                TunnelTiming.CONFIRM_PROBE_TIMEOUT_MS
            } else {
                TunnelTiming.MONITOR_PROBE_TIMEOUT_MS
            }
            ProbeRequest(
                url = url,
                processAlive = runner?.isAlive() == true,
                mode = mode,
                timeoutMs = timeoutMs,
                edgeIp = edgeIpVersion,
            )
        }
        healthExecutor.execute {
            if (!snapshot.processAlive) {
                val work = synchronized(this) {
                    if (serial != probeSerial || !session.isCurrent(generation) || session.publicUrl != snapshot.url) {
                        return@execute
                    }
                    val kind = if (snapshot.mode == ProbeMode.CONFIRM) {
                        FailureKind.PROCESS_EXIT
                    } else {
                        FailureKind.ESTABLISHED
                    }
                    captureFailure(
                        generation,
                        kind,
                        app.getString(R.string.tunnel_health_process_dead),
                    )
                }
                finishFailure(work)
                return@execute
            }
            val probe = readHealthz(snapshot.url, snapshot.timeoutMs, snapshot.edgeIp)
            val work = synchronized(this) {
                if (serial != probeSerial || !session.isCurrent(generation) || session.publicUrl != snapshot.url) {
                    return@synchronized null
                }
                when (snapshot.mode) {
                    ProbeMode.CONFIRM -> {
                        applyConfirmationLocked(generation, snapshot.url, probe)
                        null
                    }
                    ProbeMode.MONITOR -> applyMonitorLocked(generation, probe)
                }
            }
            if (work != null) {
                finishFailure(work)
            }
        }
    }

    /**
     * A parsed URL stays [TunnelPhase.Confirming] until public /healthz is
     * actually HTTP 200 with {"ok":true}. Edge errors and DNS failures retry
     * while cloudflared is alive and do not count as an established outage.
     */
    private fun applyConfirmationLocked(generation: Int, url: String, probe: HealthProbe) {
        if (session.notePublicProbe(generation, url, probe.statusCode, probe.body)) {
            healthTracker.reset()
            prefs.setTunnelCooldown(0L, 0)
            publish(
                stateFlow.value.copy(
                    tunnelPhase = TunnelPhase.Up,
                    publicUrl = url,
                    error = null,
                    tunnelLog = session.log,
                ),
            )
            scheduleHealthCheckLocked(generation, TunnelTiming.HEALTH_INTERVAL_MS)
            return
        }
        if (session.isCurrent(generation) &&
            session.phase == TunnelRunPhase.CONFIRMING &&
            session.publicUrl == url
        ) {
            scheduleHealthCheckLocked(generation, TunnelTiming.CONFIRM_RETRY_MS)
        }
    }

    /** 0.1.13 policy: only a confirmed tunnel may degrade, retry, and then reconnect. */
    private fun applyMonitorLocked(generation: Int, probe: HealthProbe): FailureWork? {
        val healthy = TunnelHealth.isHealthyHealthz(probe.statusCode, probe.body)
        if (!healthy) {
            val verdict = healthTracker.recordFailure()
            if (verdict == HealthVerdict.FAILED) {
                return captureFailure(
                    generation,
                    FailureKind.ESTABLISHED,
                    app.getString(R.string.tunnel_health_http_fail),
                )
            }
            if (!session.markDegraded(generation)) {
                return null
            }
            publish(
                stateFlow.value.copy(
                    tunnelPhase = TunnelPhase.Unreachable(
                        app.getString(R.string.tunnel_retrying, healthTracker.failures(), MAX_CONSECUTIVE_FAILURES),
                    ),
                    tunnelLog = session.log,
                ),
            )
            scheduleHealthCheckLocked(generation, TunnelTiming.HEALTH_RETRY_MS)
            return null
        }
        healthTracker.recordSuccess()
        val wasUnreachable = stateFlow.value.tunnelPhase is TunnelPhase.Unreachable
        if (!session.markRecovered(generation)) {
            return null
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
        scheduleHealthCheckLocked(generation, TunnelTiming.HEALTH_INTERVAL_MS)
        return null
    }

    private fun readHealthz(publicUrl: String, timeoutMs: Int, edgeIp: String): HealthProbe {
        val target = publicUrl.trimEnd('/') + "/healthz"
        val result = PublicHealthProbe(timeoutMs = timeoutMs, edgeIp = edgeIp).fetch(target)
        if (!TunnelHealth.isHealthyHealthz(result.statusCode, result.body)) {
            android.util.Log.i(TAG, "tunnel probe $target -> ${result.statusCode}")
        }
        return HealthProbe(result.statusCode, result.body)
    }

    private fun publish(next: ShareUiState) {
        // Caller holds the ShareHub lock. The public hostname is what a
        // loopback (cloudflared) POST may use when Host was rewritten.
        server?.setPublicTunnelHost(session.publicUrl)
        stateFlow.value = next
        val callback = listener
        if (callback != null) {
            main.post { callback(next) }
        }
    }

    /**
     * Apply a tunnel failure. Caller must hold the ShareHub lock.
     * A start that never confirmed a working public URL keeps the local HTTP server.
     * After the tunnel has been confirmed up, limited auto-reconnect still applies,
     * and exhausted retries may stop the bound session.
     */
    private fun publishRateLimitLocked(remainingMs: Long) {
        publish(
            stateFlow.value.copy(
                tunnelPhase = TunnelPhase.Failed(
                    app.getString(R.string.tunnel_rate_limited, cooldownSeconds(remainingMs)),
                ),
                error = null,
            ),
        )
    }

    private fun cooldownSeconds(remainingMs: Long): Int {
        return ((remainingMs + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    private fun captureFailure(
        generation: Int,
        kind: FailureKind,
        reason: String,
        standalone: Boolean = false,
    ): FailureWork {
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
                val message = if (standalone) {
                    reason
                } else {
                    app.getString(R.string.tunnel_start_failed_server_kept, reason)
                }
                publish(
                    stateFlow.value.copy(
                        tunnelPhase = TunnelPhase.Failed(message),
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

    private enum class ProbeMode {
        CONFIRM,
        MONITOR,
    }

    private data class ProbeRequest(
        val url: String,
        val processAlive: Boolean,
        val mode: ProbeMode,
        val timeoutMs: Int,
        val edgeIp: String,
    )

    private data class HealthProbe(
        val statusCode: Int,
        val body: String,
    )

    private data class FailureWork(
        val effect: FailureEffect,
        val runner: CloudflaredRunner?,
        val reason: String,
    )

    private const val TAG = "QuickTemp"
    private const val MAX_CONSECUTIVE_FAILURES = 3
    private const val MAX_AUTO_RESTARTS = 2
    private const val AUTO_RESTART_DELAY_MS = 5_000L
}
