package app.openshelf.core.http

data class ActivityEvent(
    val epochMs: Long,
    val clientIp: String,
    val method: String,
    val path: String,
    val status: Int,
    val note: String = "",
)

/**
 * Thread-safe bounded ring buffer of recent HTTP requests and auth events
 * so the user can monitor who accessed their temporary server.
 */
class ActivityLog(
    private val maxEvents: Int = 100,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val events = ArrayDeque<ActivityEvent>()
    @Volatile
    private var listener: ((List<ActivityEvent>) -> Unit)? = null

    fun setListener(callback: ((List<ActivityEvent>) -> Unit)?) {
        listener = callback
        if (callback != null) {
            callback(snapshot())
        }
    }

    @Synchronized
    fun snapshot(): List<ActivityEvent> = events.toList()

    fun record(clientIp: String, method: String, path: String, status: Int, note: String = "") {
        val event = ActivityEvent(
            epochMs = clock(),
            clientIp = clientIp,
            method = method,
            path = path.take(200),
            status = status,
            note = note.take(120),
        )
        val snap = synchronized(this) {
            events.addFirst(event)
            while (events.size > maxEvents) {
                events.removeLast()
            }
            events.toList()
        }
        listener?.invoke(snap)
    }

    fun clear() {
        val snap = synchronized(this) {
            if (events.isEmpty()) {
                return
            }
            events.clear()
            emptyList<ActivityEvent>()
        }
        listener?.invoke(snap)
    }
}
