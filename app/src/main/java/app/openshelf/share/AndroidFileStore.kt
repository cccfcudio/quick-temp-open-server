package app.openshelf.share

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import app.openshelf.core.http.mimeFor
import app.openshelf.core.model.FileEntry
import app.openshelf.core.model.MountInfo
import app.openshelf.core.model.StoredMount
import app.openshelf.core.model.StoredMountKind
import app.openshelf.core.store.DirectoryFileStore
import app.openshelf.core.store.FileStore
import app.openshelf.core.store.Paths
import app.openshelf.core.store.SeekableContent
import app.openshelf.core.store.StoreException
import app.openshelf.core.text.TextFormat
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

internal sealed interface PreviewTarget {
    data class Disk(val file: File) : PreviewTarget
    data class Document(val uri: Uri) : PreviewTarget
}

class AndroidFileStore(
    private val context: Context,
    private val storedMounts: () -> List<StoredMount>,
) : FileStore {
    // Only guards short SAF metadata mutations (create/delete/rename), NEVER long I/O streams.
    private val safMutationLock = Any()

    private data class SafNode(
        val documentId: String,
        val uri: Uri,
        val name: String,
        val directory: Boolean,
        val size: Long,
        val modifiedEpochMs: Long,
    )

    override fun mounts(): List<MountInfo> = storedMounts().map { MountInfo(it.id, it.displayName) }

    override fun list(mountId: String, relativePath: String): List<FileEntry> {
        val mount = mount(mountId)
        return when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().list(mountId, relativePath)
            StoredMountKind.SAF_TREE -> saf {
                val treeUri = Uri.parse(mount.location)
                val target = resolveSafNode(treeUri, mount.displayName, relativePath)
                    ?: throw StoreException(404, "搵唔到")
                if (!target.directory) {
                    throw StoreException(400, "唔係資料夾")
                }
                queryChildren(treeUri, target.documentId)
                    ?.map { child ->
                        FileEntry(
                            name = child.name,
                            directory = child.directory,
                            size = resolveByteSize(child.uri, child.directory, child.size),
                            modifiedEpochMs = child.modifiedEpochMs,
                        )
                    }
                    ?.sortedWith(ENTRY_ORDER)
                    ?: fallbackList(mount, relativePath)
            }
        }
    }

    override fun stat(mountId: String, relativePath: String): FileEntry? {
        val mount = mount(mountId)
        val relative = clean(relativePath)
        return when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().stat(mountId, relative)
            StoredMountKind.SAF_TREE -> saf {
                val treeUri = Uri.parse(mount.location)
                val node = resolveSafNode(treeUri, mount.displayName, relative) ?: return@saf null
                if (relative.isEmpty()) {
                    FileEntry(mount.displayName, true, 0L, node.modifiedEpochMs)
                } else {
                    FileEntry(
                        name = node.name,
                        directory = node.directory,
                        size = resolveByteSize(node.uri, node.directory, node.size),
                        modifiedEpochMs = node.modifiedEpochMs,
                    )
                }
            }
        }
    }

    internal fun previewTarget(mountId: String, relativePath: String): PreviewTarget? {
        return try {
            val mount = mount(mountId)
            val relative = clean(relativePath)
            if (relative.isEmpty()) {
                return null
            }
            when (mount.kind) {
                StoredMountKind.APP_DIRECTORY -> {
                    val file = File(mount.location, relative)
                    if (file.isFile) PreviewTarget.Disk(file) else null
                }
                StoredMountKind.SAF_TREE -> {
                    val treeUri = Uri.parse(mount.location)
                    val node = resolveSafNode(treeUri, mount.displayName, relative) ?: return null
                    if (!node.directory) PreviewTarget.Document(node.uri) else null
                }
            }
        } catch (error: StoreException) {
            null
        } catch (error: SecurityException) {
            null
        } catch (error: IOException) {
            null
        }
    }

    override fun openRead(mountId: String, relativePath: String): InputStream {
        val mount = mount(mountId)
        return when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().openRead(mountId, relativePath)
            StoredMountKind.SAF_TREE -> saf {
                val treeUri = Uri.parse(mount.location)
                val node = resolveSafNode(treeUri, mount.displayName, relativePath)
                    ?: throw StoreException(404, "搵唔到")
                if (node.directory) {
                    throw StoreException(400, "唔係檔案")
                }
                context.contentResolver.openInputStream(node.uri) ?: throw StoreException(403, "無法讀取")
            }
        }
    }

    override fun openSeekable(mountId: String, relativePath: String): SeekableContent? {
        val mount = mount(mountId)
        return when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().openSeekable(mountId, relativePath)
            StoredMountKind.SAF_TREE -> saf {
                val treeUri = Uri.parse(mount.location)
                val node = resolveSafNode(treeUri, mount.displayName, relativePath)
                    ?: throw StoreException(404, "搵唔到")
                if (node.directory) {
                    throw StoreException(400, "唔係檔案")
                }
                val pfd = try {
                    context.contentResolver.openFileDescriptor(node.uri, "r")
                } catch (_: Exception) {
                    null
                } ?: return@saf null
                if (pfd.statSize < 0L) {
                    pfd.close()
                    return@saf null
                }
                val fis = FileInputStream(pfd.fileDescriptor)
                val channel = fis.channel
                val channelSize = try {
                    channel.size()
                } catch (_: IOException) {
                    fis.close()
                    pfd.close()
                    return@saf null
                }
                if (channelSize < 0L) {
                    fis.close()
                    pfd.close()
                    return@saf null
                }
                object : SeekableContent {
                    override val length: Long = channelSize

                    override fun readAt(position: Long, buffer: ByteArray, offset: Int, count: Int): Int {
                        return channel.read(ByteBuffer.wrap(buffer, offset, count), position)
                    }

                    override fun close() {
                        try {
                            fis.close()
                        } finally {
                            pfd.close()
                        }
                    }
                }
            }
        }
    }

    override fun writeFile(mountId: String, relativePath: String, data: InputStream) {
        val mount = mount(mountId)
        when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().writeFile(mountId, relativePath, data)
            StoredMountKind.SAF_TREE -> saf {
                val relative = clean(relativePath)
                if (relative.isEmpty()) {
                    throw StoreException(400, "路徑唔合法")
                }
                val parentRelative = Paths.parentRelative(relative) ?: throw StoreException(400, "路徑唔合法")
                val name = Paths.fileName(relative)
                val treeUri = Uri.parse(mount.location)
                val targetUri = synchronized(safMutationLock) {
                    val parentNode = resolveSafNode(treeUri, mount.displayName, parentRelative)
                        ?: throw StoreException(409, "上層資料夾唔存在")
                    if (!parentNode.directory) {
                        throw StoreException(409, "上層資料夾唔存在")
                    }
                    val existing = resolveSafNode(treeUri, mount.displayName, relative)
                    if (existing != null) {
                        if (existing.directory) {
                            throw StoreException(409, "同名資料夾已經存在")
                        }
                        deleteDocumentUri(existing.uri)
                    }
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        parentNode.uri,
                        mimeFor(name).substringBefore(';'),
                        name,
                    ) ?: throw StoreException(403, "無法寫入")
                }
                // Stream outside safMutationLock so concurrent downloads/browsing are never blocked.
                val output = context.contentResolver.openOutputStream(targetUri, "wt")
                    ?: throw StoreException(403, "無法寫入")
                output.use { data.copyTo(it, bufferSize = 32 * 1024) }
            }
        }
    }

    override fun delete(mountId: String, relativePath: String) {
        val mount = mount(mountId)
        when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().delete(mountId, relativePath)
            StoredMountKind.SAF_TREE -> saf {
                val relative = clean(relativePath)
                if (relative.isEmpty()) {
                    throw StoreException(400, "唔可以刪除掛載根目錄")
                }
                synchronized(safMutationLock) {
                    val treeUri = Uri.parse(mount.location)
                    val node = resolveSafNode(treeUri, mount.displayName, relative)
                        ?: throw StoreException(404, "搵唔到")
                    if (!deleteDocumentUri(node.uri)) {
                        throw StoreException(403, "無法刪除")
                    }
                }
            }
        }
    }

    override fun mkdir(mountId: String, relativePath: String) {
        val mount = mount(mountId)
        when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().mkdir(mountId, relativePath)
            StoredMountKind.SAF_TREE -> saf {
                val relative = clean(relativePath)
                if (relative.isEmpty()) {
                    throw StoreException(400, "路徑唔合法")
                }
                val parentRelative = Paths.parentRelative(relative) ?: throw StoreException(400, "路徑唔合法")
                val treeUri = Uri.parse(mount.location)
                synchronized(safMutationLock) {
                    val parentNode = resolveSafNode(treeUri, mount.displayName, parentRelative)
                        ?: throw StoreException(409, "上層資料夾唔存在")
                    if (!parentNode.directory) {
                        throw StoreException(409, "上層資料夾唔存在")
                    }
                    if (resolveSafNode(treeUri, mount.displayName, relative) != null) {
                        throw StoreException(405, "已經存在")
                    }
                    val name = Paths.fileName(relative)
                    DocumentsContract.createDocument(
                        context.contentResolver,
                        parentNode.uri,
                        DocumentsContract.Document.MIME_TYPE_DIR,
                        name,
                    ) ?: throw StoreException(403, "無法建立")
                }
            }
        }
    }

    override fun move(
        mountId: String,
        fromRelative: String,
        toRelative: String,
        overwrite: Boolean,
    ) {
        val mount = mount(mountId)
        when (mount.kind) {
            StoredMountKind.APP_DIRECTORY -> files().move(mountId, fromRelative, toRelative, overwrite)
            StoredMountKind.SAF_TREE -> saf { moveSaf(mount, fromRelative, toRelative, overwrite) }
        }
    }

    private fun moveSaf(mount: StoredMount, fromRelative: String, toRelative: String, overwrite: Boolean) {
        val from = clean(fromRelative)
        val to = clean(toRelative)
        if (from.isEmpty() || to.isEmpty()) {
            throw StoreException(400, "路徑唔合法")
        }
        val fromParentRelative = Paths.parentRelative(from) ?: throw StoreException(400, "路徑唔合法")
        val toParentRelative = Paths.parentRelative(to) ?: throw StoreException(400, "路徑唔合法")
        val name = Paths.fileName(to)
        val treeUri = Uri.parse(mount.location)
        val copyPlan = synchronized(safMutationLock) {
            val source = resolveSafNode(treeUri, mount.displayName, from)
                ?: throw StoreException(404, "搵唔到")
            val parent = resolveSafNode(treeUri, mount.displayName, toParentRelative)
                ?: throw StoreException(409, "上層資料夾唔存在")
            if (!parent.directory) {
                throw StoreException(409, "上層資料夾唔存在")
            }
            if (from == to) {
                return
            }
            if (fromParentRelative == toParentRelative) {
                val existing = resolveSafNode(treeUri, mount.displayName, to)
                if (existing != null) {
                    if (!overwrite) {
                        throw StoreException(412, "目標已經存在")
                    }
                    deleteDocumentUri(existing.uri)
                }
                val renamed = try {
                    DocumentsContract.renameDocument(context.contentResolver, source.uri, name)
                } catch (_: Exception) {
                    null
                }
                if (renamed == null) {
                    throw StoreException(403, "無法移動")
                }
                return
            }
            if (source.directory) {
                throw StoreException(501, "暫不支援搬移資料夾去另一層")
            }
            val existing = resolveSafNode(treeUri, mount.displayName, to)
            if (existing != null) {
                if (!overwrite) {
                    throw StoreException(412, "目標已經存在")
                }
                deleteDocumentUri(existing.uri)
            }
            val createdUri = DocumentsContract.createDocument(
                context.contentResolver,
                parent.uri,
                mimeFor(name).substringBefore(';'),
                name,
            ) ?: throw StoreException(403, "無法寫入")
            Pair(source.uri, createdUri)
        }
        // Stream cross-folder move outside safMutationLock.
        val (sourceUri, targetUri) = copyPlan
        val input = context.contentResolver.openInputStream(sourceUri) ?: throw StoreException(403, "無法讀取")
        input.use { stream ->
            val output = context.contentResolver.openOutputStream(targetUri, "wt")
                ?: throw StoreException(403, "無法寫入")
            output.use { stream.copyTo(it, bufferSize = 32 * 1024) }
        }
        synchronized(safMutationLock) {
            if (!deleteDocumentUri(sourceUri)) {
                throw StoreException(403, "無法刪除來源")
            }
        }
    }

    private fun deleteDocumentUri(uri: Uri): Boolean {
        return try {
            DocumentsContract.deleteDocument(context.contentResolver, uri)
        } catch (_: Exception) {
            DocumentFile.fromSingleUri(context, uri)?.delete() == true
        }
    }

    private fun files(): DirectoryFileStore {
        val roots = storedMounts().filter { it.kind == StoredMountKind.APP_DIRECTORY }.map { mount ->
            DirectoryFileStore.Root(mount.id, mount.displayName, File(mount.location))
        }
        return DirectoryFileStore(roots)
    }

    private fun mount(mountId: String): StoredMount {
        if (!Paths.isMountId(mountId)) {
            throw StoreException(400, "路徑唔合法")
        }
        return storedMounts().firstOrNull { it.id == mountId } ?: throw StoreException(404, "搵唔到掛載")
    }

    private fun clean(relativePath: String): String {
        return Paths.normalizeRelative(relativePath) ?: throw StoreException(400, "路徑唔合法")
    }

    private fun resolveSafNode(treeUri: Uri, mountName: String, relativePath: String): SafNode? {
        val relative = clean(relativePath)
        val rootId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val rootUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)
        var current = querySelf(treeUri, rootId, mountName) ?: SafNode(
            documentId = rootId,
            uri = rootUri,
            name = mountName,
            directory = true,
            size = 0L,
            modifiedEpochMs = 0L,
        )
        if (relative.isEmpty()) {
            return current
        }
        for (segment in relative.split('/')) {
            if (!current.directory) {
                return null
            }
            val children = queryChildren(treeUri, current.documentId) ?: return null
            current = children.firstOrNull { it.name == segment } ?: return null
        }
        return current
    }

    private fun querySelf(treeUri: Uri, documentId: String, fallbackName: String): SafNode? {
        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
        return try {
            context.contentResolver.query(uri, PROJECTION, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    return null
                }
                val id = cursor.getString(0) ?: documentId
                val name = cursor.getString(1) ?: fallbackName
                val mime = cursor.getString(2)
                val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                val modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                SafNode(
                    documentId = id,
                    uri = uri,
                    name = name,
                    directory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                    size = size,
                    modifiedEpochMs = modified,
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryChildren(treeUri: Uri, parentDocId: String): List<SafNode>? {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        return try {
            context.contentResolver.query(childrenUri, PROJECTION, null, null, null)?.use { cursor ->
                val result = ArrayList<SafNode>(cursor.count.coerceAtLeast(0))
                while (cursor.moveToNext()) {
                    val docId = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val mime = cursor.getString(2)
                    val size = if (cursor.isNull(3)) 0L else cursor.getLong(3)
                    val modified = if (cursor.isNull(4)) 0L else cursor.getLong(4)
                    result.add(
                        SafNode(
                            documentId = docId,
                            uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId),
                            name = name,
                            directory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                            size = size,
                            modifiedEpochMs = modified,
                        ),
                    )
                }
                result
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun fallbackList(mount: StoredMount, relativePath: String): List<FileEntry> {
        val document = resolveDocument(mount, relativePath) ?: throw StoreException(404, "搵唔到")
        if (!document.isDirectory) {
            throw StoreException(400, "唔係資料夾")
        }
        return document.listFiles()
            .mapNotNull { doc ->
                val entryName = doc.name ?: return@mapNotNull null
                FileEntry(
                    name = entryName,
                    directory = doc.isDirectory,
                    size = resolveByteSize(doc.uri, doc.isDirectory, doc.length()),
                    modifiedEpochMs = doc.lastModified(),
                )
            }
            .sortedWith(ENTRY_ORDER)
    }

    private fun resolveDocument(mount: StoredMount, relativePath: String): DocumentFile? {
        val relative = clean(relativePath)
        val treeUri = Uri.parse(mount.location)
        val node = resolveSafNode(treeUri, mount.displayName, relative)
        if (node != null) {
            return DocumentFile.fromTreeUri(context, node.uri)
                ?: DocumentFile.fromSingleUri(context, node.uri)
        }
        val root = DocumentFile.fromTreeUri(context, treeUri) ?: return null
        if (relative.isEmpty()) {
            return root
        }
        var current = root
        for (segment in relative.split('/')) {
            current = current.findFile(segment) ?: return null
        }
        return current
    }

    private fun resolveByteSize(uri: Uri, directory: Boolean, metadata: Long): Long {
        if (directory) {
            return 0L
        }
        if (metadata > 0L) {
            return metadata
        }
        val stat = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
        } catch (error: SecurityException) {
            0L
        } catch (error: IOException) {
            0L
        }
        return TextFormat.chooseByteSize(metadata, stat)
    }

    private inline fun <T> saf(block: () -> T): T {
        try {
            return block()
        } catch (error: StoreException) {
            throw error
        } catch (error: SecurityException) {
            throw StoreException(403, "沒有權限")
        } catch (error: IOException) {
            throw StoreException(403, "無法讀寫")
        }
    }

    private companion object {
        val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val ENTRY_ORDER: Comparator<FileEntry> =
            compareBy<FileEntry> { !it.directory }.thenBy { it.name.lowercase() }
    }
}
