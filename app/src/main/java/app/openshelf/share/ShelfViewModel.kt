package app.openshelf.share

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.core.content.ContextCompat
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.openshelf.OpenShelfApp
import app.openshelf.R
import app.openshelf.core.auth.IdGenerator
import app.openshelf.core.auth.PasswordGenerator
import app.openshelf.core.browse.Listing
import app.openshelf.core.browse.ListingOptions
import app.openshelf.core.browse.SortDirection
import app.openshelf.core.browse.SortKey
import app.openshelf.core.model.FileEntry
import app.openshelf.core.model.ShareDefaults
import app.openshelf.core.model.StoredMount
import app.openshelf.core.model.StoredMountKind
import app.openshelf.core.model.TunnelMode
import app.openshelf.core.mpc.MpcImport
import app.openshelf.core.mpc.MpcPlanRow
import app.openshelf.core.mpc.MpcRowStatus
import app.openshelf.core.store.Paths
import android.provider.OpenableColumns
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

sealed interface ShelfScreen {
    data object Home : ShelfScreen
    data object Settings : ShelfScreen
    data object About : ShelfScreen
    data class Browser(val mountId: String?, val relative: String) : ShelfScreen
}

sealed interface BrowserRow {
    data class MountRow(val id: String, val name: String) : BrowserRow
    data class EntryRow(val entry: FileEntry) : BrowserRow
}

data class MpcPick(
    val token: Long,
    val name: String,
    val relative: String?,
    val initialUri: String?,
    val launched: Boolean,
)

sealed interface BrowserLoad {
    data object Loading : BrowserLoad
    data class Ready(
        val rows: List<BrowserRow>,
        val total: Int,
        val filtered: Int,
        val page: Int,
        val pages: Int,
        val pageSize: Int,
    ) : BrowserLoad
    data class Failed(val message: String) : BrowserLoad
}

class ShelfViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = (app as OpenShelfApp).prefs
    val mounts = prefs.mounts
    val username = prefs.username
    val password = prefs.password
    val port = prefs.port
    val readOnly = prefs.readOnly
    val autoStopMinutes = prefs.autoStopMinutes
    val tunnelMode = prefs.tunnelMode
    val tunnelToken = prefs.tunnelToken
    val tunnelCustomUrl = prefs.tunnelCustomUrl
    val share = ShareHub.state
    val notes = ShareHub.notes
    val activity = ShareHub.activity

    private val quickShareCountState = MutableStateFlow(0)
    val quickShareCount: StateFlow<Int> = quickShareCountState.asStateFlow()

    private val screenState = MutableStateFlow<ShelfScreen>(ShelfScreen.Home)
    val screen: StateFlow<ShelfScreen> = screenState.asStateFlow()

    private val browserState = MutableStateFlow<BrowserLoad>(BrowserLoad.Ready(emptyList(), 0, 0, 1, 1, 50))
    val browser: StateFlow<BrowserLoad> = browserState.asStateFlow()

    private val listingState = MutableStateFlow(prefs.currentListing())
    val listing: StateFlow<ListingOptions> = listingState.asStateFlow()

    private val selectingState = MutableStateFlow(false)
    val selecting: StateFlow<Boolean> = selectingState.asStateFlow()

    private val selectionState = MutableStateFlow<Set<String>>(emptySet())
    val selection: StateFlow<Set<String>> = selectionState.asStateFlow()

    private var cachedLocation: ShelfScreen.Browser? = null
    private var cachedRows: List<BrowserRow> = emptyList()

    private val pageState = MutableStateFlow(1)
    val page: StateFlow<Int> = pageState.asStateFlow()

    private val updateState = MutableStateFlow<UpdateStatus>(UpdateStatus.Checking)
    val updateStatus: StateFlow<UpdateStatus> = updateState.asStateFlow()

    val zip: StateFlow<ZipPhase> = ZipHub.phase
    val download: StateFlow<DownloadPhase> = DownloadHub.phase

    private val messageState = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = messageState.asStateFlow()

    private val importRowsState = MutableStateFlow<List<MpcPlanRow>?>(null)
    val mpcImport: StateFlow<List<MpcPlanRow>?> = importRowsState.asStateFlow()

    private val pickState = MutableStateFlow<MpcPick?>(null)
    val mpcPick: StateFlow<MpcPick?> = pickState.asStateFlow()

    private val pickQueue = ArrayList<MpcPlanRow>()
    private var pickToken = 0L
    private var importAdded = 0
    private var importSkipped = 0

    fun consumeMessage() {
        messageState.value = null
    }

    init {
        checkForUpdates()
        refreshQuickShareCount()
        viewModelScope.launch {
            ShareHub.activity.collect { events ->
                val latest = events.firstOrNull() ?: return@collect
                if (latest.method == "POST" || latest.method == "PUT" || latest.method == "DELETE") {
                    refreshQuickShareCount()
                }
            }
        }
    }

    fun checkForUpdates() {
        updateState.value = UpdateStatus.Checking
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { UpdateChecker.checkLatest() }
            updateState.value = result
        }
    }

    fun openHome() {
        clearSelection()
        screenState.value = ShelfScreen.Home
        refreshQuickShareCount()
    }

    fun openSettings() {
        clearSelection()
        screenState.value = ShelfScreen.Settings
    }

    fun setUsername(value: String) {
        prefs.setUsername(value)
        ShareHub.invalidateSessions()
    }

    fun setPassword(value: String) {
        val tunnel = ShareHub.state.value.tunnelPhase
        val tunnelUp = tunnel is TunnelPhase.Up ||
            tunnel is TunnelPhase.Starting ||
            tunnel is TunnelPhase.Confirming ||
            tunnel is TunnelPhase.Unreachable
        if (value.isEmpty() && tunnelUp) {
            return
        }
        prefs.setPassword(value)
        ShareHub.invalidateSessions()
    }

    fun setPort(text: String) {
        val value = text.toIntOrNull() ?: return
        prefs.setPort(value)
    }

    fun setReadOnly(enabled: Boolean) {
        prefs.setReadOnly(enabled)
    }

    fun setAutoStopMinutes(minutes: Int) {
        prefs.setAutoStopMinutes(minutes)
        ShareHub.resetIdleTimer()
    }

    fun setTunnelMode(mode: TunnelMode) {
        prefs.setTunnelMode(mode)
    }

    fun setTunnelToken(token: String) {
        prefs.setTunnelToken(token)
    }

    fun setTunnelCustomUrl(url: String) {
        prefs.setTunnelCustomUrl(url)
    }

    fun revokeAllSessions() {
        ShareHub.invalidateSessions()
        messageState.value = getApplication<Application>().getString(R.string.sessions_revoked)
    }

    fun addNote(text: String) {
        if (ShareHub.addNote(text, from = "手機") != null) {
            messageState.value = getApplication<Application>().getString(R.string.notes_added)
        }
    }

    fun deleteNote(id: String) {
        ShareHub.deleteNote(id)
    }

    fun clearNotes() {
        ShareHub.clearNotes()
    }

    fun clearActivity() {
        ShareHub.clearActivity()
    }

    fun generatePassword() {
        prefs.setPassword(PasswordGenerator.generate())
        ShareHub.invalidateSessions()
    }

    fun addTree(uri: Uri, result: Intent?) {
        if (!persistTree(uri, result)) {
            messageState.value = getApplication<Application>().getString(R.string.permission_not_kept)
            return
        }
        prefs.add(StoredMount(IdGenerator.newMountId(), treeName(uri), uri.toString(), StoredMountKind.SAF_TREE))
    }

    fun importMpc(uri: Uri) {
        if (pickState.value != null || pickQueue.isNotEmpty()) {
            messageState.value = getApplication<Application>().getString(R.string.import_mpc_busy)
            return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val rows = try {
                withContext(Dispatchers.IO) {
                    val text = MpcImportBridge.readText(app, uri)
                    MpcImportBridge.plan(app, text, prefs.currentMounts())
                }
            } catch (error: IllegalArgumentException) {
                messageState.value = app.getString(R.string.import_mpc_parse_error)
                return@launch
            } catch (error: Exception) {
                messageState.value = app.getString(R.string.import_mpc_read_error)
                return@launch
            }
            if (rows.isEmpty()) {
                messageState.value = app.getString(R.string.import_mpc_empty)
                return@launch
            }
            importRowsState.value = rows
        }
    }

    fun dismissMpcImport() {
        importRowsState.value = null
    }

    fun confirmMpcImport(selected: Set<String>) {
        val rows = importRowsState.value ?: return
        val app = getApplication<Application>()
        val chosen = rows.filter { it.profileId in selected && MpcImport.selectable(it.status) }
        if (chosen.isEmpty()) {
            Toast.makeText(app, app.getString(R.string.import_mpc_none), Toast.LENGTH_SHORT).show()
            return
        }
        importAdded = 0
        importSkipped = 0
        val picks = ArrayList<MpcPlanRow>()
        for (row in chosen) {
            when (row.status) {
                MpcRowStatus.READY -> if (mountReady(row)) {
                    importAdded += 1
                } else {
                    importSkipped += 1
                }
                MpcRowStatus.NEEDS_PERMISSION,
                MpcRowStatus.PRIVATE,
                -> picks.add(row)
                MpcRowStatus.DUPLICATE,
                MpcRowStatus.ALREADY_MOUNTED,
                MpcRowStatus.UNUSABLE,
                -> importSkipped += 1
            }
        }
        importRowsState.value = null
        pickQueue.clear()
        pickQueue.addAll(picks)
        advancePick()
    }

    fun markMpcPickLaunched() {
        val current = pickState.value ?: return
        if (!current.launched) {
            pickState.value = current.copy(launched = true)
        }
    }

    fun finishMpcPick(uri: Uri?, result: Intent?) {
        if (pickState.value == null) {
            return
        }
        val name = pickState.value?.name ?: return
        pickState.value = null
        if (uri == null) {
            importSkipped += 1 + pickQueue.size
            pickQueue.clear()
            reportImport()
            return
        }
        if (persistTree(uri, result) && mountLocation(name, uri.toString(), StoredMountKind.SAF_TREE)) {
            importAdded += 1
        } else {
            importSkipped += 1
        }
        advancePick()
    }

    fun mountAppShare() {
        val context = getApplication<Application>()
        val base = context.getExternalFilesDir(null) ?: context.filesDir
        val directory = File(base, "share")
        directory.mkdirs()
        val note = File(directory, "請放檔案到呢度.txt")
        if (!note.exists()) {
            note.writeText("呢個係快速臨時開放伺服器嘅應用程式分享夾。\n將檔案放喺呢度，就可以用本機網址或者 Try Cloudflare 分享。\n")
        }
        prefs.add(StoredMount("share", "分享夾", directory.absolutePath, StoredMountKind.APP_DIRECTORY))
    }

    fun remove(mount: StoredMount) {
        if (mount.kind == StoredMountKind.SAF_TREE) {
            try {
                getApplication<Application>().contentResolver.releasePersistableUriPermission(
                    Uri.parse(mount.location),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (error: SecurityException) {
                messageState.value = null
            }
        }
        prefs.remove(mount.id)
    }

    fun startSharing() = command(ShareService.ACTION_START)

    fun stopSharing() = command(ShareService.ACTION_STOP)

    fun startTunnel() = command(ShareService.ACTION_START_TUNNEL)

    fun retryTunnelNow() = command(ShareService.ACTION_RETRY_TUNNEL_NOW)

    fun stopTunnel() = command(ShareService.ACTION_STOP_TUNNEL)

    fun refreshLan() {
        ShareHub.refreshLan()
    }

    fun setListing(options: ListingOptions) {
        val previous = listingState.value
        val normalized = options.copy(pageSize = Listing.normalizePageSize(options.pageSize), query = options.query.take(200))
        listingState.value = normalized
        val viewChanged = previous.sort != normalized.sort ||
            previous.direction != normalized.direction ||
            previous.kind != normalized.kind ||
            previous.pageSize != normalized.pageSize ||
            previous.query != normalized.query
        if (viewChanged) {
            pageState.value = 1
        }
        if (previous.sort != normalized.sort ||
            previous.direction != normalized.direction ||
            previous.kind != normalized.kind ||
            previous.pageSize != normalized.pageSize
        ) {
            prefs.setListing(normalized)
        }
        publishArranged()
    }

    fun setPage(page: Int) {
        pageState.value = page.coerceAtLeast(1)
        publishArranged()
    }

    fun toggleSelectingMode() {
        if (selectingState.value) {
            clearSelection()
        } else {
            selectingState.value = true
        }
    }

    fun startSelect(name: String) {
        selectingState.value = true
        selectionState.value = selectionState.value + name
    }

    fun toggleSelect(name: String) {
        val next = if (name in selectionState.value) {
            selectionState.value - name
        } else {
            selectionState.value + name
        }
        selectionState.value = next
    }

    fun selectAll() {
        val names = visibleNames()
        if (names.isEmpty()) {
            return
        }
        selectionState.value = selectionState.value + names
        selectingState.value = true
    }

    fun clearSelection() {
        selectionState.value = emptySet()
        selectingState.value = false
    }

    fun selectedPathText(): String {
        val location = screenState.value as? ShelfScreen.Browser ?: return ""
        val mountId = location.mountId ?: return ""
        val mountName = prefs.currentMounts().firstOrNull { it.id == mountId }?.displayName ?: mountId
        return selectionState.value.sorted().joinToString("\n") { name ->
            val relative = if (location.relative.isEmpty()) name else "${location.relative}/$name"
            "$mountName/$relative"
        }
    }

    fun shareSelectedPaths() {
        val text = selectedPathText()
        if (text.isEmpty()) {
            return
        }
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, text)
        val chooser = Intent.createChooser(send, getApplication<Application>().getString(R.string.share_paths))
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        getApplication<Application>().startActivity(chooser)
    }

    fun deleteSelected() {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val mountId = location.mountId ?: return
        val names = selectionState.value.toList()
        if (names.isEmpty()) {
            return
        }
        viewModelScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                val store = AndroidFileStore(getApplication()) { prefs.currentMounts() }
                var count = 0
                var failure: String? = null
                for (name in names) {
                    val relative = if (location.relative.isEmpty()) name else "${location.relative}/$name"
                    try {
                        store.delete(mountId, relative)
                        count += 1
                    } catch (error: Exception) {
                        failure = error.message ?: getApplication<Application>().getString(R.string.delete_failed)
                    }
                }
                count to failure
            }
            if (screenState.value == location) {
                clearSelection()
                val (count, failure) = deleted
                messageState.value = failure
                    ?: getApplication<Application>().getString(R.string.deleted_count, count)
                refreshBrowser()
            }
        }
    }

    fun zipSelected() {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val names = selectionState.value.toList()
        if (names.isEmpty()) {
            messageState.value = getApplication<Application>().getString(R.string.download_none)
            return
        }
        val mountId = location.mountId
        if (mountId == null) {
            val label = if (names.size == 1) {
                prefs.currentMounts().firstOrNull { it.id == names[0] }?.displayName ?: names[0]
            } else {
                "folders-${names.size}"
            }
            startZip(ZipRequest("", "", emptyList(), label, mountIds = names))
            return
        }
        startZip(ZipRequest(mountId, location.relative, names, folderLabel(location)))
    }

    fun zipMount(mountId: String) {
        val label = prefs.currentMounts().firstOrNull { it.id == mountId }?.displayName ?: mountId
        startZip(ZipRequest(mountId, "", emptyList(), label))
    }

    fun zipSubfolder(name: String) {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val mountId = location.mountId ?: return
        val relative = if (location.relative.isEmpty()) name else "${location.relative}/$name"
        startZip(ZipRequest(mountId, relative, emptyList(), name))
    }

    fun downloadFile(name: String) {
        startDownload(listOf(name))
    }

    fun downloadSelected() {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val selected = selectionState.value.toList()
        if (selected.isEmpty()) {
            messageState.value = getApplication<Application>().getString(R.string.download_none)
            return
        }
        if (location.mountId == null) {
            zipSelected()
            return
        }
        val hasFolder = cachedRows.any { row ->
            row is BrowserRow.EntryRow && row.entry.directory && row.entry.name in selectionState.value
        }
        if (hasFolder) {
            zipSelected()
            return
        }
        startDownload(selected)
    }

    fun consumeDownload() {
        DownloadHub.acknowledge()
    }

    fun zipCurrentFolder() {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val mountId = location.mountId ?: return
        startZip(ZipRequest(mountId, location.relative, emptyList(), folderLabel(location)))
    }

    fun consumeZip() {
        ZipHub.acknowledge()
    }

    fun openBrowser() {
        clearSelection()
        pageState.value = 1
        screenState.value = ShelfScreen.Browser(null, "")
        refreshBrowser()
    }

    fun openAbout() {
        screenState.value = ShelfScreen.About
    }

    fun openMount(id: String) {
        clearSelection()
        pageState.value = 1
        screenState.value = ShelfScreen.Browser(id, "")
        refreshBrowser()
    }

    fun openDirectory(name: String) {
        val current = screenState.value as? ShelfScreen.Browser ?: return
        clearSelection()
        pageState.value = 1
        val relative = if (current.relative.isEmpty()) name else "${current.relative}/$name"
        screenState.value = current.copy(relative = relative)
        refreshBrowser()
    }

    fun goBack() {
        if (selectingState.value) {
            clearSelection()
            return
        }
        when (val current = screenState.value) {
            ShelfScreen.Home -> Unit
            ShelfScreen.Settings -> screenState.value = ShelfScreen.Home
            ShelfScreen.About -> screenState.value = ShelfScreen.Settings
            is ShelfScreen.Browser -> {
                if (current.relative.isNotEmpty()) {
                    val parent = if (current.relative.contains('/')) {
                        current.relative.substringBeforeLast('/')
                    } else {
                        ""
                    }
                    pageState.value = 1
                    screenState.value = current.copy(relative = parent)
                    refreshBrowser()
                } else if (current.mountId != null) {
                    pageState.value = 1
                    screenState.value = ShelfScreen.Browser(null, "")
                    refreshBrowser()
                } else {
                    screenState.value = ShelfScreen.Home
                }
            }
        }
    }

    private fun quickShareDir(): File {
        val app = getApplication<Application>()
        val base = app.getExternalFilesDir(null) ?: app.filesDir
        return File(base, "quick_share").apply { mkdirs() }
    }

    private fun ensureQuickShareMount(): StoredMount {
        val dir = quickShareDir()
        val label = getApplication<Application>().getString(R.string.quick_share_mount_name)
        val existing = prefs.currentMounts().firstOrNull { it.id == ShareDefaults.QUICK_SHARE_MOUNT_ID }
        if (existing != null) {
            return existing
        }
        val mount = StoredMount(
            id = ShareDefaults.QUICK_SHARE_MOUNT_ID,
            displayName = label,
            location = dir.absolutePath,
            kind = StoredMountKind.APP_DIRECTORY,
        )
        prefs.addFirst(mount)
        return mount
    }

    fun refreshQuickShareCount() {
        viewModelScope.launch {
            val count = withContext(Dispatchers.IO) {
                quickShareDir().listFiles()?.count { it.isFile } ?: 0
            }
            quickShareCountState.value = count
        }
    }

    fun openQuickShareBasket() {
        ensureQuickShareMount()
        openMount(ShareDefaults.QUICK_SHARE_MOUNT_ID)
    }

    fun importSharedUris(uris: List<Uri>) {
        if (uris.isEmpty()) {
            return
        }
        val app = getApplication<Application>()
        viewModelScope.launch {
            val copied = withContext(Dispatchers.IO) {
                ensureQuickShareMount()
                val dir = quickShareDir()
                var count = 0
                for (uri in uris) {
                    val rawName = queryDisplayName(app, uri) ?: "shared-${System.currentTimeMillis()}-${count + 1}"
                    val safeName = Paths.safeFileName(rawName) ?: "shared-${System.currentTimeMillis()}-${count + 1}"
                    val target = uniqueFile(dir, safeName)
                    try {
                        app.contentResolver.openInputStream(uri)?.use { input ->
                            target.outputStream().use { out -> input.copyTo(out) }
                            count += 1
                        }
                    } catch (_: Exception) {
                        target.delete()
                    }
                }
                count
            }
            refreshQuickShareCount()
            if (copied > 0) {
                messageState.value = app.getString(R.string.quick_share_added, copied)
                if (screenState.value is ShelfScreen.Browser) {
                    refreshBrowser()
                }
            }
        }
    }

    fun clearQuickShareBasket() {
        val app = getApplication<Application>()
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                quickShareDir().listFiles()?.forEach { it.deleteRecursively() }
            }
            refreshQuickShareCount()
            messageState.value = app.getString(R.string.quick_share_cleared)
            if (screenState.value is ShelfScreen.Browser) {
                refreshBrowser()
            }
        }
    }

    fun renameEntry(row: BrowserRow.EntryRow, newName: String) {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val mountId = location.mountId ?: return
        val cleaned = Paths.safeFileName(newName) ?: run {
            messageState.value = getApplication<Application>().getString(R.string.rename_failed)
            return
        }
        if (cleaned == row.entry.name) {
            return
        }
        val from = if (location.relative.isEmpty()) row.entry.name else "${location.relative}/${row.entry.name}"
        val to = if (location.relative.isEmpty()) cleaned else "${location.relative}/$cleaned"
        val app = getApplication<Application>()
        viewModelScope.launch {
            val ok = try {
                withContext(Dispatchers.IO) {
                    AndroidFileStore(app) { prefs.currentMounts() }.move(mountId, from, to, overwrite = false)
                }
                true
            } catch (_: Exception) {
                false
            }
            messageState.value = app.getString(if (ok) R.string.rename_done else R.string.rename_failed)
            refreshBrowser()
        }
    }

    private fun queryDisplayName(app: Application, uri: Uri): String? {
        val raw = try {
            app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: Exception) {
            null
        } ?: uri.lastPathSegment?.substringAfterLast('/')
        val base = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (base.contains('.')) {
            return base
        }
        val mime = try {
            app.contentResolver.getType(uri)
        } catch (_: Exception) {
            null
        }
        val ext = mime?.let { android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(it) }
            ?.trim()?.takeIf { it.isNotEmpty() }
        return if (ext != null) "$base.$ext" else base
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) {
            return candidate
        }
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 2
        while (candidate.exists() && i < 1000) {
            candidate = File(dir, "$stem ($i)$ext")
            i += 1
        }
        return candidate
    }

    fun refreshBrowser() {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        browserState.value = BrowserLoad.Loading
        viewModelScope.launch {
            val rows = try {
                withContext(Dispatchers.IO) {
                    val store = AndroidFileStore(getApplication()) { prefs.currentMounts() }
                    if (location.mountId == null) {
                        store.mounts().map { BrowserRow.MountRow(it.id, it.displayName) }
                    } else {
                        store.list(location.mountId, location.relative).map { BrowserRow.EntryRow(it) }
                    }
                }
            } catch (error: Exception) {
                if (screenState.value == location) {
                    browserState.value = BrowserLoad.Failed(error.message ?: "無法讀取")
                }
                return@launch
            }
            if (screenState.value != location) {
                return@launch
            }
            cachedRows = rows
            cachedLocation = location
            publishArranged()
        }
    }

    private fun publishArranged() {
        val location = cachedLocation ?: return
        if (screenState.value != location) {
            return
        }
        val rows = arrangeRows(location, cachedRows, listingState.value)
        val allowed = rows.map { row ->
            when (row) {
                is BrowserRow.MountRow -> row.id
                is BrowserRow.EntryRow -> row.entry.name
            }
        }.toSet()
        selectionState.value = selectionState.value.intersect(allowed)
        val window = Listing.window(rows, pageState.value, listingState.value.pageSize)
        if (pageState.value != window.page) {
            pageState.value = window.page
        }
        browserState.value = BrowserLoad.Ready(
            rows = window.items,
            total = cachedRows.size,
            filtered = rows.size,
            page = window.page,
            pages = window.pages,
            pageSize = listingState.value.pageSize,
        )
    }

    private fun arrangeRows(
        location: ShelfScreen.Browser,
        rows: List<BrowserRow>,
        options: ListingOptions,
    ): List<BrowserRow> {
        if (location.mountId == null) {
            val mounts = rows.filterIsInstance<BrowserRow.MountRow>().filter { row ->
                options.query.isBlank() || row.name.contains(options.query, ignoreCase = true)
            }
            val sorted = mounts.sortedBy { it.name.lowercase() }
            return if (options.direction == SortDirection.DESC && options.sort == SortKey.NAME) {
                sorted.reversed()
            } else {
                sorted
            }
        }
        val entries = rows.filterIsInstance<BrowserRow.EntryRow>().map { it.entry }
        return Listing.arrange(entries, options).map { BrowserRow.EntryRow(it) }
    }

    private fun visibleNames(): Set<String> {
        val ready = browserState.value as? BrowserLoad.Ready ?: return emptySet()
        return ready.rows.map { row ->
            when (row) {
                is BrowserRow.MountRow -> row.id
                is BrowserRow.EntryRow -> row.entry.name
            }
        }.toSet()
    }

    private fun startDownload(names: List<String>) {
        val location = screenState.value as? ShelfScreen.Browser ?: return
        val mountId = location.mountId ?: return
        val app = getApplication<Application>()
        if (names.isEmpty()) {
            messageState.value = app.getString(R.string.download_none)
            return
        }
        if (!DownloadHub.begin(DownloadRequest(mountId, location.relative, names))) {
            messageState.value = app.getString(R.string.download_busy)
            return
        }
        try {
            val intent = Intent(getApplication(), DownloadService::class.java)
            ContextCompat.startForegroundService(getApplication(), intent)
        } catch (error: Exception) {
            DownloadHub.fail(app.getString(R.string.download_failed))
        }
    }

    private fun startZip(request: ZipRequest) {
        if (!ZipHub.begin(request)) {
            messageState.value = getApplication<Application>().getString(R.string.zip_busy)
            return
        }
        try {
            val intent = Intent(getApplication(), ZipService::class.java)
            ContextCompat.startForegroundService(getApplication(), intent)
        } catch (_: Exception) {
            ZipHub.fail(getApplication<Application>().getString(R.string.zip_failed))
        }
    }

    private fun folderLabel(location: ShelfScreen.Browser): String {
        if (location.relative.isNotEmpty()) {
            return location.relative.substringAfterLast('/')
        }
        val mountId = location.mountId ?: return "openshelf"
        return prefs.currentMounts().firstOrNull { it.id == mountId }?.displayName ?: mountId
    }

    private fun command(action: String) {
        val intent = Intent(getApplication(), ShareService::class.java).setAction(action)
        ContextCompat.startForegroundService(getApplication(), intent)
    }

    private fun mountReady(row: MpcPlanRow): Boolean {
        val location = row.location ?: return false
        val kind = row.kind ?: return false
        return mountLocation(row.name, location, kind)
    }

    private fun mountLocation(name: String, location: String, kind: StoredMountKind): Boolean {
        val root = MpcImportBridge.externalRoot()
        repeat(4) {
            val mount = StoredMount(IdGenerator.newMountId(), clipName(name), location, kind)
            if (prefs.addIfAbsent(mount) { existing -> MpcImport.samePlace(existing, location, root) }) {
                return true
            }
            val placeTaken = prefs.currentMounts().any { existing ->
                MpcImport.samePlace(existing.location, location, root)
            }
            if (placeTaken) {
                return false
            }
        }
        return false
    }

    private fun advancePick() {
        if (pickQueue.isEmpty()) {
            pickState.value = null
            reportImport()
            return
        }
        val next = pickQueue.removeAt(0)
        val ancestor = MpcImportBridge.existingAncestor(next.pickerRelative)
        val initialUri = if (ancestor != null || !next.pickerRelative.isNullOrBlank()) {
            null
        } else {
            next.pickerUri
        }
        pickToken += 1
        pickState.value = MpcPick(
            token = pickToken,
            name = clipName(next.name),
            relative = ancestor,
            initialUri = initialUri,
            launched = false,
        )
    }

    private fun reportImport() {
        val app = getApplication<Application>()
        messageState.value = if (importSkipped == 0) {
            app.getString(R.string.import_mpc_added, importAdded)
        } else {
            app.getString(R.string.import_mpc_result, importAdded, importSkipped)
        }
    }

    private fun persistTree(uri: Uri, result: Intent?): Boolean {
        val context = getApplication<Application>()
        val flags = result?.flags ?: 0
        val requested = flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        val granted = if (requested != 0) {
            requested
        } else {
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        }
        return try {
            context.contentResolver.takePersistableUriPermission(uri, granted)
            true
        } catch (error: SecurityException) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                true
            } catch (ignored: SecurityException) {
                false
            }
        }
    }

    private fun clipName(name: String): String {
        val cleaned = name.replace('\n', ' ').replace('\r', ' ').trim().take(80)
        return cleaned.ifBlank { "profile" }
    }

    private fun treeName(uri: Uri): String {
        val documentId = try {
            DocumentsContract.getTreeDocumentId(uri)
        } catch (error: IllegalArgumentException) {
            return "資料夾"
        }
        val path = documentId.substringAfter(':', documentId)
        return path.substringAfterLast('/').ifBlank { path }.ifBlank { "資料夾" }.take(80)
    }

    fun loginLink(url: String): String {
        val secret = prefs.currentPassword()
        if (secret.isEmpty()) {
            return url
        }
        val scheme = if (url.startsWith("https://")) "https://" else "http://"
        val rest = url.removePrefix(scheme)
        val user = Uri.encode(prefs.currentUsername())
        return scheme + user + ":" + Uri.encode(secret) + "@" + rest
    }
}
