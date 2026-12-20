/*
 * Copyright (C) 2025-2026 AxionOS Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.android.axion.sandbox.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.android.axion.sandbox.R
import com.android.axion.sandbox.io.FileVaultManager
import com.android.axion.sandbox.io.VaultFile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private val THUMB_DECODE_SEMAPHORE = Semaphore(3)

@Stable
class VaultToolbarState {
    var selectedCount by mutableIntStateOf(0)
        internal set

    val isMultiSelectMode: Boolean
        get() = selectedCount > 0

    internal var onImportClick: (() -> Unit)? = null
    internal var onClearSelection: (() -> Unit)? = null
    internal var onRestoreSelected: (() -> Unit)? = null
    internal var onDeleteSelected: (() -> Unit)? = null

    internal fun triggerImport() {
        onImportClick?.invoke()
    }

    internal fun clearSelection() {
        onClearSelection?.invoke()
    }

    internal fun requestRestore() {
        onRestoreSelected?.invoke()
    }

    internal fun requestDelete() {
        onDeleteSelected?.invoke()
    }

    internal fun reset() {
        selectedCount = 0
        onImportClick = null
        onClearSelection = null
        onRestoreSelected = null
        onDeleteSelected = null
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun VaultTab(
    isUnlocked: Boolean = false,
    onUnlockRequest: () -> Unit = {},
    onPickingFilesChange: (Boolean) -> Unit = {},
    toolbarState: VaultToolbarState = remember { VaultToolbarState() }
) {
    LaunchedEffect(isUnlocked) {
        if (!isUnlocked) {
            toolbarState.reset()
        }
    }

    if (!isUnlocked) {
        LockedVaultScreen(onUnlockRequest)
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val vaultManager = remember(context) { FileVaultManager(context.applicationContext) }
    var files by remember { mutableStateOf<List<VaultFile>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    fun refreshFiles() {
        scope.launch(Dispatchers.IO) {
            try {
                vaultManager.migrateLegacyIfNeeded()
                val list = vaultManager.getVaultFiles()
                withContext(Dispatchers.Main) {
                    files = list
                    isLoading = false
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { isLoading = false }
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onPickingFilesChange(false)
                refreshFiles()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var selectedFiles by remember { mutableStateOf(setOf<String>()) }
    val isMultiSelectMode by remember { derivedStateOf { selectedFiles.isNotEmpty() } }

    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showRestoreConfirm by remember { mutableStateOf(false) }
    
    var isProcessing by remember { mutableStateOf(false) }
    var processingMessage by remember { mutableStateOf("") }
    var restoredPopupMessage by remember { mutableStateOf<String?>(null) }

    fun toggleSelection(id: String) {
        selectedFiles = if (selectedFiles.contains(id)) selectedFiles - id else selectedFiles + id
    }

    LaunchedEffect(Unit) { refreshFiles() }

    val pickFilesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            isProcessing = true
            processingMessage = "Importing..."
            scope.launch(Dispatchers.IO) {
                try {
                    uris.forEach { vaultManager.importFile(it) }
                } finally {
                    withContext(Dispatchers.Main) { 
                        isProcessing = false
                        refreshFiles() 
                    }
                }
            }
        }
    }

    fun executeRestore() {
        isProcessing = true
        processingMessage = "Restoring..."
        scope.launch(Dispatchers.IO) {
            try {
                val toRestore = files.filter { selectedFiles.contains(it.id) }
                val count = vaultManager.restoreFiles(toRestore)
                withContext(Dispatchers.Main) {
                    if (count == 1) {
                        val file = toRestore.first()
                        val path = if (!file.originalPath.isNullOrEmpty()) {
                            file.originalPath
                        } else {
                            "Downloads/Vault_Restored/" + file.name
                        }
                        restoredPopupMessage = "Restored to: $path"
                    } else if (count > 1) {
                        restoredPopupMessage = "$count files successfully restored!"
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    isProcessing = false
                    selectedFiles = emptySet()
                    refreshFiles()
                }
            }
        }
    }

    fun executeDelete() {
        isProcessing = true
        processingMessage = "Deleting..."
        scope.launch(Dispatchers.IO) {
            try {
                val toDelete = files.filter { selectedFiles.contains(it.id) }
                vaultManager.deleteFiles(toDelete)
            } finally {
                withContext(Dispatchers.Main) {
                    isProcessing = false
                    selectedFiles = emptySet()
                    refreshFiles()
                }
            }
        }
    }

    fun handleOpenFile(file: VaultFile) {
        onPickingFilesChange(true)
        openVaultFileInternal(context, file, vaultContentUri(file))
    }

    val triggerImport = {
        if (!isProcessing) {
            onPickingFilesChange(true)
            pickFilesLauncher.launch(arrayOf("*/*"))
        }
    }

    LaunchedEffect(selectedFiles.size) {
        toolbarState.selectedCount = selectedFiles.size
    }

    SideEffect {
        toolbarState.onImportClick = triggerImport
        toolbarState.onClearSelection = { selectedFiles = emptySet() }
        toolbarState.onRestoreSelected = {
            if (!isProcessing && selectedFiles.isNotEmpty()) {
                showRestoreConfirm = true
            }
        }
        toolbarState.onDeleteSelected = {
            if (!isProcessing && selectedFiles.isNotEmpty()) {
                showDeleteConfirm = true
            }
        }
    }

    DisposableEffect(toolbarState) {
        onDispose {
            toolbarState.reset()
        }
    }

    val videos = remember(files) { files.filter { it.mimeType.startsWith("video/") } }
    val images = remember(files) { files.filter { it.mimeType.startsWith("image/") } }
    val otherFiles = remember(files) { files.filter { !it.mimeType.startsWith("image/") && !it.mimeType.startsWith("video/") } }
    val navBarBottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()

    Box(modifier = Modifier.fillMaxSize()) {
        if (isLoading) {
            VaultLoadingScreen()
        } else if (files.isEmpty()) {
            EmptyVaultScreen(onImportClick = triggerImport)
        } else {
            LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(
                    start = 16.dp,
                    top = 16.dp,
                    end = 16.dp,
                    bottom = navBarBottom + 96.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (images.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }) { SectionHeader("Images") }
                    items(images, key = { it.id }) { file ->
                        MediaGridItem(file, vaultManager, selectedFiles.contains(file.id), false,
                            onClick = { if (isMultiSelectMode) toggleSelection(file.id) else handleOpenFile(file) },
                            onLongClick = { toggleSelection(file.id) })
                    }
                }

                if (videos.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }) { Spacer(modifier = Modifier.height(16.dp)); SectionHeader("Videos") }
                    items(videos, key = { it.id }) { file ->
                        MediaGridItem(file, vaultManager, selectedFiles.contains(file.id), true,
                            onClick = { if (isMultiSelectMode) toggleSelection(file.id) else handleOpenFile(file) },
                            onLongClick = { toggleSelection(file.id) })
                    }
                }

                if (otherFiles.isNotEmpty()) {
                    item(span = { GridItemSpan(3) }) { Spacer(modifier = Modifier.height(16.dp)); SectionHeader("Files") }
                    items(otherFiles, key = { it.id }, span = { GridItemSpan(3) }) { file ->
                        FileListItem(file, selectedFiles.contains(file.id),
                            onClick = { if (isMultiSelectMode) toggleSelection(file.id) else handleOpenFile(file) },
                            onLongClick = { toggleSelection(file.id) })
                    }
                }
            }
        }

        if (showDeleteConfirm || showRestoreConfirm) {
            val isDelete = showDeleteConfirm
            AlertDialog(
                onDismissRequest = { showDeleteConfirm = false; showRestoreConfirm = false },
                title = { Text(stringResource(if (isDelete) R.string.action_delete else R.string.action_restore)) },
                text = { Text(if (isDelete) "Permanently delete ${selectedFiles.size} files?" else "Restore ${selectedFiles.size} files?") },
                confirmButton = {
                    TextButton(onClick = { if (isDelete) executeDelete() else executeRestore(); showDeleteConfirm = false; showRestoreConfirm = false }) {
                        Text(
                            stringResource(if (isDelete) R.string.action_delete else R.string.action_restore),
                            color = if (isDelete) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                        )
                    }
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteConfirm = false; showRestoreConfirm = false }) {
                        Text(stringResource(R.string.action_cancel))
                    }
                }
            )
        }
    if (isProcessing) {
        Dialog(onDismissRequest = {}) {
            Surface(
                shape = MaterialTheme.shapes.extraLarge,
                color = MaterialTheme.colorScheme.surfaceContainerHigh
            ) {
                Row(
                    modifier = Modifier
                        .widthIn(min = 240.dp)
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    LoadingIndicator(modifier = Modifier.size(48.dp))
                    Text(
                        text = processingMessage,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }

        restoredPopupMessage?.let { msg ->
            LaunchedEffect(msg) {
                delay(4000)
                restoredPopupMessage = null
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .padding(bottom = 92.dp, start = 16.dp, end = 16.dp),
                contentAlignment = Alignment.BottomCenter
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.inverseSurface,
                    contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                    shadowElevation = 3.dp,
                    modifier = Modifier
                        .wrapContentSize()
                        .animateContentSize()
                ) {
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                    )
                }
            }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
private fun VaultLoadingScreen() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(bottom = 80.dp),
        contentAlignment = Alignment.Center
    ) {
        LoadingIndicator()
    }
}

@Composable
private fun SectionHeader(title: String) {
    Text(text = title.uppercase(), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
        fontWeight = FontWeight.Bold, letterSpacing = 1.sp, modifier = Modifier.padding(vertical = 8.dp))
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaGridItem(file: VaultFile, vaultManager: FileVaultManager, isSelected: Boolean, isVideo: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    var bitmap by remember(file.id, isVideo) {
        mutableStateOf(vaultManager.peekCachedThumbnail(file.id, isVideo))
    }

    LaunchedEffect(file.id, isVideo) {
        if (bitmap == null) {
            val decoded = withContext(Dispatchers.IO) {
                vaultManager.peekCachedThumbnail(file.id, isVideo)
                    ?: THUMB_DECODE_SEMAPHORE.withPermit {
                        if (isVideo) vaultManager.decryptToVideoThumbnail(file)
                        else vaultManager.decryptToBitmap(file)
                    }
            }
            bitmap = decoded
        }
    }

    Box(modifier = Modifier.aspectRatio(1f).clip(MaterialTheme.shapes.large).combinedClickable(onClick = onClick, onLongClick = onLongClick).background(MaterialTheme.colorScheme.surfaceBright)) {
        if (bitmap != null) {
            Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Icon(if (isVideo) Icons.Default.VideoFile else Icons.Default.Image, null, tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f), modifier = Modifier.align(Alignment.Center))
        }
        if (isVideo) Icon(Icons.Default.PlayCircle, null, tint = Color.White.copy(alpha = 0.8f), modifier = Modifier.size(28.dp).align(Alignment.Center))
        if (isSelected) Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.3f))) {
            Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(8.dp).size(24.dp).background(Color.White, CircleShape).clip(CircleShape).align(Alignment.TopEnd))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun FileListItem(file: VaultFile, isSelected: Boolean, onClick: () -> Unit, onLongClick: () -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
        color = if (isSelected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.5f) else MaterialTheme.colorScheme.surfaceBright, shape = MaterialTheme.shapes.large) {
        Row(modifier = Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            val icon = when {
                file.mimeType.startsWith("video/") -> Icons.Default.VideoFile
                file.mimeType.startsWith("audio/") -> Icons.Default.AudioFile
                file.mimeType == "application/pdf" -> Icons.Default.PictureAsPdf
                file.mimeType == "application/vnd.android.package-archive" -> Icons.Default.Android
                file.mimeType.contains("zip") -> Icons.Default.FolderZip
                else -> Icons.Default.InsertDriveFile
            }
            Box(modifier = Modifier.size(40.dp).clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(file.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(formatFileSize(file.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (isSelected) Icon(Icons.Default.CheckCircle, null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(24.dp))
        }
    }
}

private fun vaultContentUri(file: VaultFile): Uri =
    Uri.parse("content://$VAULT_AUTHORITY/${file.id}")

private fun openVaultFileInternal(context: Context, file: VaultFile, uri: Uri) {
    try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, file.mimeType)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (uri.authority == VAULT_AUTHORITY) {
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        val chooser = Intent.createChooser(intent, "Open with")
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(chooser)
    } catch (e: Exception) {}
}

private const val VAULT_AUTHORITY = "com.android.axion.sandbox.vault"

private fun formatFileSize(size: Long): String {
    if (size <= 0) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1024.0)).toInt()
    return String.format("%.1f %s", size / Math.pow(1024.0, digitGroups.toDouble()), units[digitGroups])
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun LockedVaultScreen(onUnlockRequest: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(bottom = 80.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Box(modifier = Modifier.size(96.dp).clip(MaterialTheme.shapes.extraLarge).background(MaterialTheme.colorScheme.surfaceBright), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Lock, null, modifier = Modifier.size(48.dp), tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(modifier = Modifier.height(24.dp))
            Text(stringResource(R.string.vault_locked_title), style = MaterialTheme.typography.titleMediumEmphasized)
            Spacer(modifier = Modifier.height(8.dp))
            Text(stringResource(R.string.vault_locked_description), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(24.dp))
            FilledTonalButton(onClick = onUnlockRequest, shape = MaterialTheme.shapes.extraLarge) {
                Icon(Icons.Filled.LockOpen, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.action_unlock))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun EmptyVaultScreen(onImportClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(bottom = 80.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Icon(Icons.Outlined.FolderOpen, null, modifier = Modifier.size(64.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f))
            Spacer(modifier = Modifier.height(16.dp))
            Text(stringResource(R.string.vault_empty_title), style = MaterialTheme.typography.titleMedium)
            Spacer(modifier = Modifier.height(8.dp))
            Text(stringResource(R.string.vault_empty_description), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(modifier = Modifier.height(24.dp))
            FilledTonalButton(
                onClick = onImportClick,
                shape = MaterialTheme.shapes.extraLarge,
                colors = ButtonDefaults.filledTonalButtonColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            ) {
                Icon(Icons.Default.Add, null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(stringResource(R.string.action_import_vault))
            }
        }
    }
}
