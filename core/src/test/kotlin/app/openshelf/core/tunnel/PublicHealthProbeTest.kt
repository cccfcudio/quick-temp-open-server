package app.openshelf.core.tunnel

import app.openshelf.core.http.ShareHttpServer
import app.openshelf.core.store.DirectoryFileStore
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PublicHealthProbeTest {
    @Test
    fun confirmsLocalHealthzAndDoesNotTreatAHangAsHealthy() {
        val root = Files.createTempDirectory("openshelf-probe").toFile()
        val store = DirectoryFileStore(listOf(DirectoryFileStore.Root("share", "分享夾", root)))
        val server = ShareHttpServer(
            store = store,
            password = { "secret" },
            bindHost = "127.0.0.1",
            requestedPort = 0,
        )
        server.start()
        try {
            val live = PublicHealthProbe(timeoutMs = 1_500, edgeIp = EdgeIp.V4)
                .fetch("http://127.0.0.1:${server.port}/healthz")
            assertEquals(200, live.statusCode)
            assertTrue(live.body.contains("\"ok\":true") || live.body.contains("ok"))
            assertTrue(TunnelHealth.isHealthyHealthz(live.statusCode, live.body))
        } finally {
            server.stop()
            root.deleteRecursively()
        }

        val listener = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val held = ArrayList<Socket>()
        val accepter = Thread {
            try {
                val socket = listener.accept()
                held.add(socket)
                Thread.sleep(5_000)
            } catch (_: Exception) {
                // The probe is expected to give up while this socket is still open.
            }
        }
        accepter.isDaemon = true
        accepter.start()
        try {
            val started = System.nanoTime()
            val hung = PublicHealthProbe(
                timeoutMs = 400,
                edgeIp = EdgeIp.V4,
                lookup = { listOf(InetAddress.getByName("127.0.0.1")) },
            ).fetch("http://127.0.0.1:${listener.localPort}/healthz")
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertEquals(0, hung.statusCode)
            assertTrue("probe waited ${elapsedMs}ms", elapsedMs < 2_000L)
            assertTrue(!TunnelHealth.isHealthyHealthz(hung.statusCode, hung.body))
        } finally {
            held.forEach { socket -> socket.close() }
            listener.close()
        }
    }

    @Test
    fun ipv4EdgeDropsIpv6WhenAnIpv4AddressExists() {
        val v4 = InetAddress.getByName("192.0.2.10")
        val v6 = InetAddress.getByName("2001:db8::10")
        val ipv4First = ProbeAddresses.order(listOf(v6, v4), EdgeIp.V4)
        assertEquals(1, ipv4First.size)
        assertTrue(ipv4First[0] is Inet4Address)
        val ipv6First = ProbeAddresses.order(listOf(v4, v6), EdgeIp.V6)
        assertTrue(ipv6First[0] is Inet6Address)
        assertTrue(ipv6First[1] is Inet4Address)
    }
}
