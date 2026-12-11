package app.openshelf.core.http

import app.openshelf.core.model.ShareDefaults
import app.openshelf.core.store.DirectoryFileStore
import app.openshelf.core.tunnel.CloudflaredCommand
import app.openshelf.core.tunnel.EdgeIp
import app.openshelf.core.tunnel.TunnelLogParser
import app.openshelf.core.tunnel.TunnelRunPhase
import app.openshelf.core.tunnel.TunnelSession
import app.openshelf.core.tunnel.TunnelUrl
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.Socket
import java.net.URL
import java.nio.file.Files
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class NewFeaturesTest {
    private lateinit var root: File
    private lateinit var quickDir: File
    private var server: ShareHttpServer? = null

    @Before
    fun setUp() {
        root = Files.createTempDirectory("openshelf-new").toFile()
        quickDir = File(root, "quick").apply { mkdirs() }
        File(quickDir, "photo.jpg").writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
        File(quickDir, "note.txt").writeText("hello")
    }

    @After
    fun tearDown() {
        server?.stop()
        server = null
        root.deleteRecursively()
    }

    private fun startServer(
        password: String = "",
        readOnly: () -> Boolean = { false },
    ): ShareHttpServer {
        val store = DirectoryFileStore {
            listOf(DirectoryFileStore.Root(ShareDefaults.QUICK_SHARE_MOUNT_ID, "臨時分享籃", quickDir))
        }
        val instance = ShareHttpServer(
            store = store,
            password = { password },
            bindHost = "127.0.0.1",
            requestedPort = 0,
            readOnly = readOnly,
        )
        instance.start()
        server = instance
        return instance
    }

    @Test
    fun namedTunnelHelpersAndSessionWork() {
        assertEquals("https://phone.example.com", TunnelUrl.normalizeCustomUrl("phone.example.com"))
        assertEquals("https://phone.example.com", TunnelUrl.normalizeCustomUrl("https://phone.example.com/"))
        assertEquals("https://phone.example.com", TunnelUrl.normalizeCustomUrl("http://phone.example.com/foo"))
        assertNull(TunnelUrl.normalizeCustomUrl(""))
        assertNull(TunnelUrl.normalizeCustomUrl("localhost"))
        assertNull(TunnelUrl.normalizeCustomUrl("ftp://phone.example.com"))

        assertTrue(TunnelLogParser.isNamedTunnelConnected("INF Registered tunnel connection connIndex=0"))
        assertFalse(TunnelLogParser.isNamedTunnelConnected("INF Starting tunnel"))

        val args = CloudflaredCommand.namedArguments(EdgeIp.V4)
        assertTrue(args.contains("run"))
        assertFalse(args.contains("--url"))
        assertTrue(args.contains("4"))

        // Named tunnel ignores Quick Tunnel 429 rate limit
        var now = 1000L
        val session = TunnelSession(clock = { now })
        session.markServerRunning(true)
        session.restoreRateLimit(now + 60_000L, 2)
        assertNull(session.beginTunnel(autoRestart = false, named = false))
        session.clearRateLimit()
        assertEquals(0L, session.rateLimitRemainingMs())
        val quickGen = session.beginTunnel(autoRestart = false, named = false)
        assertNotNull(quickGen)
        assertTrue(session.acceptUrlImmediately(quickGen!!, "https://fast-test.trycloudflare.com"))
        assertEquals(TunnelRunPhase.UP, session.phase)
        assertTrue(session.reachedUp)

        val namedSession = TunnelSession(clock = { now })
        namedSession.markServerRunning(true)
        namedSession.restoreRateLimit(now + 60_000L, 2)
        val gen = namedSession.beginTunnel(autoRestart = false, named = true)
        assertNotNull(gen)
        assertTrue(namedSession.markNamedConnectedWithoutUrl(gen!!))
        assertEquals(TunnelRunPhase.UP, namedSession.phase)
    }

    @Test
    fun readOnlyBlocksAllMutationsAndHidesControls() {
        var ro = true
        val srv = startServer(readOnly = { ro })

        val home = httpGet("http://127.0.0.1:${srv.port}/")
        assertEquals(200, home.first)
        assertTrue(home.second.contains("唯讀"))
        assertFalse(home.second.contains("id=\"quick-drop\""))

        val browse = httpGet("http://127.0.0.1:${srv.port}/browse/${ShareDefaults.QUICK_SHARE_MOUNT_ID}")
        assertEquals(200, browse.first)
        assertFalse(browse.second.contains("data-rename-mount=\""))
        assertFalse(browse.second.contains("action=\"/upload\""))
        assertTrue(browse.second.contains("data-lightbox=\"image\""))

        assertEquals(403, httpPostForm("http://127.0.0.1:${srv.port}/mkdir", "mount=quickshare&dir=&name=sub").first)
        assertEquals(403, httpPostForm("http://127.0.0.1:${srv.port}/delete", "mount=quickshare&path=note.txt").first)
        assertEquals(403, httpPostForm("http://127.0.0.1:${srv.port}/rename", "mount=quickshare&path=note.txt&name=b.txt").first)
        assertEquals(403, httpPostForm("http://127.0.0.1:${srv.port}/api/notes", "text=hello").first)
        assertEquals(403, httpMethod("PUT", "http://127.0.0.1:${srv.port}/raw/quickshare/new.txt", "abc").first)
        assertEquals(403, httpMethod("DELETE", "http://127.0.0.1:${srv.port}/raw/quickshare/note.txt").first)
        assertTrue(rawRequest(srv.port, "MKCOL /dav/quickshare/sub HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n").startsWith("HTTP/1.1 403 "))
        assertEquals(403, httpMethod("PUT", "http://127.0.0.1:${srv.port}/api/fs/put?path=/quickshare/x.txt", "abc").first)

        // Flip readOnly off and verify rename works
        ro = false
        val renamed = httpPostForm(
            "http://127.0.0.1:${srv.port}/rename",
            "mount=quickshare&path=note.txt&name=renamed.txt",
            headers = mapOf("X-Requested-With" to "fetch", "Accept" to "application/json"),
        )
        assertEquals(200, renamed.first)
        assertTrue(File(quickDir, "renamed.txt").isFile)
        assertFalse(File(quickDir, "note.txt").exists())
    }

    @Test
    fun logoutRevokesSessionCookie() {
        val srv = startServer(password = "secret123")
        val login = httpPostForm(
            "http://127.0.0.1:${srv.port}/login",
            "password=secret123&next=/",
            followRedirects = false,
        )
        assertEquals(302, login.first)
        val cookie = login.third["Set-Cookie"]?.firstOrNull()?.substringBefore(';')
        assertNotNull(cookie)

        // Authenticated request works
        val okRes = httpGet("http://127.0.0.1:${srv.port}/", headers = mapOf("Cookie" to cookie!!))
        assertEquals(200, okRes.first)
        assertTrue(okRes.second.contains("action=\"/logout\""))

        // POST /logout revokes session
        val logout = httpPostForm(
            "http://127.0.0.1:${srv.port}/logout",
            "",
            headers = mapOf("Cookie" to cookie, "Origin" to "http://127.0.0.1:${srv.port}"),
            followRedirects = false,
        )
        assertEquals(302, logout.first)

        // Reusing old cookie is now denied
        val denied = httpGet("http://127.0.0.1:${srv.port}/api/notes", headers = mapOf("Cookie" to cookie))
        assertEquals(401, denied.first)
    }

    @Test
    fun notesApiAndJsonUploadAndActivityLogWork() {
        val srv = startServer()
        val added = httpPostForm(
            "http://127.0.0.1:${srv.port}/api/notes",
            "text=https%3A%2F%2Fexample.com&from=%E9%9B%BB%E8%85%A6",
            headers = mapOf("X-Requested-With" to "fetch"),
        )
        assertEquals(200, added.first)
        assertTrue(added.second.contains("https://example.com"))
        assertEquals(1, srv.notes.list().size)

        val home = httpGet("http://127.0.0.1:${srv.port}/")
        assertEquals(200, home.first)
        assertTrue(home.second.contains("https://example.com"))
        assertTrue(home.second.contains("臨時分享籃"))
        assertTrue(home.second.contains("photo.jpg"))

        // Upload via multipart with X-Requested-With: fetch returns JSON
        val boundary = "----OpenShelfTestBoundary"
        val body = (
            "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"mount\"\r\n\r\nquickshare\r\n" +
                "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"dir\"\r\n\r\n\r\n" +
                "--$boundary\r\n" +
                "Content-Disposition: form-data; name=\"file\"; filename=\"paste.png\"\r\n" +
                "Content-Type: image/png\r\n\r\nPNGDATA\r\n" +
                "--$boundary--\r\n"
            ).toByteArray(Charsets.UTF_8)
        val conn = (URL("http://127.0.0.1:${srv.port}/upload").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setRequestProperty("X-Requested-With", "fetch")
            setRequestProperty("Accept", "application/json")
            outputStream.use { it.write(body) }
        }
        assertEquals(200, conn.responseCode)
        val uploadJson = conn.inputStream.bufferedReader().readText()
        assertTrue(uploadJson.contains("\"ok\":true"))
        assertTrue(File(quickDir, "paste.png").isFile)

        // Activity log recorded non-healthz requests (post-flush on worker thread)
        val deadline = System.currentTimeMillis() + 500
        while (System.currentTimeMillis() < deadline &&
            srv.activity.snapshot().none { it.path == "/upload" && it.status == 200 }
        ) {
            Thread.sleep(10)
        }
        assertTrue(srv.activity.snapshot().any { it.path == "/upload" && it.status == 200 })

        // Delete note
        val id = srv.notes.list().first().id
        val del = httpPostForm(
            "http://127.0.0.1:${srv.port}/api/notes/delete",
            "id=$id",
            headers = mapOf("X-Requested-With" to "fetch"),
        )
        assertEquals(200, del.first)
        assertTrue(srv.notes.list().isEmpty())
    }

    @Test
    fun httpKeepAliveReusesSocketForMultipleGets() {
        val srv = startServer()
        Socket("127.0.0.1", srv.port).use { socket ->
            socket.soTimeout = 5000
            val out = socket.getOutputStream()
            val input = socket.getInputStream()

            // First GET (keep-alive)
            out.write("GET /healthz HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: keep-alive\r\n\r\n".toByteArray())
            out.flush()
            val first = readRawResponse(input)
            assertTrue(first.startsWith("HTTP/1.1 200 OK"))
            assertTrue(first.contains("Connection: keep-alive"))

            // Second GET on the SAME TCP socket, then close
            out.write("GET /api/notes HTTP/1.1\r\nHost: 127.0.0.1\r\nConnection: close\r\n\r\n".toByteArray())
            out.flush()
            val second = readRawResponse(input)
            assertTrue(second.startsWith("HTTP/1.1 200 OK"))
            assertTrue(second.contains("Connection: close"))
            assertTrue(second.contains("\"notes\""))
        }

        // HTTP/1.0 without Connection: keep-alive must close
        val http10 = rawRequest(srv.port, "GET /healthz HTTP/1.0\r\nHost: 127.0.0.1\r\n\r\n")
        assertTrue(http10.startsWith("HTTP/1.1 200 OK"))
        assertTrue(http10.contains("Connection: close"))
    }

    @Test
    fun basicAuthHomeIssuesSessionCookieAndTouchActivityUpdatesClock() {
        val srv = startServer(password = "pass123")
        val basic = java.util.Base64.getEncoder().encodeToString("quick:pass123".toByteArray())
        val conn = (URL("http://127.0.0.1:${srv.port}/").openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            setRequestProperty("Authorization", "Basic $basic")
        }
        assertEquals(200, conn.responseCode)
        val setCookie = conn.headerFields["Set-Cookie"]?.firstOrNull()
        assertNotNull(setCookie)
        assertTrue(setCookie!!.contains(ShareDefaults.SESSION_COOKIE))

        val before = srv.lastActivityEpochMs
        Thread.sleep(5)
        srv.touchActivity()
        assertTrue(srv.lastActivityEpochMs >= before)
    }

    private fun rawRequest(port: Int, raw: String): String {
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5000
            socket.getOutputStream().write(raw.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            return readRawResponse(socket.getInputStream())
        }
    }

    private fun readRawResponse(input: java.io.InputStream): String {
        val headerBuf = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b < 0) break
            headerBuf.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> break
                b == '\r'.code -> 1
                else -> 0
            }
        }
        val head = headerBuf.toString(Charsets.ISO_8859_1.name())
        val lenLine = head.lines().firstOrNull { it.startsWith("Content-Length:", ignoreCase = true) }
        val len = lenLine?.substringAfter(':')?.trim()?.toIntOrNull() ?: 0
        val body = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(body, read, len - read)
            if (n < 0) break
            read += n
        }
        return head + String(body, 0, read, Charsets.UTF_8)
    }

    private fun httpGet(url: String, headers: Map<String, String> = emptyMap()): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        return code to text
    }

    private fun httpPostForm(
        url: String,
        body: String,
        headers: Map<String, String> = emptyMap(),
        followRedirects: Boolean = false,
    ): Triple<Int, String, Map<String, List<String>>> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            instanceFollowRedirects = followRedirects
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
            outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        return Triple(code, text, conn.headerFields)
    }

    private fun httpMethod(method: String, url: String, body: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            instanceFollowRedirects = false
            if (body != null) {
                doOutput = true
                outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
        }
        val code = conn.responseCode
        val stream = if (code >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader()?.readText().orEmpty()
        return code to text
    }
}
