package app.openshelf.core.tunnel

/**
 * Cloudflare answers `POST /tunnel` with HTTP 429 when trycloudflare.com will
 * not provision another Quick Tunnel yet. cloudflared prints that once and
 * exits. A new process is a new Tunnelstore request, so the app has to wait
 * instead of starting cloudflared again immediately.
 */
object TunnelRateLimit {
    const val INITIAL_COOLDOWN_MS = 60_000L
    const val MAX_COOLDOWN_MS = 15L * 60L * 1000L

    fun isProvisioningLimit(line: String): Boolean {
        val text = line.lowercase()
        if (!text.contains("429")) {
            return false
        }
        return text.contains("tunnelstore") || text.contains("quick tunnel provisioning")
    }

    /** [previousStrikes] is how many 429s have already been recorded. */
    fun nextCooldownMs(previousStrikes: Int): Long {
        var delay = INITIAL_COOLDOWN_MS
        val steps = previousStrikes.coerceAtLeast(0)
        var step = 0
        while (step < steps) {
            if (delay >= MAX_COOLDOWN_MS / 2L) {
                return MAX_COOLDOWN_MS
            }
            delay *= 2L
            step += 1
        }
        return delay.coerceAtMost(MAX_COOLDOWN_MS)
    }
}
