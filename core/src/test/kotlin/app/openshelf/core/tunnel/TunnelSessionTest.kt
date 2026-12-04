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
    fun publicUrlIsShownBeforeAnyHealthProbeAndLateTimeoutIsIgnored() {
        val session = runningSession()
        val gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        val url = "https://lime-eagle-12.trycloudflare.com"
        assertTrue(session.acceptUrl(gen, url))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertEquals(url, session.publicUrl)
        assertTrue(session.serverRunning)
        assertFalse(session.acceptUrl(gen, url))

        val late = session.onStartupTimeout(gen)
        assertTrue(late is FailureEffect.Ignored)
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertEquals(url, session.publicUrl)
        assertTrue(session.serverRunning)
    }

    @Test
    fun establishedTunnelRejectsEdgeErrorsThenReconnectsAndMayStop() {
        assertTrue(TunnelHealth.isHealthyHealthz(200, """{"ok":true}"""))
        assertFalse(TunnelHealth.isHealthyHealthz(502, "Bad Gateway"))
        assertFalse(TunnelHealth.isHealthyHealthz(503, "Service Unavailable"))
        assertFalse(TunnelHealth.isHealthyHealthz(530, "Origin Error"))

        val session = runningSession(maxAutoRestarts = 2)
        var gen = session.beginTunnel(autoRestart = false) ?: error("start was ignored")
        assertTrue(session.acceptUrl(gen, URL))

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
    fun startupTimeoutIsLongerThanTheOldThirtySeconds() {
        assertTrue(TunnelTiming.STARTUP_TIMEOUT_MS > 30_000L)
        assertTrue(TunnelTiming.STARTUP_TIMEOUT_MS >= 90_000L)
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

    private fun runningSession(maxAutoRestarts: Int = 2): TunnelSession {
        return TunnelSession(maxAutoRestarts = maxAutoRestarts).also { it.markServerRunning(true) }
    }

    private companion object {
        const val URL = "https://lime-eagle-12.trycloudflare.com"
    }
}
