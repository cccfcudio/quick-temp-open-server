package app.openshelf.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.openshelf.R
import app.openshelf.core.http.ActivityEvent
import app.openshelf.core.http.NoteItem
import app.openshelf.core.model.ShareDefaults
import app.openshelf.core.model.StoredMount
import app.openshelf.core.model.StoredMountKind
import app.openshelf.core.model.TunnelMode
import app.openshelf.core.text.TextFormat
import app.openshelf.share.DownloadPhase
import app.openshelf.share.GitHubProject
import app.openshelf.share.ServerPhase
import app.openshelf.share.ShareUiState
import app.openshelf.share.TunnelPhase
import app.openshelf.share.UpdateStatus
import app.openshelf.share.ZipPhase

@Composable
fun HomeScreen(
    mounts: List<StoredMount>,
    username: String,
    password: String,
    port: Int,
    readOnly: Boolean,
    tunnelMode: TunnelMode,
    tunnelToken: String,
    tunnelCustomUrl: String,
    share: ShareUiState,
    zip: ZipPhase,
    download: DownloadPhase,
    quickShareCount: Int,
    notes: List<NoteItem>,
    onTunnelMode: (TunnelMode) -> Unit,
    onTunnelToken: (String) -> Unit,
    onTunnelCustomUrl: (String) -> Unit,
    onPickQuickShare: () -> Unit,
    onOpenQuickShare: () -> Unit,
    onClearQuickShare: () -> Unit,
    onAddNote: (String) -> Unit,
    onDeleteNote: (String) -> Unit,
    onClearNotes: () -> Unit,
    onPick: (String?) -> Unit,
    onImportMpc: () -> Unit,
    onAppShare: () -> Unit,
    onRemove: (StoredMount) -> Unit,
    onZipMount: (StoredMount) -> Unit,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onStartTunnel: () -> Unit,
    onRetryTunnelNow: () -> Unit,
    onStopTunnel: () -> Unit,
    onRefreshLan: () -> Unit,
    onCopy: (String, Boolean) -> Unit,
    loginLink: (String) -> String,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            if (readOnly) {
                Text(
                    stringResource(R.string.read_only_title),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
        TransferProgressBanners(zip = zip, download = download)
        TunnelCard(
            share = share,
            port = port,
            password = password,
            tunnelMode = tunnelMode,
            tunnelToken = tunnelToken,
            tunnelCustomUrl = tunnelCustomUrl,
            onTunnelMode = onTunnelMode,
            onTunnelToken = onTunnelToken,
            onTunnelCustomUrl = onTunnelCustomUrl,
            onStart = onStartTunnel,
            onRetryNow = onRetryTunnelNow,
            onStop = onStopTunnel,
            onCopy = onCopy,
            loginLink = loginLink,
        )
        ShareCard(
            share = share,
            onStart = onStart,
            onStop = onStop,
            onRefreshLan = onRefreshLan,
            onCopy = onCopy,
            username = username,
            password = password,
            loginLink = loginLink,
        )
        QuickShareCard(
            count = quickShareCount,
            onPick = onPickQuickShare,
            onOpen = onOpenQuickShare,
            onClear = onClearQuickShare,
        )
        NotesCard(
            notes = notes,
            onAdd = onAddNote,
            onCopy = { onCopy(it, false) },
            onDelete = onDeleteNote,
            onClear = onClearNotes,
        )
        MountCard(mounts, onPick, onImportMpc, onAppShare, onRemove, onZipMount)
    }
}

@Composable
fun SettingsScreen(
    username: String,
    password: String,
    port: Int,
    readOnly: Boolean,
    autoStopMinutes: Int,
    share: ShareUiState,
    activity: List<ActivityEvent>,
    batteryExempt: Boolean,
    updateStatus: UpdateStatus,
    onUsername: (String) -> Unit,
    onPassword: (String) -> Unit,
    onGeneratePassword: () -> Unit,
    onRevokeSessions: () -> Unit,
    onPort: (String) -> Unit,
    onReadOnly: (Boolean) -> Unit,
    onAutoStopMinutes: (Int) -> Unit,
    onClearActivity: () -> Unit,
    onBattery: () -> Unit,
    onCopy: (String, Boolean) -> Unit,
    onCheckUpdates: () -> Unit,
    onAbout: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(stringResource(R.string.tab_settings), style = MaterialTheme.typography.headlineSmall)
        AuthCard(
            username = username,
            password = password,
            onUsername = onUsername,
            onPassword = onPassword,
            onGenerate = onGeneratePassword,
            onCopy = onCopy,
            onRevokeSessions = onRevokeSessions,
        )
        SecurityAndServerCard(
            port = port,
            runningPort = share.port,
            running = share.phase == ServerPhase.RUNNING,
            readOnly = readOnly,
            autoStopMinutes = autoStopMinutes,
            onPort = onPort,
            onReadOnly = onReadOnly,
            onAutoStopMinutes = onAutoStopMinutes,
        )
        ActivityCard(
            events = activity,
            onClear = onClearActivity,
        )
        KeepAliveCard(
            running = share.phase == ServerPhase.RUNNING,
            batteryExempt = batteryExempt,
            onBattery = onBattery,
        )
        UpdateCard(updateStatus, onCheckUpdates)
        TextButton(onClick = onAbout) { Text(stringResource(R.string.about)) }
    }
}

@Composable
private fun QuickShareCard(
    count: Int,
    onPick: () -> Unit,
    onOpen: () -> Unit,
    onClear: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.quick_share_title), style = MaterialTheme.typography.titleMedium)
            Text(
                if (count > 0) {
                    stringResource(R.string.quick_share_count, count)
                } else {
                    stringResource(R.string.quick_share_empty)
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
            )
            Button(onClick = onPick, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.quick_share_add))
            }
            if (count > 0) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onOpen, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.quick_share_open))
                    }
                    OutlinedButton(onClick = onClear, modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.quick_share_clear))
                    }
                }
            }
        }
    }
}

@Composable
private fun NotesCard(
    notes: List<NoteItem>,
    onAdd: (String) -> Unit,
    onCopy: (String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: () -> Unit,
) {
    var draft by remember { mutableStateOf("") }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.notes_title), style = MaterialTheme.typography.titleMedium)
                if (notes.isNotEmpty()) {
                    TextButton(onClick = onClear) { Text(stringResource(R.string.notes_clear)) }
                }
            }
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(stringResource(R.string.notes_placeholder)) },
                maxLines = 4,
            )
            Button(
                onClick = {
                    val trimmed = draft.trim()
                    if (trimmed.isNotEmpty()) {
                        onAdd(trimmed)
                        draft = ""
                    }
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(stringResource(R.string.notes_send))
            }
            if (notes.isEmpty()) {
                Text(
                    stringResource(R.string.notes_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
            } else {
                for (note in notes.take(8)) {
                    HorizontalDivider()
                    Text(note.text, style = MaterialTheme.typography.bodyMedium)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            "${note.from} · ${TextFormat.clock(note.createdEpochMs)}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                        )
                        Row {
                            TextButton(onClick = { onCopy(note.text) }) {
                                Text(stringResource(R.string.copy))
                            }
                            TextButton(onClick = { onDelete(note.id) }) {
                                Text(stringResource(R.string.delete_selected))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SecurityAndServerCard(
    port: Int,
    runningPort: Int,
    running: Boolean,
    readOnly: Boolean,
    autoStopMinutes: Int,
    onPort: (String) -> Unit,
    onReadOnly: (Boolean) -> Unit,
    onAutoStopMinutes: (Int) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(stringResource(R.string.read_only_title), style = MaterialTheme.typography.titleMedium)
                    Text(
                        stringResource(R.string.read_only_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    )
                }
                Switch(checked = readOnly, onCheckedChange = onReadOnly)
            }
            HorizontalDivider()
            Text(stringResource(R.string.auto_stop_title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.auto_stop_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                for (mins in ShareDefaults.AUTO_STOP_OPTIONS) {
                    val label = if (mins == 0) {
                        stringResource(R.string.auto_stop_off)
                    } else {
                        stringResource(R.string.auto_stop_minutes, mins)
                    }
                    FilterChip(
                        selected = autoStopMinutes == mins,
                        onClick = { onAutoStopMinutes(mins) },
                        label = { Text(label) },
                    )
                }
            }
            HorizontalDivider()
            OutlinedTextField(
                value = port.toString(),
                onValueChange = onPort,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.port)) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                supportingText = {
                    if (running && port != runningPort) {
                        Text(stringResource(R.string.port_applied_next_start))
                    }
                },
            )
        }
    }
}

@Composable
private fun ActivityCard(
    events: List<ActivityEvent>,
    onClear: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(stringResource(R.string.activity_title), style = MaterialTheme.typography.titleMedium)
                if (events.isNotEmpty()) {
                    TextButton(onClick = onClear) { Text(stringResource(R.string.activity_clear)) }
                }
            }
            if (events.isEmpty()) {
                Text(
                    stringResource(R.string.activity_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
                )
            } else {
                for (ev in events.take(20)) {
                    val line = buildString {
                        append(TextFormat.clock(ev.epochMs))
                        append(" · ").append(ev.clientIp)
                        append(" · ").append(ev.method).append(' ').append(ev.path)
                        append(" [").append(ev.status).append(']')
                        if (ev.note.isNotEmpty()) {
                            append(" ").append(ev.note)
                        }
                    }
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = if (ev.status >= 400) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun KeepAliveCard(
    running: Boolean,
    batteryExempt: Boolean,
    onBattery: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.keepalive_title), style = MaterialTheme.typography.titleMedium)
            if (running) {
                Text(
                    stringResource(R.string.keepalive_running_banner),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                Text(
                    stringResource(R.string.battery_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                )
            }
            Text(
                if (batteryExempt) {
                    stringResource(R.string.battery_exempt_ok)
                } else {
                    stringResource(R.string.battery_exempt_needed)
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (batteryExempt) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
            )
            Button(onClick = onBattery, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.allow_background))
            }
        }
    }
}

@Composable
private fun UpdateCard(status: UpdateStatus, onCheckUpdates: () -> Unit) {
    val uriHandler = LocalUriHandler.current
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.github_repo), style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = { uriHandler.openUri(GitHubProject.PAGE_URL) }) {
                Text(stringResource(R.string.github_url_label))
            }
            when (status) {
                UpdateStatus.Checking -> Text(stringResource(R.string.update_checking))
                UpdateStatus.UpToDate -> Text(
                    stringResource(R.string.update_up_to_date, app.openshelf.BuildConfig.VERSION_NAME),
                )
                is UpdateStatus.Available -> {
                    Text(
                        stringResource(
                            R.string.update_available,
                            status.latestTag,
                            app.openshelf.BuildConfig.VERSION_NAME,
                        ),
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Button(onClick = { uriHandler.openUri(status.releaseUrl) }, modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.update_open_release))
                    }
                }
                is UpdateStatus.Failed -> Text(
                    stringResource(R.string.update_check_failed) + ": " + status.message,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            TextButton(onClick = onCheckUpdates) { Text(stringResource(R.string.check_updates)) }
        }
    }
}

@Composable
private fun MountCard(
    mounts: List<StoredMount>,
    onPick: (String?) -> Unit,
    onImportMpc: () -> Unit,
    onAppShare: () -> Unit,
    onRemove: (StoredMount) -> Unit,
    onZipMount: (StoredMount) -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.section_mounts), style = MaterialTheme.typography.titleMedium)
            if (mounts.isEmpty()) {
                Text(stringResource(R.string.empty_mounts))
            }
            for (mount in mounts) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(mount.displayName, style = MaterialTheme.typography.bodyLarge)
                        Text(
                            when (mount.kind) {
                                StoredMountKind.SAF_TREE -> stringResource(R.string.kind_saf)
                                StoredMountKind.APP_DIRECTORY -> stringResource(R.string.kind_app)
                            },
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    TextButton(onClick = { onZipMount(mount) }) { Text(stringResource(R.string.zip_short)) }
                    TextButton(onClick = { onRemove(mount) }) { Text(stringResource(R.string.unmount)) }
                }
            }
            Button(onClick = { onPick(null) }, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.pick_folder))
            }
            OutlinedButton(onClick = onImportMpc, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.import_mpc))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onPick("DCIM") }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shortcut_dcim))
                }
                OutlinedButton(onClick = { onPick("Pictures") }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shortcut_pictures))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { onPick("Download") }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shortcut_downloads))
                }
                OutlinedButton(onClick = onAppShare, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.shortcut_app_share))
                }
            }
            Text(
                stringResource(R.string.shortcut_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f),
            )
        }
    }
}

@Composable
private fun ShareCard(
    share: ShareUiState,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onRefreshLan: () -> Unit,
    onCopy: (String, Boolean) -> Unit,
    username: String,
    password: String,
    loginLink: (String) -> String,
) {
    var showLanQr by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.section_share), style = MaterialTheme.typography.titleMedium)
            val running = share.phase == ServerPhase.RUNNING
            Text(
                if (running) {
                    stringResource(R.string.server_running_at, share.port)
                } else {
                    stringResource(R.string.server_stopped)
                },
            )
            if (share.error != null) {
                Text(share.error, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = if (running) onStop else onStart,
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Text(if (running) stringResource(R.string.stop_share) else stringResource(R.string.start_share))
            }
            if (running) {
                if (share.lanHosts.isEmpty()) {
                    Text(stringResource(R.string.no_lan))
                }
                for (host in share.lanHosts) {
                    val url = "http://$host:${share.port}/"
                    CopyLine(stringResource(R.string.lan_address), url) { onCopy(it, false) }
                    CopyLine(stringResource(R.string.webdav_address), "http://$host:${share.port}/dav/") { onCopy(it, false) }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { showLanQr = !showLanQr }) {
                            Text(if (showLanQr) stringResource(R.string.hide_qr) else stringResource(R.string.show_qr))
                        }
                        if (password.isNotEmpty()) {
                            TextButton(onClick = { onCopy(loginLink(url), true) }) {
                                Text(stringResource(R.string.copy_with_password))
                            }
                        }
                    }
                    if (showLanQr) {
                        val bitmap = remember(url) { qrBitmap(url) }
                        Image(
                            bitmap = bitmap,
                            contentDescription = stringResource(R.string.lan_qr_description),
                            modifier = Modifier.size(160.dp).align(Alignment.CenterHorizontally),
                            contentScale = ContentScale.Fit,
                        )
                    }
                }
                TextButton(onClick = onRefreshLan) { Text(stringResource(R.string.refresh_lan)) }
                Text(
                    stringResource(R.string.username_hint, username),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun AuthCard(
    username: String,
    password: String,
    onUsername: (String) -> Unit,
    onPassword: (String) -> Unit,
    onGenerate: () -> Unit,
    onCopy: (String, Boolean) -> Unit,
    onRevokeSessions: () -> Unit,
) {
    var visible by remember { mutableStateOf(false) }
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.auth_section), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(R.string.username_hint, ShareDefaults.USERNAME),
                style = MaterialTheme.typography.bodySmall,
            )
            OutlinedTextField(
                value = username,
                onValueChange = onUsername,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.username)) },
                singleLine = true,
            )
            Text(stringResource(R.string.password_hint), style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(
                value = password,
                onValueChange = onPassword,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.password)) },
                singleLine = true,
                visualTransformation = if (visible) {
                    VisualTransformation.None
                } else {
                    PasswordVisualTransformation()
                },
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onGenerate, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.generate_password))
                }
                OutlinedButton(
                    onClick = { if (password.isNotEmpty()) onCopy(password, true) },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(stringResource(R.string.copy))
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { visible = !visible }) {
                    Text(if (visible) stringResource(R.string.hide_password) else stringResource(R.string.show_password))
                }
                TextButton(onClick = onRevokeSessions) {
                    Text(stringResource(R.string.revoke_sessions))
                }
            }
        }
    }
}

@Composable
private fun TunnelCard(
    share: ShareUiState,
    port: Int,
    password: String,
    tunnelMode: TunnelMode,
    tunnelToken: String,
    tunnelCustomUrl: String,
    onTunnelMode: (TunnelMode) -> Unit,
    onTunnelToken: (String) -> Unit,
    onTunnelCustomUrl: (String) -> Unit,
    onStart: () -> Unit,
    onRetryNow: () -> Unit,
    onStop: () -> Unit,
    onCopy: (String, Boolean) -> Unit,
    loginLink: (String) -> String,
) {
    var showToken by remember { mutableStateOf(false) }
    val busy = share.tunnelPhase is TunnelPhase.Starting ||
        share.tunnelPhase is TunnelPhase.Confirming ||
        share.tunnelPhase is TunnelPhase.Up ||
        share.tunnelPhase is TunnelPhase.Unreachable
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.section_tunnel), style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = tunnelMode == TunnelMode.QUICK,
                    onClick = { if (!busy) onTunnelMode(TunnelMode.QUICK) },
                    label = { Text(stringResource(R.string.tunnel_mode_quick)) },
                )
                FilterChip(
                    selected = tunnelMode == TunnelMode.NAMED,
                    onClick = { if (!busy) onTunnelMode(TunnelMode.NAMED) },
                    label = { Text(stringResource(R.string.tunnel_mode_named)) },
                )
            }
            if (tunnelMode == TunnelMode.NAMED) {
                Text(
                    stringResource(R.string.tunnel_token_hint, port),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.78f),
                )
                OutlinedTextField(
                    value = tunnelToken,
                    onValueChange = onTunnelToken,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    label = { Text(stringResource(R.string.tunnel_token_label)) },
                    singleLine = true,
                    visualTransformation = if (showToken) {
                        VisualTransformation.None
                    } else {
                        PasswordVisualTransformation()
                    },
                )
                OutlinedTextField(
                    value = tunnelCustomUrl,
                    onValueChange = onTunnelCustomUrl,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                    label = { Text(stringResource(R.string.tunnel_custom_url_label)) },
                    placeholder = { Text(stringResource(R.string.tunnel_custom_url_placeholder)) },
                    singleLine = true,
                )
                TextButton(onClick = { showToken = !showToken }) {
                    Text(if (showToken) stringResource(R.string.hide_password) else stringResource(R.string.show_password))
                }
            } else {
                Text(stringResource(R.string.tunnel_body), style = MaterialTheme.typography.bodySmall)
                Text(
                    stringResource(R.string.quick_tunnel_warning),
                    color = MaterialTheme.colorScheme.secondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            when (val phase = share.tunnelPhase) {
                TunnelPhase.Idle -> Text(stringResource(R.string.tunnel_idle))
                TunnelPhase.Starting -> {
                    Text(stringResource(R.string.tunnel_starting))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                TunnelPhase.Confirming -> {
                    Text(stringResource(R.string.tunnel_confirming))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                TunnelPhase.Up -> Text(stringResource(R.string.tunnel_up), color = MaterialTheme.colorScheme.primary)
                is TunnelPhase.Unreachable -> {
                    Text(
                        stringResource(R.string.tunnel_unreachable),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        stringResource(R.string.tunnel_unreachable_detail, phase.message),
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                TunnelPhase.BinaryMissing -> Text(
                    stringResource(R.string.tunnel_missing_binary),
                    color = MaterialTheme.colorScheme.error,
                )
                is TunnelPhase.Failed -> Text(phase.message, color = MaterialTheme.colorScheme.error)
            }
            Button(
                onClick = if (busy) onStop else onStart,
                modifier = Modifier.fillMaxWidth().height(50.dp),
            ) {
                Text(
                    when {
                        busy -> stringResource(R.string.stop_tunnel)
                        tunnelMode == TunnelMode.NAMED -> stringResource(R.string.start_named_tunnel)
                        else -> stringResource(R.string.start_tunnel)
                    },
                )
            }
            if (!busy && share.rateLimited && tunnelMode == TunnelMode.QUICK) {
                OutlinedButton(
                    onClick = onRetryNow,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.tunnel_retry_now))
                }
            }
            val url = share.publicUrl
            if (url != null) {
                CopyLine(stringResource(R.string.public_url), url) { onCopy(it, false) }
                if (password.isNotEmpty()) {
                    TextButton(onClick = { onCopy(loginLink(url), true) }) {
                        Text(stringResource(R.string.copy_with_password))
                    }
                }
                val bitmap = remember(url) { qrBitmap(url) }
                Image(
                    bitmap = bitmap,
                    contentDescription = stringResource(R.string.qr_content_description),
                    modifier = Modifier.size(180.dp).align(Alignment.CenterHorizontally),
                    contentScale = ContentScale.Fit,
                )
            }
            val logLines = share.tunnelLog.lineSequence().filter { it.isNotBlank() }.toList()
            if (logLines.isNotEmpty()) {
                val failed = share.tunnelPhase is TunnelPhase.Failed
                val recent = if (failed) logLines.takeLast(8) else logLines.takeLast(1)
                if (failed) {
                    Text(
                        stringResource(R.string.tunnel_recent_log),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                Text(
                    recent.joinToString("\n"),
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}

@Composable
private fun CopyLine(label: String, value: String, onCopy: (String) -> Unit) {
    Column(Modifier.fillMaxWidth()) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(value, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = { onCopy(value) }) { Text(stringResource(R.string.copy)) }
        }
    }
}
