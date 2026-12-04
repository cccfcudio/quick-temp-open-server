package app.openshelf.core.tunnel

import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelSessionTest {
    @Test
    fun startupTimeoutKeepsTheLocalServerAndTheRecentLog() {
        val session = TunnelSession()
        session.markServerRunning(true)
        val generation = session.beginTunnel(autoRestart = false)
        assertNotNull(generation)
        val gen = generation ?: error("start was ignored")
        session.appendLog(gen, "INF registering quick tunnel")
        session.appendLog(gen, "ERR still waiting on DNS")

        val effect = session.onStartupTimeout(gen)

        assertTrue(effect is FailureEffect.KeptServer)
        assertTrue(session.serverRunning)
        assertFalse(session.ownsSession)
        assertEquals(TunnelRunPhase.FAILED, session.phase)
        assertNull(session.publicUrl)
        assertEquals(0, session.autoRestartAttempts)
        assertTrue(session.log.contains("registering quick tunnel"))
        assertTrue(session.log.contains("still waiting on DNS"))

        val retry = session.beginTunnel(autoRestart = false)
        assertNotNull(retry)
        assertTrue(session.serverRunning)
        assertTrue(session.ownsSession)
        assertEquals(TunnelRunPhase.STARTING, session.phase)
        assertEquals("", session.log)
    }

    @Test
    fun processExitBeforeUrlKeepsTheLocalServer() {
        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        session.appendLog(gen, "ERR failed to request quick tunnel")

        val effect = session.onProcessExit(gen)

        assertTrue(effect is FailureEffect.KeptServer)
        assertTrue(session.serverRunning)
        assertEquals(TunnelRunPhase.FAILED, session.phase)
        assertTrue(session.log.contains("failed to request quick tunnel"))
        assertFalse(session.userRequestsStop())
        assertTrue(session.serverRunning)
    }

    @Test
    fun publicUrlIsShownBeforeConfirmationAndLateTimeoutIsIgnored() {
        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        val url = "https://lime-eagle-12.trycloudflare.com"
        assertTrue(session.acceptUrl(gen, url))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertEquals(url, session.publicUrl)
        assertFalse(session.reachedUp)
        assertTrue(session.serverRunning)
        assertFalse(session.acceptUrl(gen, url))

        val late = session.onStartupTimeout(gen)
        assertTrue(late is FailureEffect.Ignored)
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertEquals(url, session.publicUrl)
        assertFalse(session.reachedUp)
        assertTrue(session.serverRunning)
    }

    @Test
    fun parsedUrlWithEdge530IsNotUpUntilHealthzReturnsOk() {
        assertTrue(TunnelHealth.isHealthyHealthz(200, """{"ok":true}"""))
        assertFalse(TunnelHealth.isHealthyHealthz(200, """{"ok":false}"""))
        assertFalse(TunnelHealth.isHealthyHealthz(200, "ok"))
        assertFalse(TunnelHealth.isHealthyHealthz(502, "Bad Gateway"))
        assertFalse(TunnelHealth.isHealthyHealthz(503, "Service Unavailable"))
        assertFalse(TunnelHealth.isHealthyHealthz(530, "Origin Error"))
        assertFalse(TunnelHealth.isHealthyHealthz(0, ""))

        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))
        assertEquals(URL, session.publicUrl)
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)

        assertFalse(session.notePublicProbe(gen, URL, 530, "<html>Cloudflare Tunnel error</html>"))
        assertFalse(session.notePublicProbe(gen, URL, 502, "Bad Gateway"))
        assertFalse(session.notePublicProbe(gen, URL, 503, "Service Unavailable"))
        assertFalse(session.notePublicProbe(gen, URL, 0, ""))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)
        assertEquals(URL, session.publicUrl)
        assertTrue(session.serverRunning)

        assertTrue(session.notePublicProbe(gen, URL, 200, """{"ok":true}"""))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertTrue(session.reachedUp)
        assertEquals(URL, session.publicUrl)
        assertFalse(session.acceptUrl(gen, URL))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertTrue(session.reachedUp)
    }

    @Test
    fun newHostnameReplacesTheOldOneAndNeedsAFreshConfirmation() {
        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        val first = "https://newman-programs-demonstrates-warner.trycloudflare.com"
        val second = "https://news-academic-easter-circus.trycloudflare.com"
        assertTrue(session.acceptUrl(gen, first))
        assertTrue(session.notePublicProbe(gen, first, 200, """{"ok":true}"""))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertTrue(session.reachedUp)

        assertTrue(session.acceptUrl(gen, second))
        assertEquals(second, session.publicUrl)
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)
        assertFalse(session.notePublicProbe(gen, first, 200, """{"ok":true}"""))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)
        assertFalse(session.notePublicProbe(gen, second, 530, "Origin Error"))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)

        assertTrue(session.notePublicProbe(gen, second, 200, """{"ok":true}"""))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertTrue(session.reachedUp)
        assertEquals(second, session.publicUrl)
    }

    @Test
    fun failedConfirmationKeepsTheLocalServer() {
        val session = runningSession(maxAutoRestarts = 2)
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))
        assertFalse(session.notePublicProbe(gen, URL, 530, "Origin Error"))
        assertFalse(session.reachedUp)

        val ignored = session.onEstablishedFailure(gen)
        assertTrue(ignored is FailureEffect.Ignored)
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertTrue(session.serverRunning)

        val exit = session.onProcessExit(gen)
        assertTrue(exit is FailureEffect.KeptServer)
        assertTrue(session.serverRunning)
        assertFalse(session.ownsSession)
        assertEquals(TunnelRunPhase.FAILED, session.phase)
        assertNull(session.publicUrl)

        val retry = session.beginTunnel(autoRestart = false)
        assertNotNull(retry)
        assertTrue(session.serverRunning)
        assertEquals(TunnelRunPhase.STARTING, session.phase)
    }

    @Test
    fun reconnectThatPrintsAnUnconfirmedUrlDoesNotStopTheServer() {
        val session = runningSession(maxAutoRestarts = 2)
        var gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))
        assertTrue(session.notePublicProbe(gen, URL, 200, """{"ok":true}"""))
        val first = session.onEstablishedFailure(gen)
        assertTrue(first is FailureEffect.Restart)
        assertTrue(session.reachedUp)

        gen = session.beginTunnel(autoRestart = true) ?: error("restart was ignored")
        assertTrue(session.reachedUp)
        val next = "https://news-academic-easter-circus.trycloudflare.com"
        assertTrue(session.acceptUrl(gen, next))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)
        assertFalse(session.notePublicProbe(gen, next, 530, "Origin Error"))

        val exit = session.onProcessExit(gen)
        assertTrue(exit is FailureEffect.KeptServer)
        assertTrue(session.serverRunning)
        assertFalse(session.ownsSession)
    }

    @Test
    fun establishedTunnelRejectsEdgeErrorsThenReconnectsAndMayStop() {
        val session = runningSession(maxAutoRestarts = 2)
        var gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))
        assertFalse(session.reachedUp)
        assertTrue(session.notePublicProbe(gen, URL, 200, """{"ok":true}"""))
        assertTrue(session.reachedUp)
        assertTrue(session.markDegraded(gen))
        assertFalse(session.acceptUrl(gen, URL))
        assertEquals(TunnelRunPhase.UNREACHABLE, session.phase)
        assertTrue(session.reachedUp)

        val first = session.onEstablishedFailure(gen)
        assertTrue(first is FailureEffect.Restart)
        assertTrue(session.serverRunning)
        assertEquals(1, (first as FailureEffect.Restart).attempt)

        gen = session.beginTunnel(autoRestart = true) ?: error("restart was ignored")
        val second = session.onProcessExit(gen)
        assertTrue(second is FailureEffect.Restart)
        assertTrue(session.serverRunning)
        assertEquals(2, (second as FailureEffect.Restart).attempt)
        assertTrue(session.reachedUp)

        gen = session.beginTunnel(autoRestart = true) ?: error("restart was ignored")
        val stopped = session.onStartupTimeout(gen)
        assertTrue(stopped is FailureEffect.StoppedBoundSession)
        assertFalse(session.serverRunning)
        assertFalse(session.ownsSession)
    }

    @Test
    fun userStopWhileStartingStillStopsTheBoundSession() {
        val session = runningSession()
        session.beginTunnel(autoRestart = false)
        assertTrue(session.ownsSession)
        assertTrue(session.userRequestsStop())
        assertFalse(session.serverRunning)
        assertEquals(TunnelRunPhase.IDLE, session.phase)
    }

    @Test
    fun userStopWhileConfirmingStillStopsTheBoundSession() {
        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))
        assertEquals(TunnelRunPhase.CONFIRMING, session.phase)
        assertFalse(session.reachedUp)
        assertTrue(session.userRequestsStop())
        assertFalse(session.serverRunning)
        assertEquals(TunnelRunPhase.IDLE, session.phase)
    }

    @Test
    fun confirmationRetriesQuicklyWithoutShorteningTheStartupTimeout() {
        assertTrue(TunnelTiming.STARTUP_TIMEOUT_MS > 30_000L)
        assertTrue(TunnelTiming.STARTUP_TIMEOUT_MS >= 90_000L)
        assertEquals(0L, TunnelTiming.CONFIRM_INITIAL_DELAY_MS)
        assertTrue(TunnelTiming.CONFIRM_RETRY_MS in 100L..500L)
        assertTrue(TunnelTiming.CONFIRM_PROBE_TIMEOUT_MS in 500..2_000)
        assertTrue(TunnelTiming.CONFIRM_PROBE_TIMEOUT_MS < 12_000)
        assertEquals(60_000L, TunnelTiming.HEALTH_INTERVAL_MS)
        assertTrue(TunnelTiming.HEALTH_INTERVAL_MS > TunnelTiming.CONFIRM_RETRY_MS)
        assertEquals(15_000L, TunnelTiming.HEALTH_RETRY_MS)
        assertEquals(12_000, TunnelTiming.MONITOR_PROBE_TIMEOUT_MS)
    }

    @Test
    fun edgeIpFollowsTheActiveNetwork() {
        val lan = InetAddress.getByName("192.168.0.10")
        assertTrue(lan.isSiteLocalAddress)
        assertEquals(EdgeIp.V4, EdgeIp.selectFrom(listOf(lan)))
        assertEquals(
            EdgeIp.V4,
            EdgeIp.selectFrom(
                listOf(
                    InetAddress.getByName("10.1.2.3"),
                    InetAddress.getByName("2001:db8::5"),
                ),
            ),
        )
        assertEquals(
            EdgeIp.V6,
            EdgeIp.selectFrom(
                listOf(
                    InetAddress.getByName("2001:db8::9"),
                    InetAddress.getByName("fe80::1"),
                ),
            ),
        )
        assertEquals(
            EdgeIp.AUTO,
            EdgeIp.selectFrom(
                listOf(
                    InetAddress.getByName("127.0.0.1"),
                    InetAddress.getByName("169.254.1.1"),
                    InetAddress.getByName("fe80::1"),
                ),
            ),
        )
        assertEquals(EdgeIp.AUTO, EdgeIp.select(hasIpv4 = false, hasIpv6 = false))

        val v4 = CloudflaredCommand.arguments("http://127.0.0.1:28765", EdgeIp.select(hasIpv4 = true, hasIpv6 = true))
        val edge = v4.indexOf("--edge-ip-version")
        assertEquals(EdgeIp.V4, v4[edge + 1])
        val v6 = CloudflaredCommand.arguments("http://127.0.0.1:28765", EdgeIp.V6)
        assertEquals(EdgeIp.V6, v6[v6.indexOf("--edge-ip-version") + 1])
    }

    @Test
    fun parserAcceptsStandardAndAnsiColoredLines() {
        val standard = "INF |  https://lime-eagle-12.trycloudflare.com  |"
        assertEquals("https://lime-eagle-12.trycloudflare.com", TunnelLogParser.findUrl(standard))

        val colored = "\u001B[32mINF\u001B[0m |  \u001B[1mhttps://lime-\u001B[31meagle\u001B[0m-12.trycloudflare.com\u001B[0m  |"
        assertEquals("https://lime-eagle-12.trycloudflare.com", TunnelLogParser.findUrl(colored))

        val hyperlink = "\u001B]8;;https://hidden.trycloudflare.com\u001B\\https://lime-eagle-12.trycloudflare.com\u001B]8;;\u001B\\"
        assertEquals("https://lime-eagle-12.trycloudflare.com", TunnelLogParser.findUrl(hyperlink))
        assertEquals(null, TunnelLogParser.findUrl("INF no tunnel yet"))
    }

    @Test
    fun provisioning429KeepsTheServerAndWaitsBeforeAnotherTunnel() {
        var now = 10_000L
        val session = TunnelSession(clock = { now })
        session.markServerRunning(true)
        val generation = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        val line = "ERR quick tunnel provisioning failed with status 429: [10000] Tunnelstore request failed"
        assertTrue(session.appendLog(generation, line))
        assertEquals(1, session.rateLimitStrikes)
        assertEquals(TunnelRateLimit.INITIAL_COOLDOWN_MS, session.rateLimitRemainingMs())

        val effect = session.onProcessExit(generation)
        assertTrue(effect is FailureEffect.KeptServer)
        assertTrue(session.serverRunning)
        assertFalse(session.reachedUp)
        assertEquals(TunnelRunPhase.FAILED, session.phase)
        assertNull(session.beginTunnel(autoRestart = false))
        assertNull(session.beginTunnel(autoRestart = true))

        now += TunnelRateLimit.INITIAL_COOLDOWN_MS - 1L
        assertNull(session.beginTunnel(autoRestart = false))
        now += 1L
        assertNotNull(session.beginTunnel(autoRestart = false))
    }

    @Test
    fun repeated429DoublesTheCooldownAndAHealthyTunnelClearsIt() {
        var now = 5_000L
        val session = TunnelSession(clock = { now })
        session.markServerRunning(true)
        val first = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        val line = "quick tunnel provisioning failed with status 429: [10000] Tunnelstore request failed"
        session.appendLog(first, line)
        session.onProcessExit(first)
        now += TunnelRateLimit.INITIAL_COOLDOWN_MS
        val second = session.beginTunnel(autoRestart = false) ?: error("retry was ignored")
        session.appendLog(second, line)
        assertEquals(2, session.rateLimitStrikes)
        assertEquals(TunnelRateLimit.INITIAL_COOLDOWN_MS * 2L, session.rateLimitRemainingMs())

        session.acceptUrl(second, URL)
        assertTrue(session.notePublicProbe(second, URL, 200, "{\"ok\":true}"))
        assertEquals(0, session.rateLimitStrikes)
        assertEquals(0L, session.rateLimitRemainingMs())
        assertTrue(session.reachedUp)
    }

    @Test
    fun unrelated429AndRestoredCooldownDoNotCreateATunnel() {
        assertFalse(TunnelRateLimit.isProvisioningLimit("origin returned HTTP 429"))
        assertTrue(
            TunnelRateLimit.isProvisioningLimit(
                "quick tunnel provisioning failed with status 429: [10000] Tunnelstore request failed",
            ),
        )
        var now = 1_000L
        val session = TunnelSession(clock = { now })
        session.markServerRunning(true)
        val generation = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        session.appendLog(generation, "origin returned HTTP 429")
        assertEquals(0, session.rateLimitStrikes)
        session.restoreRateLimit(untilEpochMs = now + 5_000L, strikes = 3)
        assertEquals(5_000L, session.rateLimitRemainingMs())
        assertNull(session.beginTunnel(autoRestart = false))
        assertEquals(TunnelRateLimit.MAX_COOLDOWN_MS, TunnelRateLimit.nextCooldownMs(8))
    }

    private fun runningSession(maxAutoRestarts: Int = 2): TunnelSession {
        return TunnelSession(maxAutoRestarts = maxAutoRestarts).also { it.markServerRunning(true) }
    }

    private companion object {
        const val URL = "https://lime-eagle-12.trycloudflare.com"
    }
}
