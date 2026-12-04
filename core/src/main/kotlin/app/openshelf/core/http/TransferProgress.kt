package app.openshelf.core.http

import app.openshelf.core.json.MiniJson

internal data class TransferSnapshot(
    val state: String,
    val percent: Int,
    val doneBytes: Long,
    val totalBytes: Long,
    val doneItems: Int,
    val totalItems: Int,
    val name: String,
    val message: String,
    val updatedAtMs: Long,
)

internal class TransferTracker(
    private val maxEntries: Int = 128,
    private val ttlMs: Long = 5L * 60L * 1000L,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val entries = LinkedHashMap<String, TransferSnapshot>()

    fun validId(raw: String?): String? {
        val id = raw?.trim() ?: return null
        if (id.isEmpty() || id.length > 64) {
            return null
        }
        for (ch in id) {
            val ok = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'
            if (!ok) {
                return null
            }
        }
        return id
    }

    @Synchronized
    fun start(opId: String?, totalItems: Int, totalBytes: Long, name: String) {
        val id = validId(opId) ?: return
        val now = clock()
        pruneLocked(now)
        entries[id] = TransferSnapshot(
            state = "running",
            percent = 0,
            doneBytes = 0L,
            totalBytes = totalBytes.coerceAtLeast(0L),
            doneItems = 0,
            totalItems = totalItems.coerceAtLeast(0),
            name = name,
            message = "",
            updatedAtMs = now,
        )
        enforceCapLocked()
    }

    @Synchronized
    fun update(
        opId: String?,
        doneItems: Int,
        totalItems: Int,
        doneBytes: Long,
        totalBytes: Long,
        percent: Int,
        name: String,
    ) {
        val id = validId(opId) ?: return
        entries[id] = TransferSnapshot(
            state = "running",
            percent = percent.coerceIn(0, 100),
            doneBytes = doneBytes.coerceAtLeast(0L),
            totalBytes = totalBytes.coerceAtLeast(0L),
            doneItems = doneItems.coerceAtLeast(0),
            totalItems = totalItems.coerceAtLeast(0),
            name = name,
            message = "",
            updatedAtMs = clock(),
        )
    }

    @Synchronized
    fun complete(opId: String?, doneItems: Int, doneBytes: Long) {
        val id = validId(opId) ?: return
        val existing = entries[id]
        val finalItems = maxOf(doneItems, existing?.totalItems ?: doneItems)
        val finalBytes = maxOf(doneBytes, existing?.totalBytes ?: doneBytes)
        entries[id] = TransferSnapshot(
            state = "done",
            percent = 100,
            doneBytes = doneBytes.coerceAtLeast(0L),
            totalBytes = finalBytes.coerceAtLeast(0L),
            doneItems = finalItems.coerceAtLeast(0),
            totalItems = finalItems.coerceAtLeast(0),
            name = "",
            message = "",
            updatedAtMs = clock(),
        )
    }

    @Synchronized
    fun fail(opId: String?, message: String) {
        val id = validId(opId) ?: return
        val existing = entries[id]
        entries[id] = TransferSnapshot(
            state = "error",
            percent = existing?.percent ?: 0,
            doneBytes = existing?.doneBytes ?: 0L,
            totalBytes = existing?.totalBytes ?: 0L,
            doneItems = existing?.doneItems ?: 0,
            totalItems = existing?.totalItems ?: 0,
            name = existing?.name ?: "",
            message = message,
            updatedAtMs = clock(),
        )
    }

    @Synchronized
    fun snapshot(opId: String?): TransferSnapshot? {
        val id = validId(opId) ?: return null
        val now = clock()
        pruneLocked(now)
        return entries[id]
    }

    fun toJson(snapshot: TransferSnapshot?): ByteArray {
        val data = if (snapshot == null) {
            MiniJson.obj(
                "state" to MiniJson.str("pending"),
                "percent" to MiniJson.num(0),
                "done_bytes" to MiniJson.num(0),
                "total_bytes" to MiniJson.num(0),
                "done_items" to MiniJson.num(0),
                "total_items" to MiniJson.num(0),
                "name" to MiniJson.str(""),
                "message" to MiniJson.str(""),
            )
        } else {
            MiniJson.obj(
                "state" to MiniJson.str(snapshot.state),
                "percent" to MiniJson.num(snapshot.percent.toLong()),
                "done_bytes" to MiniJson.num(snapshot.doneBytes),
                "total_bytes" to MiniJson.num(snapshot.totalBytes),
                "done_items" to MiniJson.num(snapshot.doneItems.toLong()),
                "total_items" to MiniJson.num(snapshot.totalItems.toLong()),
                "name" to MiniJson.str(snapshot.name),
                "message" to MiniJson.str(snapshot.message),
            )
        }
        return MiniJson.stringify(data).toByteArray(Charsets.UTF_8)
    }

    private fun pruneLocked(now: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            if (now - iterator.next().value.updatedAtMs > ttlMs) {
                iterator.remove()
            }
        }
    }

    private fun enforceCapLocked() {
        val iterator = entries.entries.iterator()
        while (entries.size > maxEntries && iterator.hasNext()) {
            iterator.next()
            iterator.remove()
        }
    }
}
