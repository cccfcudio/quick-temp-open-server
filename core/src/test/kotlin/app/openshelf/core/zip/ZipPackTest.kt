package app.openshelf.core.zip

import app.openshelf.core.model.FileEntry
import app.openshelf.core.model.MountInfo
import app.openshelf.core.store.DirectoryFileStore
import app.openshelf.core.store.FileStore
import app.openshelf.core.store.StoreException
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.zip.ZipInputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ZipPackTest {
    @Test
    fun packsANestedFolderAndASelection() {
        val root = Files.createTempDirectory("openshelf-zip").toFile()
        try {
            File(root, "box/sub").mkdirs()
            File(root, "box/sub/a.txt").writeText("alpha")
            File(root, "box/b.txt").writeText("beta")
            File(root, "box/empty").mkdirs()
            File(root, "secret.txt").writeText("hidden")
            val store = DirectoryFileStore(listOf(DirectoryFileStore.Root("share", "分享夾", root)))

            val plans = ZipPack.planTree(store, "share", "box")
            val out = ByteArrayOutputStream()
            var ticks = 0
            ZipPack.write(store, plans, out) { _, _, _ -> ticks += 1 }
            assertEquals(plans.size, ticks)
            val packed = readZip(out.toByteArray())
            assertEquals("alpha", packed["box/sub/a.txt"])
            assertEquals("beta", packed["box/b.txt"])
            assertTrue(packed.containsKey("box/empty/"))
            assertTrue(packed.keys.none { it.contains("secret") || it.contains("..") })

            val selected = ZipPack.planSelection(store, "share", listOf("box/b.txt", "secret.txt"))
            val picked = ByteArrayOutputStream()
            ZipPack.write(store, selected, picked)
            val names = readZip(picked.toByteArray())
            assertEquals("beta", names["b.txt"])
            assertEquals("hidden", names["secret.txt"])
            assertEquals(2, names.keys.count { !it.endsWith("/") })
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun emptyDirectoryStillHasAMarkerAndLimitsFailClosed() {
        val root = Files.createTempDirectory("openshelf-zip-limit").toFile()
        try {
            File(root, "empty").mkdirs()
            File(root, "one.txt").writeText("1234567890")
            File(root, "two.txt").writeText("1234567890")
            File(root, "three.txt").writeText("1234567890")
            val store = DirectoryFileStore(listOf(DirectoryFileStore.Root("share", "分享夾", root)))
            val empty = ZipPack.planTree(store, "share", "empty")
            assertEquals(listOf("empty/"), empty.map { it.archiveName })
            assertTrue(empty.single().directory)

            try {
                ZipPack.planTree(store, "share", "", maxEntries = 2)
                fail("應拒絕太多項目")
            } catch (error: StoreException) {
                assertEquals(413, error.status)
                assertEquals("檔案太多，無法打包", error.message)
            }

            try {
                ZipPack.planSelection(store, "share", listOf("../secret.txt"))
                fail("應拒絕越界路徑")
            } catch (error: StoreException) {
                assertEquals(400, error.status)
            }

            val plans = ZipPack.planTree(store, "share", "", maxBytes = 10_000)
            try {
                ZipPack.write(store, plans, ByteArrayOutputStream(), maxBytes = 4)
                fail("應拒絕超出實際讀取上限")
            } catch (error: StoreException) {
                assertEquals(413, error.status)
            }
            assertEquals(0L, ZipPack.budgetBytes(5L * 1024 * 1024 * 1024, ZipPack.MAX_BYTES))
            assertEquals(5L * 1024 * 1024, ZipPack.budgetBytes(5L * 1024 * 1024, ZipPack.MAX_BYTES))
            assertEquals(0L, ZipPack.budgetBytes(0, ZipPack.MAX_BYTES))
            assertEquals(0L, ZipPack.budgetBytes(-1, ZipPack.MAX_BYTES))
            assertEquals("分享夾.zip", ZipPack.downloadName("分享夾"))
            assertEquals("a_b.zip", ZipPack.downloadName("a/b"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun streamingProgressAndMultiMountPackWork() {
        val dirA = Files.createTempDirectory("openshelf-zip-a").toFile()
        val dirB = Files.createTempDirectory("openshelf-zip-b").toFile()
        try {
            File(dirA, "photo.jpg").writeBytes(ByteArray(128) { it.toByte() })
            File(dirB, "notes.txt").writeText("hello multi mount")
            val store = DirectoryFileStore(
                listOf(
                    DirectoryFileStore.Root("m1", "Photos", dirA),
                    DirectoryFileStore.Root("m2", "Photos", dirB),
                ),
            )
            assertTrue(ZipPack.isAlreadyCompressed("photo.jpg"))
            assertTrue(ZipPack.isAlreadyCompressed("clip.MP4"))
            assertTrue(!ZipPack.isAlreadyCompressed("notes.txt"))

            val plans = ZipPack.planMounts(store, listOf("m1", "m2"))
            val out = ByteArrayOutputStream()
            val percentages = ArrayList<Int>()
            ZipPack.writeStreaming(store, plans, out) { progress ->
                percentages.add(progress.percent)
            }
            assertTrue(percentages.isNotEmpty())
            assertEquals(100, percentages.last())
            assertEquals(0, ZipPack.percent(500L, 0L))
            assertEquals(50, ZipPack.percent(50L, 100L))
            val entries = readZip(out.toByteArray())
            assertTrue(entries.containsKey("Photos/photo.jpg"))
            assertEquals("hello multi mount", entries["Photos_2/notes.txt"])
        } finally {
            dirA.deleteRecursively()
            dirB.deleteRecursively()
        }
    }

    @Test
    fun streamingPercentFollowsPackedBytesAndStaysZeroWhenSizeIsUnknown() {
        val root = Files.createTempDirectory("openshelf-zip-bytes").toFile()
        try {
            val payload = ByteArray(200 * 1024) { (it % 251).toByte() }
            File(root, "clip.jpg").writeBytes(payload)
            val store = DirectoryFileStore(listOf(DirectoryFileStore.Root("share", "分享夾", root)))
            val plans = ZipPack.planSelection(store, "share", listOf("clip.jpg"))
            val counting = CountingStream()
            val seen = ArrayList<ZipProgress>()
            val sizes = ArrayList<Int>()
            ZipPack.writeStreaming(store, plans, counting, progressIntervalNs = 0L) { progress ->
                seen.add(progress)
                sizes.add(counting.total)
            }
            assertTrue(seen.size >= 3)
            assertEquals(100, seen.last().percent)
            var previous = 0L
            var packedBeforeFinish = 0
            for (index in seen.indices) {
                val progress = seen[index]
                assertTrue(progress.doneBytes >= previous)
                previous = progress.doneBytes
                if (index < seen.lastIndex) {
                    assertTrue(progress.percent < 100)
                    assertEquals(
                        ZipPack.percent(progress.doneBytes, progress.totalBytes).coerceAtMost(99),
                        progress.percent,
                    )
                    if (progress.doneBytes > 0L) {
                        packedBeforeFinish = sizes[index]
                    }
                }
            }
            assertTrue(packedBeforeFinish > 0)
            assertTrue(counting.total > packedBeforeFinish)

            val unknown = ByteArray(80 * 1024) { 7 }
            val blind = object : FileStore {
                override fun mounts(): List<MountInfo> = emptyList()
                override fun list(mountId: String, relativePath: String): List<FileEntry> = emptyList()
                override fun stat(mountId: String, relativePath: String): FileEntry? = null
                override fun openRead(mountId: String, relativePath: String): InputStream = ByteArrayInputStream(unknown)
                override fun writeFile(mountId: String, relativePath: String, data: InputStream) = Unit
                override fun delete(mountId: String, relativePath: String) = Unit
                override fun mkdir(mountId: String, relativePath: String) = Unit
                override fun move(mountId: String, fromRelative: String, toRelative: String, overwrite: Boolean) = Unit
            }
            val hidden = listOf(ZipEntryPlan("share", "mystery.bin", "mystery.bin", 0L, false))
            val hiddenSeen = ArrayList<ZipProgress>()
            ZipPack.writeStreaming(blind, hidden, ByteArrayOutputStream(), progressIntervalNs = 0L) { progress ->
                hiddenSeen.add(progress)
            }
            assertTrue(hiddenSeen.size >= 2)
            assertEquals(100, hiddenSeen.last().percent)
            var grew = false
            var lastBytes = 0L
            for (index in 0 until hiddenSeen.lastIndex) {
                assertEquals(0, hiddenSeen[index].percent)
                if (hiddenSeen[index].doneBytes > lastBytes) {
                    grew = true
                }
                lastBytes = hiddenSeen[index].doneBytes
            }
            assertTrue(grew)
        } finally {
            root.deleteRecursively()
        }
    }

    private class CountingStream : OutputStream() {
        var total: Int = 0
            private set

        override fun write(value: Int) {
            total += 1
        }

        override fun write(buffer: ByteArray, offset: Int, length: Int) {
            total += length
        }

    }

    private fun readZip(body: ByteArray): Map<String, String> {
        val found = LinkedHashMap<String, String>()
        ZipInputStream(body.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                found[entry.name] = if (entry.isDirectory || entry.name.endsWith("/")) {
                    ""
                } else {
                    readAll(zip).toString(Charsets.UTF_8)
                }
                zip.closeEntry()
            }
        }
        return found
    }

    private fun readAll(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) {
                break
            }
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }
}
