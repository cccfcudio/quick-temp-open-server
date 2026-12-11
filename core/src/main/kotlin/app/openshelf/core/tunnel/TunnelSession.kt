package app.openshelf.core.tunnel

object TunnelTiming {
    /**
     * Quick Tunnels on phones often need longer than 30s: DNS, the first
     * trycloudflare.com registration, and edge selection. A short timeout
     * kills cloudflared before it prints the public URL.
     */
    const val STARTUP_TIMEOUT_MS = 120_000L

    /** Probe as soon as a hostname is parsed. Do not wait for the steady interval. */
    const val CONFIRM_INITIAL_DELAY_MS = 0L

    /**
     * While cloudflared is still alive, retry 530 / 502 / 503 and DNS failures
     * at once. A multi-second idle gap made a usable URL feel late even after
     * the hostname was already printed. The probe itself stays short so a
     * blackholed attempt cannot block the next one.
     */
    const val CONFIRM_RETRY_MS = 250L

    /** Hard deadline for one confirmation GET /healthz. */
    const val CONFIRM_PROBE_TIMEOUT_MS = 1_500

    /** Steady checks after the public path has been confirmed. */
    const val HEALTH_INTERVAL_MS = 60_000L

    /** Retry spacing after a confirmed tunnel becomes unreachable. */
    const val HEALTH_RETRY_MS = 15_000L

    /** Post-confirm probe budget. 502 / 503 / 530 are still not healthy. */
    const val MONITOR_PROBE_TIMEOUT_MS = 12_000
}

object TunnelFailurePolicy {
    enum class Decision {
        KEEP_SERVER,
        AUTO_RESTART,
        STOP_BOUND_SESSION,
    }

    /**
     * A failure before the public URL has been confirmed reachable must not
     * stop the local server. After a public /healthz probe has succeeded,
     * allow a few reconnects, then the bound session may stop.
     */
    fun decide(
        reachedUp: Boolean,
        serverRunning: Boolean,
        autoRestartAttempts: Int,
        maxAutoRestarts: Int,
    ): Decision {
        if (!reachedUp) {
            return Decision.KEEP_SERVER
        }
        if (serverRunning && autoRestartAttempts < maxAutoRestarts) {
            return Decision.AUTO_RESTART
        }
        return Decision.STOP_BOUND_SESSION
    }
}

enum class TunnelRunPhase {
    IDLE,
    STARTING,
    CONFIRMING,
    UP,
    UNREACHABLE,
    FAILED,
}

sealed interface FailureEffect {
    data object Ignored : FailureEffect
    data object KeptServer : FailureEffect
    data class Restart(val attempt: Int, val nextGeneration: Int) : FailureEffect
    data object StoppedBoundSession : FailureEffect
}

/**
 * Tunnel lifecycle shared by the phone app and JVM tests.
 * A parsed public URL is stored immediately, but the phase stays
 * [TunnelRunPhase.CONFIRMING] until a public /healthz probe returns HTTP 200
 * with JSON {"ok":true}. Only that success sets [reachedUp]. A failure before
 * confirmation leaves [serverRunning] true and keeps [log].
 */
class TunnelSession(
    private val maxAutoRestarts: Int = 2,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    var serverRunning: Boolean = false
        private set
    var ownsSession: Boolean = false
        private set
    var reachedUp: Boolean = false
        private set
    var generation: Int = 0
        private set
    var autoRestartAttempts: Int = 0
        private set
    var phase: TunnelRunPhase = TunnelRunPhase.IDLE
        private set
    var publicUrl: String? = null
        private set
    var log: String = ""
        private set
    var stopRequested: Boolean = false
        private set
    var rateLimitedUntilEpochMs: Long = 0L
        private set
    var rateLimitStrikes: Int = 0
        private set

    @Synchronized
    fun markServerRunning(running: Boolean) {
        serverRunning = running
    }

    @Synchronized
    fun canStartFresh(): Boolean = when (phase) {
        TunnelRunPhase.STARTING,
        TunnelRunPhase.CONFIRMING,
        TunnelRunPhase.UP,
        TunnelRunPhase.UNREACHABLE,
        -> false
        TunnelRunPhase.IDLE, TunnelRunPhase.FAILED -> true
    }

    @Synchronized
    fun isCurrent(generation: Int): Boolean = generation == this.generation && !stopRequested

    @Synchronized
    fun isEstablished(): Boolean = phase == TunnelRunPhase.UP || phase == TunnelRunPhase.UNREACHABLE

    /**
     * @return the generation for this attempt, or null when a fresh start is
     * ignored because a tunnel is already starting or up, or the server is down.
     */
    @Synchronized
    fun restoreRateLimit(untilEpochMs: Long, strikes: Int) {
        rateLimitedUntilEpochMs = untilEpochMs.coerceAtLeast(0L)
        rateLimitStrikes = strikes.coerceAtLeast(0)
    }

    @Synchronized
    fun rateLimitRemainingMs(): Long {
        val until = rateLimitedUntilEpochMs
        if (until <= 0L) {
            return 0L
        }
        return (until - clock()).coerceAtLeast(0L)
    }

    @Synchronized
    fun beginTunnel(autoRestart: Boolean, named: Boolean = false): Int? {
        if (!named && rateLimitRemainingMs() > 0L) {
            return null
        }
        if (!serverRunning) {
            return null
        }
        if (!autoRestart) {
            when (phase) {
                TunnelRunPhase.STARTING,
                TunnelRunPhase.CONFIRMING,
                TunnelRunPhase.UP,
                TunnelRunPhase.UNREACHABLE,
                -> return null
                TunnelRunPhase.IDLE, TunnelRunPhase.FAILED -> Unit
            }
            autoRestartAttempts = 0
            reachedUp = false
            log = ""
        }
        stopRequested = false
        ownsSession = true
        generation += 1
        publicUrl = null
        phase = TunnelRunPhase.STARTING
        return generation
    }

    @Synchronized
    fun appendLog(generation: Int, line: String): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        val cleaned = TunnelLogParser.clean(line).trimEnd()
        if (cleaned.isEmpty()) {
            return true
        }
        if (TunnelRateLimit.isProvisioningLimit(cleaned)) {
            noteRateLimitLocked()
        }
        val next = if (log.isEmpty()) cleaned else "$log\n$cleaned"
        log = if (next.length > LOG_LIMIT) next.takeLast(LOG_LIMIT) else next
        return true
    }

    @Synchronized
    fun clearRateLimit() {
        rateLimitedUntilEpochMs = 0L
        rateLimitStrikes = 0
    }

    /**
     * Show [url] and mark the tunnel UP immediately (v0.1.12 fast-ready behavior),
     * while background health checks still run on the steady interval.
     */
    @Synchronized
    fun acceptUrlImmediately(generation: Int, url: String): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (publicUrl == url && (phase == TunnelRunPhase.UP || phase == TunnelRunPhase.UNREACHABLE)) {
            return false
        }
        publicUrl = url
        reachedUp = true
        autoRestartAttempts = 0
        rateLimitStrikes = 0
        rateLimitedUntilEpochMs = 0L
        phase = TunnelRunPhase.UP
        return true
    }

    /**
     * Show [url] immediately, but do not mark the tunnel up.
     * Returns false when this generation is stale or [url] is already the one
     * on screen, so callers do not stack probes or clear a confirmed tunnel
     * just because cloudflared prints the same hostname again.
     * A different hostname replaces the displayed URL and clears the ready state.
     */
    @Synchronized
    fun acceptUrl(generation: Int, url: String): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (publicUrl == url &&
            (phase == TunnelRunPhase.CONFIRMING ||
                phase == TunnelRunPhase.UP ||
                phase == TunnelRunPhase.UNREACHABLE)
        ) {
            return false
        }
        publicUrl = url
        reachedUp = false
        phase = TunnelRunPhase.CONFIRMING
        return true
    }

    /**
     * Apply one public GET /healthz result for [url].
     * HTTP 200 with JSON {"ok":true} is the only result that promotes
     * [TunnelRunPhase.CONFIRMING] to [TunnelRunPhase.UP] and sets [reachedUp].
     * 530, 502, 503, DNS failures (status 0), and a probe for a different
     * hostname leave the tunnel unconfirmed.
     *
     * @return true when this probe is the one that newly confirmed the tunnel.
     */
    @Synchronized
    fun notePublicProbe(generation: Int, url: String, statusCode: Int, body: String): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (phase != TunnelRunPhase.CONFIRMING || publicUrl != url) {
            return false
        }
        if (!TunnelHealth.isHealthyHealthz(statusCode, body)) {
            return false
        }
        reachedUp = true
        autoRestartAttempts = 0
        rateLimitStrikes = 0
        rateLimitedUntilEpochMs = 0L
        phase = TunnelRunPhase.UP
        return true
    }

    /**
     * Marks a Named Tunnel as UP when cloudflared reports a registered connection
     * and the user did not supply a custom URL to probe /healthz against.
     */
    @Synchronized
    fun markNamedConnectedWithoutUrl(generation: Int): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (phase != TunnelRunPhase.STARTING) {
            return false
        }
        reachedUp = true
        autoRestartAttempts = 0
        phase = TunnelRunPhase.UP
        return true
    }

    @Synchronized
    fun markDegraded(generation: Int): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (phase != TunnelRunPhase.UP && phase != TunnelRunPhase.UNREACHABLE) {
            return false
        }
        phase = TunnelRunPhase.UNREACHABLE
        return true
    }

    @Synchronized
    fun markRecovered(generation: Int): Boolean {
        if (!isCurrent(generation)) {
            return false
        }
        if (phase != TunnelRunPhase.UP && phase != TunnelRunPhase.UNREACHABLE) {
            return false
        }
        phase = TunnelRunPhase.UP
        return true
    }

    @Synchronized
    fun onStartupTimeout(generation: Int): FailureEffect {
        if (!isCurrent(generation) || phase != TunnelRunPhase.STARTING) {
            return FailureEffect.Ignored
        }
        return fail()
    }

    @Synchronized
    fun onProcessExit(generation: Int): FailureEffect {
        if (!isCurrent(generation)) {
            return FailureEffect.Ignored
        }
        return fail()
    }

    @Synchronized
    fun onEstablishedFailure(generation: Int): FailureEffect {
        if (!isCurrent(generation)) {
            return FailureEffect.Ignored
        }
        if (phase != TunnelRunPhase.UP && phase != TunnelRunPhase.UNREACHABLE) {
            return FailureEffect.Ignored
        }
        return fail()
    }

    /**
     * @return true when this stop also stops the local server (tunnel owned the session).
     * A failed start clears ownership, so a later stop leaves the server running.
     */
    @Synchronized
    fun userRequestsStop(): Boolean {
        val bound = ownsSession
        if (bound) {
            releaseAll()
        } else {
            stopTunnelOnly()
        }
        return bound
    }

    @Synchronized
    fun releaseAll() {
        stopRequested = true
        generation += 1
        autoRestartAttempts = 0
        ownsSession = false
        reachedUp = false
        serverRunning = false
        phase = TunnelRunPhase.IDLE
        publicUrl = null
        log = ""
    }

    @Synchronized
    private fun stopTunnelOnly() {
        stopRequested = true
        generation += 1
        autoRestartAttempts = 0
        reachedUp = false
        phase = TunnelRunPhase.IDLE
        publicUrl = null
        log = ""
    }

    private fun noteRateLimitLocked() {
        val delay = TunnelRateLimit.nextCooldownMs(rateLimitStrikes)
        rateLimitStrikes += 1
        val until = clock() + delay
        if (until > rateLimitedUntilEpochMs) {
            rateLimitedUntilEpochMs = until
        }
    }

    private fun fail(): FailureEffect {
        val decision = TunnelFailurePolicy.decide(
            reachedUp = reachedUp,
            serverRunning = serverRunning,
            autoRestartAttempts = autoRestartAttempts,
            maxAutoRestarts = maxAutoRestarts,
        )
        return when (decision) {
            TunnelFailurePolicy.Decision.KEEP_SERVER -> {
                generation += 1
                ownsSession = false
                reachedUp = false
                phase = TunnelRunPhase.FAILED
                publicUrl = null
                FailureEffect.KeptServer
            }
            TunnelFailurePolicy.Decision.AUTO_RESTART -> {
                autoRestartAttempts += 1
                val attempt = autoRestartAttempts
                generation += 1
                phase = TunnelRunPhase.UNREACHABLE
                FailureEffect.Restart(attempt, generation)
            }
            TunnelFailurePolicy.Decision.STOP_BOUND_SESSION -> {
                serverRunning = false
                ownsSession = false
                reachedUp = false
                stopRequested = true
                generation += 1
                autoRestartAttempts = 0
                phase = TunnelRunPhase.IDLE
                publicUrl = null
                log = ""
                FailureEffect.StoppedBoundSession
            }
        }
    }

    private companion object {
        const val LOG_LIMIT = 4000
    }
}
