package app.openshelf.core.store

import app.openshelf.core.model.FileEntry
import app.openshelf.core.model.MountInfo
import java.io.Closeable
import java.io.InputStream

interface SeekableContent : Closeable {
    val length: Long

    fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int
}

interface FileStore {
    fun mounts(): List<MountInfo>

    fun list(mountId: String, relativePath: String): List<FileEntry>

    fun stat(mountId: String, relativePath: String): FileEntry?

    fun openRead(mountId: String, relativePath: String): InputStream

    /**
     * Optional random-access view for stores whose byte length is authoritative
     * (local files, seekable SAF file descriptors). Returning null falls back to
     * measured sequential streaming.
     */
    fun openSeekable(mountId: String, relativePath: String): SeekableContent? = null

    fun writeFile(mountId: String, relativePath: String, data: InputStream)

    fun delete(mountId: String, relativePath: String)

    fun mkdir(mountId: String, relativePath: String)

    fun move(mountId: String, fromRelative: String, toRelative: String, overwrite: Boolean)

    fun copy(mountId: String, fromRelative: String, toRelative: String, overwrite: Boolean) {
        val from = Paths.normalizeRelative(fromRelative) ?: throw StoreException(400, "路徑唔合法")
        val to = Paths.normalizeRelative(toRelative) ?: throw StoreException(400, "路徑唔合法")
        if (from.isEmpty() || to.isEmpty()) {
            throw StoreException(400, "路徑唔合法")
        }
        if (from == to || to.startsWith("$from/")) {
            throw StoreException(403, "唔可以複製到自己入面")
        }
        val source = stat(mountId, from) ?: throw StoreException(404, "搵唔到")
        val existing = stat(mountId, to)
        if (existing != null) {
            if (!overwrite) {
                throw StoreException(412, "目標已經存在")
            }
            delete(mountId, to)
        }
        copyRecursive(mountId, from, to, source.directory)
    }

    private fun copyRecursive(mountId: String, from: String, to: String, directory: Boolean) {
        if (!directory) {
            openRead(mountId, from).use { input ->
                writeFile(mountId, to, input)
            }
            return
        }
        mkdir(mountId, to)
        for (child in list(mountId, from)) {
            val srcChild = "$from/${child.name}"
            val dstChild = "$to/${child.name}"
            copyRecursive(mountId, srcChild, dstChild, child.directory)
        }
    }
}

class StoreException(val status: Int, message: String) : Exception(message)
