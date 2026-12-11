package app.openshelf.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.openshelf.R
import app.openshelf.core.browse.FileKind
import app.openshelf.core.browse.Listing
import app.openshelf.core.browse.ListingOptions
import app.openshelf.core.browse.SortDirection
import app.openshelf.core.browse.SortKey
import app.openshelf.core.text.TextFormat
import app.openshelf.share.BrowserLoad
import app.openshelf.share.BrowserRow
import app.openshelf.share.DownloadPhase
import app.openshelf.share.ZipPhase

@Composable
fun BrowserScreen(
    title: String,
    load: BrowserLoad,
    options: ListingOptions,
    selecting: Boolean,
    selection: Set<String>,
    fileTools: Boolean,
    zip: ZipPhase,
    download: DownloadPhase,
    mountId: String?,
    folder: String,
    onBack: () -> Unit,
    onRefresh: () -> Unit,
    onToggleSelecting: () -> Unit,
    onOpen: (BrowserRow) -> Unit,
    onOptions: (ListingOptions) -> Unit,
    onPage: (Int) -> Unit,
    onStartSelect: (String) -> Unit,
    onToggleSelect: (String) -> Unit,
    onSelectAll: () -> Unit,
    onClearSelection: () -> Unit,
    onDelete: () -> Unit,
    onCopyPaths: () -> Unit,
    onSharePaths: () -> Unit,
    onZipSelected: () -> Unit,
    onZipFolder: () -> Unit,
    onZipFolderRow: (BrowserRow) -> Unit,
    onDownload: (String) -> Unit,
    onDownloadSelected: () -> Unit,
    onRename: (BrowserRow.EntryRow, String) -> Unit = { _, _ -> },
) {
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    var renameTarget by androidx.compose.runtime.remember { mutableStateOf<BrowserRow.EntryRow?>(null) }
    var renameText by rememberSaveable { mutableStateOf("") }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text(stringResource(R.string.delete_confirm_title)) },
            text = { Text(stringResource(R.string.delete_confirm_body, selection.size)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDelete = false
                        onDelete()
                    },
                ) { Text(stringResource(R.string.delete_confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    val currentRename = renameTarget
    if (currentRename != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text(stringResource(R.string.rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text(stringResource(R.string.rename_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val next = renameText.trim()
                        renameTarget = null
                        if (next.isNotEmpty()) {
                            onRename(currentRename, next)
                        }
                    },
                ) { Text(stringResource(R.string.rename)) }
            },
            dismissButton = {
                TextButton(onClick = { renameTarget = null }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    Column(Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
            Text(
                title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            TextButton(onClick = onToggleSelecting) {
                Text(stringResource(if (selecting) R.string.select_done else R.string.select_mode))
            }
            TextButton(onClick = onRefresh) { Text(stringResource(R.string.refresh)) }
        }
        ListingControls(options, fileTools, onOptions, onZipFolder)
        TransferProgressBanners(zip = zip, download = download)
        if (selecting) {
            SelectionBar(
                count = selection.size,
                fileTools = fileTools,
                onSelectAll = onSelectAll,
                onClear = onClearSelection,
                onDelete = { if (selection.isNotEmpty()) confirmDelete = true },
                onCopy = onCopyPaths,
                onShare = onSharePaths,
                onZip = onZipSelected,
                onDownload = onDownloadSelected,
            )
        }
        when (load) {
            BrowserLoad.Loading -> {
                CircularProgressIndicator(Modifier.padding(24.dp).align(Alignment.CenterHorizontally))
            }
            is BrowserLoad.Failed -> {
                Text(
                    load.message,
                    modifier = Modifier.padding(20.dp),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            is BrowserLoad.Ready -> {
                PageBar(load, onPage)
                when {
                    load.rows.isEmpty() && load.total == 0 -> {
                        Text(stringResource(R.string.empty_folder), modifier = Modifier.padding(20.dp))
                    }
                    load.rows.isEmpty() -> {
                        Text(stringResource(R.string.no_matches), modifier = Modifier.padding(20.dp))
                    }
                    else -> {
                        LazyColumn(Modifier.fillMaxSize()) {
                            items(load.rows, key = { rowKey(it) }) { row ->
                                val key = selectionKey(row)
                                BrowserLine(
                                    row = row,
                                    selecting = selecting,
                                    selected = key in selection,
                                    onOpen = onOpen,
                                    onStartSelect = onStartSelect,
                                    onToggleSelect = onToggleSelect,
                                    onDownload = onDownload,
                                    onZipFolderRow = onZipFolderRow,
                                    onRequestRename = { entry ->
                                        renameText = entry.entry.name
                                        renameTarget = entry
                                    },
                                    mountId = mountId,
                                    folder = folder,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun TransferProgressBanners(zip: ZipPhase, download: DownloadPhase) {
    if (zip is ZipPhase.Running) {
        val label = if (zip.totalBytes <= 0L && zip.percent <= 0) {
            stringResource(R.string.zip_preparing)
        } else {
            stringResource(R.string.zip_running_pct, zip.percent, zip.done, zip.total)
        }
        val detail = buildProgressDetail(zip.doneBytes, zip.totalBytes, zip.name)
        JobProgressBanner(
            label = label,
            percent = zip.percent,
            indeterminate = zip.totalBytes <= 0L && zip.percent <= 0,
            detail = detail,
        )
    }
    if (download is DownloadPhase.Running) {
        val label = if (download.totalBytes <= 0L && download.percent <= 0) {
            stringResource(R.string.download_preparing)
        } else {
            stringResource(R.string.download_running_pct, download.percent, download.done, download.total)
        }
        val detail = buildProgressDetail(download.doneBytes, download.totalBytes, download.name)
        JobProgressBanner(
            label = label,
            percent = download.percent,
            indeterminate = download.totalBytes <= 0L && download.percent <= 0,
            detail = detail,
        )
    }
}

private fun buildProgressDetail(doneBytes: Long, totalBytes: Long, name: String): String {
    val parts = ArrayList<String>(2)
    if (doneBytes > 0L || totalBytes > 0L) {
        val sizePart = if (totalBytes > 0L) {
            "${TextFormat.size(doneBytes)} / ${TextFormat.size(totalBytes)}"
        } else {
            TextFormat.size(doneBytes)
        }
        parts.add(sizePart)
    }
    if (name.isNotBlank()) {
        parts.add(name)
    }
    return parts.joinToString(" · ")
}

@Composable
private fun ListingControls(
    options: ListingOptions,
    fileTools: Boolean,
    onOptions: (ListingOptions) -> Unit,
    onZipFolder: () -> Unit,
) {
    Column(Modifier.padding(horizontal = 12.dp)) {
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Choice(stringResource(R.string.sort_name), options.sort == SortKey.NAME) {
                onOptions(options.copy(sort = SortKey.NAME))
            }
            if (fileTools) {
                Choice(stringResource(R.string.sort_size), options.sort == SortKey.SIZE) {
                    onOptions(options.copy(sort = SortKey.SIZE))
                }
                Choice(stringResource(R.string.sort_modified), options.sort == SortKey.MODIFIED) {
                    onOptions(options.copy(sort = SortKey.MODIFIED))
                }
            }
            val descending = options.direction == SortDirection.DESC
            Choice(stringResource(if (descending) R.string.sort_desc else R.string.sort_asc), true) {
                onOptions(
                    options.copy(direction = if (descending) SortDirection.ASC else SortDirection.DESC),
                )
            }
        }
        if (fileTools) {
            Row(
                Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Choice(stringResource(R.string.filter_all), options.kind == null) {
                    onOptions(options.copy(kind = null))
                }
                Choice(stringResource(R.string.filter_image), options.kind == FileKind.IMAGE) {
                    onOptions(options.copy(kind = FileKind.IMAGE))
                }
                Choice(stringResource(R.string.filter_video), options.kind == FileKind.VIDEO) {
                    onOptions(options.copy(kind = FileKind.VIDEO))
                }
                Choice(stringResource(R.string.filter_doc), options.kind == FileKind.DOCUMENT) {
                    onOptions(options.copy(kind = FileKind.DOCUMENT))
                }
                Choice(stringResource(R.string.filter_other), options.kind == FileKind.OTHER) {
                    onOptions(options.copy(kind = FileKind.OTHER))
                }
            }
        }
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (size in intArrayOf(20, 50, 100)) {
                Choice(size.toString(), Listing.normalizePageSize(options.pageSize) == size) {
                    onOptions(options.copy(pageSize = size))
                }
            }
            if (fileTools) {
                TextButton(onClick = onZipFolder) { Text(stringResource(R.string.zip_folder)) }
            }
        }
        OutlinedTextField(
            value = options.query,
            onValueChange = { onOptions(options.copy(query = it)) },
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
            singleLine = true,
            label = { Text(stringResource(R.string.search_hint)) },
        )
    }
}

@Composable
private fun PageBar(load: BrowserLoad.Ready, onPage: (Int) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        TextButton(onClick = { onPage(load.page - 1) }, enabled = load.page > 1) {
            Text(stringResource(R.string.page_prev))
        }
        Text(
            stringResource(R.string.page_status, load.page, load.pages, load.filtered),
            style = MaterialTheme.typography.bodySmall,
        )
        TextButton(onClick = { onPage(load.page + 1) }, enabled = load.page < load.pages) {
            Text(stringResource(R.string.page_next))
        }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick) {
        Text(
            label,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun JobProgressBanner(
    label: String,
    percent: Int,
    indeterminate: Boolean,
    detail: String,
) {
    val clamped = percent.coerceIn(0, 100)
    Card(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    label,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "$clamped%",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (indeterminate) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            } else {
                LinearProgressIndicator(
                    progress = { clamped / 100f },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (detail.isNotEmpty()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun SelectionBar(
    count: Int,
    fileTools: Boolean,
    onSelectAll: () -> Unit,
    onClear: () -> Unit,
    onDelete: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit,
    onZip: () -> Unit,
    onDownload: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(stringResource(R.string.selected_count, count), modifier = Modifier.padding(horizontal = 6.dp))
        Button(onClick = onZip, enabled = count > 0) { Text(stringResource(R.string.zip_selected)) }
        if (fileTools) {
            TextButton(onClick = onDownload, enabled = count > 0) { Text(stringResource(R.string.download_selected)) }
        }
        TextButton(onClick = onSelectAll) { Text(stringResource(R.string.select_all)) }
        TextButton(onClick = onClear) { Text(stringResource(R.string.clear_selection)) }
        if (fileTools) {
            TextButton(onClick = onDelete, enabled = count > 0) { Text(stringResource(R.string.delete_selected)) }
            TextButton(onClick = onCopy, enabled = count > 0) { Text(stringResource(R.string.copy_paths)) }
            TextButton(onClick = onShare, enabled = count > 0) { Text(stringResource(R.string.share_paths)) }
        }
    }
}

@Composable
private fun BrowserLine(
    row: BrowserRow,
    selecting: Boolean,
    selected: Boolean,
    onOpen: (BrowserRow) -> Unit,
    onStartSelect: (String) -> Unit,
    onToggleSelect: (String) -> Unit,
    onDownload: (String) -> Unit,
    onZipFolderRow: (BrowserRow) -> Unit,
    onRequestRename: (BrowserRow.EntryRow) -> Unit,
    mountId: String?,
    folder: String,
) {
    val name: String
    val detail: String
    val key = selectionKey(row)
    val isFolder: Boolean
    when (row) {
        is BrowserRow.MountRow -> {
            name = row.name
            detail = stringResource(R.string.folder)
            isFolder = true
        }
        is BrowserRow.EntryRow -> {
            name = row.entry.name
            isFolder = row.entry.directory
            val whenText = TextFormat.clock(row.entry.modifiedEpochMs)
            detail = if (row.entry.directory) {
                if (whenText.isEmpty()) stringResource(R.string.folder) else stringResource(R.string.folder) + " · " + whenText
            } else {
                val size = TextFormat.size(row.entry.size)
                if (whenText.isEmpty()) size else "$size · $whenText"
            }
        }
    }
    val fileName = (row as? BrowserRow.EntryRow)?.takeIf { !it.entry.directory }?.entry?.name
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(
                checked = selected,
                onCheckedChange = { onToggleSelect(key) },
            )
        }
        FileThumb(mountId = mountId, folder = folder, row = row)
        val label = if (row is BrowserRow.EntryRow && row.entry.directory) "$name/" else name
        Column(
            modifier = Modifier
                .weight(1f)
                .pointerInput(row, selecting) {
                    detectTapGestures(
                        onLongPress = { onStartSelect(key) },
                        onTap = {
                            if (selecting) {
                                onToggleSelect(key)
                            } else if (isFolder) {
                                onOpen(row)
                            } else {
                                onStartSelect(key)
                            }
                        },
                    )
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
        ) {
            Text(label)
            Text(detail, style = MaterialTheme.typography.bodySmall)
        }
        if (!selecting) {
            if (row is BrowserRow.EntryRow) {
                TextButton(onClick = { onRequestRename(row) }) {
                    Text(stringResource(R.string.rename))
                }
            }
            if (fileName != null) {
                TextButton(onClick = { onDownload(fileName) }) {
                    Text(stringResource(R.string.download_file))
                }
            } else if (isFolder) {
                TextButton(onClick = { onZipFolderRow(row) }) {
                    Text(stringResource(R.string.zip_short))
                }
            }
        }
    }
}

private fun selectionKey(row: BrowserRow): String = when (row) {
    is BrowserRow.MountRow -> row.id
    is BrowserRow.EntryRow -> row.entry.name
}

private fun rowKey(row: BrowserRow): String = when (row) {
    is BrowserRow.MountRow -> "m:${row.id}"
    is BrowserRow.EntryRow -> "e:${row.entry.name}:${row.entry.directory}"
}
