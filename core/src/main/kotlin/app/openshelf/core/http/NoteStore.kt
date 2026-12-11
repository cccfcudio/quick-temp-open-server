package app.openshelf.core.http

import app.openshelf.core.auth.Token
import app.openshelf.core.json.JsonValue
import app.openshelf.core.json.MiniJson

data class NoteItem(
    val id: String,
    val text: String,
    val from: String,
    val createdEpochMs: Long,
)

/**
 * Thread-safe in-memory scratchpad shared between the Android app and Web UI
 * for bidirectional text/link quick transfer.
 */
class NoteStore(
    private val maxItems: Int = 50,
    private val maxChars: Int = 64 * 1024,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val items = ArrayList<NoteItem>()
    @Volatile
    private var listener: ((List<NoteItem>) -> Unit)? = null

    fun setListener(callback: ((List<NoteItem>) -> Unit)?) {
        listener = callback
        if (callback != null) {
            callback(list())
        }
    }

    @Synchronized
    fun list(): List<NoteItem> = items.toList()

    fun add(rawText: String, from: String): NoteItem? {
        val cleaned = rawText.trim()
        if (cleaned.isEmpty()) {
            return null
        }
        val capped = if (cleaned.length > maxChars) cleaned.substring(0, maxChars) else cleaned
        val item = NoteItem(
            id = Token.randomHex(6),
            text = capped,
            from = from.ifBlank { "網頁" },
            createdEpochMs = clock(),
        )
        val snapshot = synchronized(this) {
            items.add(0, item)
            while (items.size > maxItems) {
                items.removeAt(items.lastIndex)
            }
            items.toList()
        }
        listener?.invoke(snapshot)
        return item
    }

    fun delete(id: String): Boolean {
        val (removed, snapshot) = synchronized(this) {
            val idx = items.indexOfFirst { it.id == id }
            if (idx < 0) {
                false to null
            } else {
                items.removeAt(idx)
                true to items.toList()
            }
        }
        if (snapshot != null) {
            listener?.invoke(snapshot)
        }
        return removed
    }

    fun clear() {
        val snapshot = synchronized(this) {
            if (items.isEmpty()) {
                return
            }
            items.clear()
            emptyList<NoteItem>()
        }
        listener?.invoke(snapshot)
    }

    fun toJson(snapshot: List<NoteItem> = list()): ByteArray {
        val arr = snapshot.map { item ->
            MiniJson.obj(
                "id" to MiniJson.str(item.id),
                "text" to MiniJson.str(item.text),
                "from" to MiniJson.str(item.from),
                "created" to MiniJson.num(item.createdEpochMs),
            )
        }
        return MiniJson.stringify(
            MiniJson.obj(
                "notes" to MiniJson.arr(arr),
            ),
        ).toByteArray(Charsets.UTF_8)
    }
}
