package app.openshelf.core.auth

import app.openshelf.core.model.ShareDefaults
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal enum class AuthOutcome {
    OPEN,
    HEADER,
    COOKIE,
    DENIED,
}

internal class SessionStore(
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val sessions = LinkedHashMap<String, Long>()
    private val previews = LinkedHashMap<String, Long>()
    private var credentialFingerprint: String? = null

    @Synchronized
    fun issue(fingerprint: String): String {
        syncLocked(fingerprint)
        val now = clock()
        pruneLocked(sessions, now)
        val token = Token.randomHex(16)
        sessions[token] = now + ttlMs
        enforceCapLocked(sessions)
        return token
    }

    @Synchronized
    fun valid(token: String, fingerprint: String): Boolean {
        syncLocked(fingerprint)
        return validInLocked(sessions, token)
    }

    @Synchronized
    fun issuePreview(fingerprint: String): String {
        syncLocked(fingerprint)
        val now = clock()
        pruneLocked(previews, now)
        val token = Token.randomHex(16)
        previews[token] = now + ttlMs
        enforceCapLocked(previews)
        return token
    }

    @Synchronized
    fun validPreview(token: String, fingerprint: String): Boolean {
        syncLocked(fingerprint)
        return validInLocked(previews, token)
    }

    @Synchronized
    fun revoke(token: String) {
        sessions.remove(token)
    }

    @Synchronized
    fun clear() {
        sessions.clear()
        previews.clear()
    }

    private fun syncLocked(fingerprint: String) {
        val current = credentialFingerprint
        if (current != null && current != fingerprint) {
            sessions.clear()
            previews.clear()
        }
        credentialFingerprint = fingerprint
    }

    private fun validInLocked(map: LinkedHashMap<String, Long>, token: String): Boolean {
        val expiresAt = map[token] ?: return false
        if (clock() > expiresAt) {
            map.remove(token)
            return false
        }
        return true
    }

    private fun pruneLocked(map: LinkedHashMap<String, Long>, now: Long) {
        val iterator = map.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().value < now) {
                iterator.remove()
            }
        }
    }

    private fun enforceCapLocked(map: LinkedHashMap<String, Long>) {
        val iterator = map.entries.iterator()
        while (map.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }

    companion object {
        const val DEFAULT_TTL_MS: Long = 12L * 60L * 60L * 1000L
        const val DEFAULT_MAX_ENTRIES: Int = 512
    }
}

internal class AuthRateLimiter(
    private val maxFailures: Int = 10,
    private val windowMs: Long = 60_000L,
    private val lockoutMs: Long = 60_000L,
    private val maxKeys: Int = 1024,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Bucket(
        var windowStartMs: Long,
        var failures: Int,
        var lockedUntilMs: Long,
    )

    private val buckets = LinkedHashMap<String, Bucket>()

    @Synchronized
    fun retryAfterSeconds(key: String): Long {
        if (maxFailures <= 0) {
            return 0L
        }
        val now = clock()
        val bucket = buckets[key] ?: return 0L
        if (bucket.lockedUntilMs > now) {
            return ((bucket.lockedUntilMs - now + 999L) / 1000L).coerceAtLeast(1L)
        }
        if (now - bucket.windowStartMs > windowMs) {
            buckets.remove(key)
        }
        return 0L
    }

    @Synchronized
    fun recordFailure(key: String) {
        if (maxFailures <= 0) {
            return
        }
        val now = clock()
        val bucket = buckets[key]
        if (bucket == null || now - bucket.windowStartMs > windowMs) {
            pruneLocked(now)
            val created = Bucket(
                windowStartMs = now,
                failures = 1,
                lockedUntilMs = if (1 >= maxFailures) now + lockoutMs else 0L,
            )
            buckets[key] = created
            return
        }
        bucket.failures += 1
        if (bucket.failures >= maxFailures) {
            bucket.lockedUntilMs = now + lockoutMs
        }
    }

    @Synchronized
    fun recordSuccess(key: String) {
        buckets.remove(key)
    }

    private fun pruneLocked(now: Long) {
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next().value
            if (entry.lockedUntilMs <= now && now - entry.windowStartMs > windowMs) {
                iterator.remove()
            }
        }
        val capIterator = buckets.entries.iterator()
        while (buckets.size >= maxKeys && capIterator.hasNext()) {
            capIterator.next()
            capIterator.remove()
        }
    }
}

internal class AccessGuard(
    private val password: () -> String,
    private val username: () -> String,
    private val sessions: SessionStore,
) {
    fun allow(headers: Map<String, String>): Boolean = authenticate(headers) != AuthOutcome.DENIED

    fun authenticate(headers: Map<String, String>): AuthOutcome {
        val expected = password()
        if (expected.isEmpty()) {
            return AuthOutcome.OPEN
        }
        val expectedUser = username().ifBlank { ShareDefaults.USERNAME }
        val fingerprint = credentialFingerprint(expectedUser, expected)
        val authorization = headers["authorization"]
        if (authorization != null) {
            if (authorization.startsWith("Bearer ", ignoreCase = true)) {
                if (Token.constantEquals(expected, authorization.substring(7).trim())) {
                    return AuthOutcome.HEADER
                }
            } else if (authorization.startsWith("Basic ", ignoreCase = true)) {
                val given = decodeBasicCredentials(authorization.substring(6).trim())
                if (
                    given != null &&
                    Token.constantEquals(expectedUser, given.first) &&
                    Token.constantEquals(expected, given.second)
                ) {
                    return AuthOutcome.HEADER
                }
            }
        }
        val headerToken = headers["x-quicktemp-token"]
        if (headerToken != null && Token.constantEquals(expected, headerToken.trim())) {
            return AuthOutcome.HEADER
        }
        val cookie = headers["cookie"]
        if (cookie != null) {
            val session = cookieValue(cookie, ShareDefaults.SESSION_COOKIE)
            if (session != null && validSession(session, fingerprint)) {
                return AuthOutcome.COOKIE
            }
        }
        return AuthOutcome.DENIED
    }

    fun issueSession(): String = sessions.issue(currentFingerprint())

    fun validSession(token: String): Boolean = validSession(token, currentFingerprint())

    fun issuePreview(): String = sessions.issuePreview(currentFingerprint())

    fun validPreview(token: String): Boolean {
        if (token.isEmpty() || token.length > 128) {
            return false
        }
        return sessions.validPreview(token, currentFingerprint())
    }

    fun revokeSession(headers: Map<String, String>) {
        val cookie = headers["cookie"] ?: return
        val session = cookieValue(cookie, ShareDefaults.SESSION_COOKIE) ?: return
        sessions.revoke(session)
    }

    fun clearSessions() {
        sessions.clear()
    }

    private fun validSession(token: String, fingerprint: String): Boolean {
        if (token.isEmpty() || token.length > 128) {
            return false
        }
        return sessions.valid(token, fingerprint)
    }

    private fun currentFingerprint(): String {
        val expectedUser = username().ifBlank { ShareDefaults.USERNAME }
        return credentialFingerprint(expectedUser, password())
    }

    private fun credentialFingerprint(user: String, secret: String): String {
        return Token.sha256Hex("$user\u0000$secret")
    }
}

internal fun decodeBasicCredentials(encoded: String): Pair<String, String>? {
    val bytes = decodeBase64(encoded) ?: return null
    val text = bytes.toString(Charsets.UTF_8)
    val colon = text.indexOf(':')
    if (colon < 0) {
        return null
    }
    return text.substring(0, colon) to text.substring(colon + 1)
}

internal fun cookieValue(header: String, name: String): String? {
    for (part in header.split(';')) {
        val item = part.trim()
        val eq = item.indexOf('=')
        if (eq <= 0) {
            continue
        }
        if (item.substring(0, eq).trim() == name) {
            return item.substring(eq + 1).trim()
        }
    }
    return null
}

internal object Token {
    private val random = SecureRandom()
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

    fun randomHex(bytes: Int): String {
        val buffer = ByteArray(bytes)
        random.nextBytes(buffer)
        return buffer.joinToString("") { "%02x".format(it) }
    }

    fun password(length: Int = 12): String {
        return buildString(length) {
            repeat(length) {
                append(ALPHABET[random.nextInt(ALPHABET.length)])
            }
        }
    }

    fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun constantEquals(expected: String, given: String): Boolean {
        val digest = MessageDigest.getInstance("SHA-256")
        val left = digest.digest(expected.toByteArray(Charsets.UTF_8))
        val right = digest.digest(given.toByteArray(Charsets.UTF_8))
        return MessageDigest.isEqual(left, right)
    }
}

private fun decodeBase64(raw: String): ByteArray? {
    val trimmed = raw.trim()
    val padded = when (trimmed.length % 4) {
        2 -> "$trimmed=="
        3 -> "$trimmed="
        else -> trimmed
    }
    return try {
        Base64.getDecoder().decode(padded)
    } catch (error: IllegalArgumentException) {
        null
    }
}

object PasswordGenerator {
    fun generate(): String = Token.password()
}

object IdGenerator {
    fun newMountId(): String = "m" + Token.randomHex(4)
}
