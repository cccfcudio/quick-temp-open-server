package app.openshelf

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.openshelf.share.BrowserRow
import app.openshelf.share.DownloadPhase
import app.openshelf.share.SafIntents
import app.openshelf.share.ShelfScreen
import app.openshelf.share.ShelfViewModel
import app.openshelf.share.UpdateStatus
import app.openshelf.share.ZipPhase
import app.openshelf.ui.AboutScreen
import app.openshelf.ui.BrowserScreen
import app.openshelf.ui.HomeScreen
import app.openshelf.ui.MpcImportDialog
import app.openshelf.ui.OpenShelfTheme
import app.openshelf.ui.SettingsScreen
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val pendingShareIntent = MutableStateFlow<Intent?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null && isShareIntent(intent)) {
            pendingShareIntent.value = intent
        }
        setContent {
            OpenShelfTheme {
                val vm: ShelfViewModel = viewModel()
                val screen by vm.screen.collectAsStateWithLifecycle()
                val mounts by vm.mounts.collectAsStateWithLifecycle()
                val username by vm.username.collectAsStateWithLifecycle()
                val password by vm.password.collectAsStateWithLifecycle()
                val port by vm.port.collectAsStateWithLifecycle()
                val readOnly by vm.readOnly.collectAsStateWithLifecycle()
                val autoStopMinutes by vm.autoStopMinutes.collectAsStateWithLifecycle()
                val tunnelMode by vm.tunnelMode.collectAsStateWithLifecycle()
                val tunnelToken by vm.tunnelToken.collectAsStateWithLifecycle()
                val tunnelCustomUrl by vm.tunnelCustomUrl.collectAsStateWithLifecycle()
                val share by vm.share.collectAsStateWithLifecycle()
                val notes by vm.notes.collectAsStateWithLifecycle()
                val activity by vm.activity.collectAsStateWithLifecycle()
                val quickShareCount by vm.quickShareCount.collectAsStateWithLifecycle()
                val browser by vm.browser.collectAsStateWithLifecycle()
                val listing by vm.listing.collectAsStateWithLifecycle()
                val selecting by vm.selecting.collectAsStateWithLifecycle()
                val selection by vm.selection.collectAsStateWithLifecycle()
                val message by vm.message.collectAsStateWithLifecycle()
                val zip by vm.zip.collectAsStateWithLifecycle()
                val download by vm.download.collectAsStateWithLifecycle()
                val updateStatus by vm.updateStatus.collectAsStateWithLifecycle()
                val incomingShare by pendingShareIntent.collectAsStateWithLifecycle()
                val snackbar = remember { SnackbarHostState() }
                val scope = rememberCoroutineScope()
                var showKeepAlive by remember { mutableStateOf(false) }
                var batteryExempt by remember { mutableStateOf(isBatteryExempt()) }
                var dismissedUpdateTag by remember { mutableStateOf<String?>(null) }
                val uriHandler = LocalUriHandler.current
                val availableUpdate = updateStatus as? UpdateStatus.Available
                val showUpdatePrompt =
                    availableUpdate != null &&
                        availableUpdate.latestTag != dismissedUpdateTag &&
                        !showKeepAlive
                val notifications = rememberLauncherForActivityResult(
                    ActivityResultContracts.RequestPermission(),
                ) {
                    showKeepAlive = true
                }
                val batterySettings = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) {
                    batteryExempt = isBatteryExempt()
                }
                val mpcImport by vm.mpcImport.collectAsStateWithLifecycle()
                val mpcPick by vm.mpcPick.collectAsStateWithLifecycle()
                val picker = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    val uri = result.data?.data ?: return@rememberLauncherForActivityResult
                    vm.addTree(uri, result.data)
                }
                val quickSharePicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenMultipleDocuments(),
                ) { uris ->
                    if (uris.isNotEmpty()) {
                        vm.importSharedUris(uris)
                    }
                }
                val jsonPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) {
                        vm.importMpc(uri)
                    }
                }
                val importPicker = rememberLauncherForActivityResult(
                    ActivityResultContracts.StartActivityForResult(),
                ) { result ->
                    vm.finishMpcPick(result.data?.data, result.data)
                }
                LaunchedEffect(incomingShare) {
                    val shareIntent = incomingShare ?: return@LaunchedEffect
                    pendingShareIntent.value = null
                    handleShareIntent(shareIntent, vm)
                }
                LaunchedEffect(mpcPick?.token) {
                    val pick = mpcPick ?: return@LaunchedEffect
                    if (pick.launched) {
                        return@LaunchedEffect
                    }
                    vm.markMpcPickLaunched()
                    val initial = pick.initialUri?.let { raw ->
                        runCatching { Uri.parse(raw) }.getOrNull()
                    }
                    try {
                        importPicker.launch(SafIntents.openTree(pick.relative, initial))
                    } catch (error: Exception) {
                        vm.finishMpcPick(null, null)
                    }
                }
                LaunchedEffect(Unit) {
                    batteryExempt = isBatteryExempt()
                }
                LaunchedEffect(message) {
                    val text = message ?: return@LaunchedEffect
                    snackbar.showSnackbar(text)
                    vm.consumeMessage()
                }
                LaunchedEffect(zip) {
                    when (val phase = zip) {
                        is ZipPhase.Done -> {
                            snackbar.showSnackbar(getString(R.string.zip_saved, phase.label))
                            vm.consumeZip()
                        }
                        is ZipPhase.Failed -> {
                            snackbar.showSnackbar(phase.message)
                            vm.consumeZip()
                        }
                        ZipPhase.Idle, is ZipPhase.Running -> Unit
                    }
                }
                LaunchedEffect(download) {
                    when (val phase = download) {
                        is DownloadPhase.Done -> {
                            snackbar.showSnackbar(phase.message)
                            vm.consumeDownload()
                        }
                        is DownloadPhase.Failed -> {
                            snackbar.showSnackbar(phase.message)
                            vm.consumeDownload()
                        }
                        DownloadPhase.Idle, is DownloadPhase.Running -> Unit
                    }
                }
                BackHandler(enabled = screen != ShelfScreen.Home || mpcImport != null) {
                    if (mpcImport != null) {
                        vm.dismissMpcImport()
                    } else {
                        vm.goBack()
                    }
                }
                fun copy(text: String, sensitive: Boolean = false) {
                    val clipboard = getSystemService(ClipboardManager::class.java)
                    val clip = ClipData.newPlainText("Quick Temp Open Server", text)
                    if (sensitive && Build.VERSION.SDK_INT >= 33) {
                        clip.description.extras = PersistableBundle().apply {
                            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
                        }
                    }
                    clipboard.setPrimaryClip(clip)
                    scope.launch { snackbar.showSnackbar(getString(R.string.copied)) }
                }
                fun beginStartShare() {
                    val need = Build.VERSION.SDK_INT >= 33 &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    if (need) {
                        notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        showKeepAlive = true
                    }
                }
                fun proceedStartShare() {
                    showKeepAlive = false
                    batteryExempt = isBatteryExempt()
                    vm.startSharing()
                }
                fun openBatterySettings() {
                    try {
                        val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(
                            Uri.parse("package:$packageName"),
                        )
                        batterySettings.launch(intent)
                    } catch (_: Exception) {
                        try {
                            batterySettings.launch(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                        } catch (_: Exception) {
                            Toast.makeText(this, getString(R.string.battery_unavailable), Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                val importing = mpcImport
                if (importing != null) {
                    MpcImportDialog(
                        rows = importing,
                        onDismiss = vm::dismissMpcImport,
                        onConfirm = vm::confirmMpcImport,
                    )
                }
                if (showKeepAlive) {
                    AlertDialog(
                        onDismissRequest = { showKeepAlive = false },
                        title = { Text(getString(R.string.keepalive_title)) },
                        text = {
                            Text(
                                buildString {
                                    append(getString(R.string.keepalive_body))
                                    if (!batteryExempt) {
                                        append("\n\n")
                                        append(getString(R.string.keepalive_need_battery))
                                    }
                                },
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    if (!isBatteryExempt()) {
                                        openBatterySettings()
                                    } else {
                                        proceedStartShare()
                                    }
                                },
                            ) {
                                Text(
                                    if (batteryExempt) {
                                        getString(R.string.keepalive_continue)
                                    } else {
                                        getString(R.string.keepalive_open_battery)
                                    },
                                )
                            }
                        },
                        dismissButton = {
                            if (batteryExempt) {
                                TextButton(onClick = { showKeepAlive = false }) {
                                    Text(getString(R.string.cancel))
                                }
                            } else {
                                TextButton(onClick = { proceedStartShare() }) {
                                    Text(getString(R.string.keepalive_continue))
                                }
                            }
                        },
                    )
                }
                if (showUpdatePrompt) {
                    val update = availableUpdate!!
                    AlertDialog(
                        onDismissRequest = { dismissedUpdateTag = update.latestTag },
                        title = { Text(getString(R.string.update_prompt_title)) },
                        text = {
                            Text(
                                getString(
                                    R.string.update_prompt_body,
                                    update.latestTag,
                                    BuildConfig.VERSION_NAME,
                                ),
                            )
                        },
                        confirmButton = {
                            TextButton(
                                onClick = {
                                    uriHandler.openUri(update.releaseUrl)
                                    dismissedUpdateTag = update.latestTag
                                },
                            ) {
                                Text(getString(R.string.update_open_release))
                            }
                        },
                        dismissButton = {
                            TextButton(onClick = { dismissedUpdateTag = update.latestTag }) {
                                Text(getString(R.string.update_prompt_later))
                            }
                        },
                    )
                }
                Scaffold(
                    snackbarHost = { SnackbarHost(snackbar) },
                    bottomBar = {
                        if (screen != ShelfScreen.About) {
                            NavigationBar {
                                NavigationBarItem(
                                    selected = screen == ShelfScreen.Home,
                                    onClick = vm::openHome,
                                    icon = { Text("⚡") },
                                    label = { Text(getString(R.string.tab_control)) },
                                )
                                NavigationBarItem(
                                    selected = screen is ShelfScreen.Browser,
                                    onClick = vm::openBrowser,
                                    icon = { Text("📁") },
                                    label = { Text(getString(R.string.tab_files)) },
                                )
                                NavigationBarItem(
                                    selected = screen == ShelfScreen.Settings,
                                    onClick = vm::openSettings,
                                    icon = { Text("⚙") },
                                    label = { Text(getString(R.string.tab_settings)) },
                                )
                            }
                        }
                    },
                ) { padding ->
                    Box(
                        modifier = Modifier.fillMaxSize().padding(padding),
                        contentAlignment = Alignment.TopCenter,
                    ) {
                        Box(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
                            when (val current = screen) {
                                ShelfScreen.Home -> HomeScreen(
                                    mounts = mounts,
                                    username = username,
                                    password = password,
                                    port = port,
                                    readOnly = readOnly,
                                    tunnelMode = tunnelMode,
                                    tunnelToken = tunnelToken,
                                    tunnelCustomUrl = tunnelCustomUrl,
                                    share = share,
                                    zip = zip,
                                    download = download,
                                    quickShareCount = quickShareCount,
                                    notes = notes,
                                    onTunnelMode = vm::setTunnelMode,
                                    onTunnelToken = vm::setTunnelToken,
                                    onTunnelCustomUrl = vm::setTunnelCustomUrl,
                                    onPickQuickShare = { quickSharePicker.launch(arrayOf("*/*")) },
                                    onOpenQuickShare = vm::openQuickShareBasket,
                                    onClearQuickShare = vm::clearQuickShareBasket,
                                    onAddNote = vm::addNote,
                                    onDeleteNote = vm::deleteNote,
                                    onClearNotes = vm::clearNotes,
                                    onPick = { relative -> picker.launch(SafIntents.openTree(relative)) },
                                    onImportMpc = {
                                        jsonPicker.launch(
                                            arrayOf(
                                                "application/json",
                                                "text/json",
                                                "text/plain",
                                                "application/octet-stream",
                                            ),
                                        )
                                    },
                                    onAppShare = vm::mountAppShare,
                                    onRemove = vm::remove,
                                    onZipMount = { vm.zipMount(it.id) },
                                    onStart = { beginStartShare() },
                                    onStop = vm::stopSharing,
                                    onStartTunnel = vm::startTunnel,
                                    onRetryTunnelNow = vm::retryTunnelNow,
                                    onStopTunnel = vm::stopTunnel,
                                    onRefreshLan = vm::refreshLan,
                                    onCopy = { text, sensitive -> copy(text, sensitive) },
                                    loginLink = vm::loginLink,
                                )
                                ShelfScreen.Settings -> SettingsScreen(
                                    username = username,
                                    password = password,
                                    port = port,
                                    readOnly = readOnly,
                                    autoStopMinutes = autoStopMinutes,
                                    share = share,
                                    activity = activity,
                                    batteryExempt = batteryExempt,
                                    updateStatus = updateStatus,
                                    onUsername = vm::setUsername,
                                    onPassword = vm::setPassword,
                                    onGeneratePassword = vm::generatePassword,
                                    onRevokeSessions = vm::revokeAllSessions,
                                    onPort = vm::setPort,
                                    onReadOnly = vm::setReadOnly,
                                    onAutoStopMinutes = vm::setAutoStopMinutes,
                                    onClearActivity = vm::clearActivity,
                                    onBattery = { openBatterySettings() },
                                    onCopy = { text, sensitive -> copy(text, sensitive) },
                                    onCheckUpdates = vm::checkForUpdates,
                                    onAbout = vm::openAbout,
                                )
                                ShelfScreen.About -> AboutScreen(
                                    onBack = vm::goBack,
                                    updateStatus = updateStatus,
                                    onCheckUpdates = vm::checkForUpdates,
                                )
                                is ShelfScreen.Browser -> {
                                    val title = when {
                                        current.mountId == null -> getString(R.string.browse)
                                        current.relative.isEmpty() -> mounts.firstOrNull { it.id == current.mountId }?.displayName
                                            ?: current.mountId
                                        else -> current.relative.substringAfterLast('/')
                                    }
                                    BrowserScreen(
                                        title = title,
                                        load = browser,
                                        options = listing,
                                        selecting = selecting,
                                        selection = selection,
                                        fileTools = current.mountId != null,
                                        zip = zip,
                                        download = download,
                                        mountId = current.mountId,
                                        folder = current.relative,
                                        onBack = vm::goBack,
                                        onRefresh = vm::refreshBrowser,
                                        onToggleSelecting = vm::toggleSelectingMode,
                                        onOpen = { row ->
                                            when (row) {
                                                is BrowserRow.MountRow -> vm.openMount(row.id)
                                                is BrowserRow.EntryRow -> if (row.entry.directory) {
                                                    vm.openDirectory(row.entry.name)
                                                }
                                            }
                                        },
                                        onOptions = vm::setListing,
                                        onPage = vm::setPage,
                                        onStartSelect = vm::startSelect,
                                        onToggleSelect = vm::toggleSelect,
                                        onSelectAll = vm::selectAll,
                                        onClearSelection = vm::clearSelection,
                                        onDelete = vm::deleteSelected,
                                        onCopyPaths = { copy(vm.selectedPathText(), false) },
                                        onSharePaths = vm::shareSelectedPaths,
                                        onZipSelected = vm::zipSelected,
                                        onZipFolder = vm::zipCurrentFolder,
                                        onZipFolderRow = { row ->
                                            when (row) {
                                                is BrowserRow.MountRow -> vm.zipMount(row.id)
                                                is BrowserRow.EntryRow -> vm.zipSubfolder(row.entry.name)
                                            }
                                        },
                                        onDownload = vm::downloadFile,
                                        onDownloadSelected = vm::downloadSelected,
                                        onRename = vm::renameEntry,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (isShareIntent(intent)) {
            pendingShareIntent.value = intent
        }
    }

    private fun isShareIntent(intent: Intent?): Boolean {
        val action = intent?.action ?: return false
        return action == Intent.ACTION_SEND || action == Intent.ACTION_SEND_MULTIPLE
    }

    private fun handleShareIntent(intent: Intent, vm: ShelfViewModel) {
        val uris = ArrayList<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val stream = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM)
                }
                if (stream != null) {
                    uris.add(stream)
                } else {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim()
                    if (!sharedText.isNullOrEmpty()) {
                        vm.addNote(sharedText)
                        vm.openHome()
                    }
                }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val list = if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)
                }
                if (list != null) {
                    uris.addAll(list)
                }
            }
        }
        if (uris.isNotEmpty()) {
            vm.importSharedUris(uris)
            vm.openHome()
        }
    }

    private fun isBatteryExempt(): Boolean {
        val power = getSystemService(PowerManager::class.java) ?: return true
        return power.isIgnoringBatteryOptimizations(packageName)
    }
}
