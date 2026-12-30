package com.example.ui

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.converter.ConversionEngine
import com.example.converter.ConversionMatrix
import com.example.converter.ConversionOptions
import com.example.converter.ConversionOutcome
import com.example.converter.ConversionProgress
import com.example.converter.FileCategory
import com.example.converter.OutputFormat
import com.example.converter.OutputStorage
import com.example.converter.PdfPageSize
import com.example.converter.PdfRenderScale
import com.example.converter.QueuedFile
import com.example.data.AppDatabase
import com.example.data.ConversionRecord
import com.example.data.ConversionRepository
import com.example.data.SettingsStore
import com.example.data.ViewerLibraryStore
import com.example.data.ViewerSavedFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class HistoryFilter(val label: String) {
    ALL("All"),
    VIEWED("Opened"),
    CONVERTED("Converted"),
    FAILED("Failed")
}

sealed interface RecentEntry {
    val stableKey: String
    val timestamp: Long

    data class Viewed(val file: ViewerSavedFile) : RecentEntry {
        override val stableKey: String = "viewed_${file.id}"
        override val timestamp: Long = file.lastOpenedAt
    }

    data class Converted(val record: ConversionRecord) : RecentEntry {
        override val stableKey: String = "conv_${record.id}"
        override val timestamp: Long = record.timestamp
    }
}

sealed interface BatchResultState {
    data object Idle : BatchResultState
    data class Running(val progress: ConversionProgress) : BatchResultState
    data class Finished(
        val outcomes: List<ConversionOutcome>,
        val failures: List<Pair<String, String>>
    ) : BatchResultState
}

data class ConvertUiState(
    val queue: List<QueuedFile> = emptyList(),
    val availableTargets: List<OutputFormat> = emptyList(),
    val selectedTarget: OutputFormat? = null,
    val mergeImagesToPdf: Boolean = false,
    val isInspecting: Boolean = false,
    val resultState: BatchResultState = BatchResultState.Idle,
    val statusNotice: String? = null
) {
    val allImages: Boolean
        get() = queue.isNotEmpty() && queue.all { it.category == FileCategory.IMAGE }
    val canMergeImages: Boolean
        get() = queue.size >= 2 && allImages
    val supportedQueue: List<QueuedFile>
        get() = queue.filter { it.isSupported }
    val unsupportedCount: Int
        get() = queue.count { !it.isSupported }
    val isConverting: Boolean
        get() = resultState is BatchResultState.Running
    val canStart: Boolean
        get() = !isConverting && supportedQueue.isNotEmpty() && (
            (mergeImagesToPdf && canMergeImages) || selectedTarget != null
            )
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val engine = ConversionEngine(application)
    private val storage = OutputStorage(application)
    private val settingsStore = SettingsStore(application)
    private val viewerLibrary = ViewerLibraryStore.getInstance(application)
    private val repository = ConversionRepository(
        AppDatabase.getInstance(application).conversionDao()
    )

    val options: StateFlow<ConversionOptions> = settingsStore.options
    val autoSaveViewerFiles: StateFlow<Boolean> = settingsStore.autoSaveViewerFiles
    val viewerItems: StateFlow<List<ViewerSavedFile>> = viewerLibrary.items

    val allHistory: StateFlow<List<ConversionRecord>> = repository.allRecords
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _historyQuery = MutableStateFlow("")
    val historyQuery: StateFlow<String> = _historyQuery.asStateFlow()

    private val _historyFilter = MutableStateFlow(HistoryFilter.ALL)
    val historyFilter: StateFlow<HistoryFilter> = _historyFilter.asStateFlow()

    val filteredRecent: StateFlow<List<RecentEntry>> = combine(
        allHistory, viewerItems, _historyQuery, _historyFilter
    ) { records, viewed, query, filter ->
        val trimmed = query.trim().lowercase()
        val convEntries = records.filter { record ->
            val matchesFilter = when (filter) {
                HistoryFilter.ALL -> true
                HistoryFilter.VIEWED -> false
                HistoryFilter.CONVERTED -> record.isCompleted
                HistoryFilter.FAILED -> !record.isCompleted
            }
            val matchesQuery = trimmed.isEmpty() ||
                record.sourceName.lowercase().contains(trimmed) ||
                record.sourceExt.lowercase().contains(trimmed) ||
                record.targetExt.lowercase().contains(trimmed) ||
                record.outputNamesCsv.lowercase().contains(trimmed)
            matchesFilter && matchesQuery
        }.map { RecentEntry.Converted(it) }

        val viewedEntries = viewed.filter { item ->
            val matchesFilter = when (filter) {
                HistoryFilter.ALL, HistoryFilter.VIEWED -> true
                HistoryFilter.CONVERTED, HistoryFilter.FAILED -> false
            }
            val matchesQuery = trimmed.isEmpty() ||
                item.displayName.lowercase().contains(trimmed) ||
                item.extension.lowercase().contains(trimmed)
            matchesFilter && matchesQuery
        }.map { RecentEntry.Viewed(it) }

        (convEntries + viewedEntries).sortedByDescending { it.timestamp }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val homeRecent: StateFlow<List<RecentEntry>> = combine(
        allHistory, viewerItems
    ) { records, viewed ->
        val conv = records.filter { it.isCompleted }.map { RecentEntry.Converted(it) }
        val opened = viewed.map { RecentEntry.Viewed(it) }
        (conv + opened).sortedByDescending { it.timestamp }.take(5)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _convertState = MutableStateFlow(ConvertUiState())
    val convertState: StateFlow<ConvertUiState> = _convertState.asStateFlow()

    private val _toastMessage = MutableStateFlow<String?>(null)
    val toastMessage: StateFlow<String?> = _toastMessage.asStateFlow()

    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()

    private val _refreshTick = MutableStateFlow(System.currentTimeMillis())
    val refreshTick: StateFlow<Long> = _refreshTick.asStateFlow()

    private var lastAutoRefreshMs: Long = 0L
    private var conversionJob: Job? = null

    fun currentLocationLabel(): String {
        val opts = options.value
        return storage.locationLabel(opts.customTreeUri, opts.customFolderLabel)
    }

    fun addUris(uris: List<Uri>, defaultMergeImages: Boolean = false) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            _convertState.update { it.copy(isInspecting = true, statusNotice = null) }
            val inspected = uris.mapNotNull { uri ->
                runCatching { engine.inspectUri(uri) }.getOrNull()
            }
            _convertState.update { current ->
                val existingUriStrings = current.queue.map { it.uri.toString() }.toSet()
                val uniqueNew = inspected.filter { it.uri.toString() !in existingUriStrings }
                val mergedQueue = current.queue + uniqueNew
                val targets = ConversionMatrix.commonTargetsFor(mergedQueue)
                val selected = when {
                    current.selectedTarget != null && current.selectedTarget in targets -> current.selectedTarget
                    else -> targets.firstOrNull()
                }
                val canMerge = mergedQueue.size >= 2 && mergedQueue.all { it.category == FileCategory.IMAGE }
                val mergeFlag = if (canMerge && (defaultMergeImages || current.mergeImagesToPdf)) {
                    true
                } else if (!canMerge) {
                    false
                } else {
                    current.mergeImagesToPdf
                }
                val notice = when {
                    mergedQueue.isEmpty() -> "Could not read selected file(s)."
                    mergedQueue.all { !it.isSupported } -> "Selected file type is not supported on Android."
                    targets.isEmpty() && mergedQueue.count { it.isSupported } > 1 ->
                        "These files share no common output format. Remove mismatched types to convert together."
                    else -> null
                }
                current.copy(
                    queue = mergedQueue,
                    availableTargets = targets,
                    selectedTarget = selected,
                    mergeImagesToPdf = mergeFlag,
                    isInspecting = false,
                    resultState = if (current.resultState is BatchResultState.Finished) {
                        BatchResultState.Idle
                    } else current.resultState,
                    statusNotice = notice
                )
            }
        }
    }

    fun removeQueuedFile(id: String) {
        _convertState.update { current ->
            val updated = current.queue.filterNot { it.id == id }
            val targets = ConversionMatrix.commonTargetsFor(updated)
            val selected = current.selectedTarget?.takeIf { it in targets } ?: targets.firstOrNull()
            val canMerge = updated.size >= 2 && updated.all { it.category == FileCategory.IMAGE }
            current.copy(
                queue = updated,
                availableTargets = targets,
                selectedTarget = selected,
                mergeImagesToPdf = if (canMerge) current.mergeImagesToPdf else false,
                statusNotice = if (updated.size > 1 && targets.isEmpty() && updated.any { it.isSupported }) {
                    "These files share no common output format."
                } else null
            )
        }
    }

    fun clearQueue() {
        if (_convertState.value.isConverting) return
        _convertState.value = ConvertUiState()
    }

    fun selectTarget(format: OutputFormat) {
        _convertState.update { it.copy(selectedTarget = format, mergeImagesToPdf = false) }
    }

    fun setMergeImages(enabled: Boolean) {
        _convertState.update { current ->
            if (!current.canMergeImages) current.copy(mergeImagesToPdf = false)
            else current.copy(
                mergeImagesToPdf = enabled,
                selectedTarget = if (enabled) OutputFormat.PDF else current.selectedTarget ?: current.availableTargets.firstOrNull()
            )
        }
    }

    fun resetResultState() {
        _convertState.update {
            if (it.isConverting) it else ConvertUiState()
        }
    }

    fun startConversion() {
        val state = _convertState.value
        if (!state.canStart) return
        val currentOpts = options.value
        val supportedFiles = state.supportedQueue

        conversionJob?.cancel()
        conversionJob = viewModelScope.launch {
            val outcomes = mutableListOf<ConversionOutcome>()
            val failures = mutableListOf<Pair<String, String>>()

            try {
                if (state.mergeImagesToPdf && state.canMergeImages) {
                    _convertState.update {
                        it.copy(
                            resultState = BatchResultState.Running(
                                ConversionProgress(
                                    fileIndex = 1,
                                    totalFiles = 1,
                                    currentFileName = "Merging ${supportedFiles.size} images",
                                    stepLabel = "Preparing PDF canvas…",
                                    fraction = 0.05f
                                )
                            )
                        )
                    }
                    try {
                        val outcome = engine.mergeImagesToPdf(supportedFiles, currentOpts) { step, frac ->
                            _convertState.update {
                                it.copy(
                                    resultState = BatchResultState.Running(
                                        ConversionProgress(1, 1, "${supportedFiles.size} images", step, frac)
                                    )
                                )
                            }
                        }
                        outcomes.add(outcome)
                        recordSuccess(outcome)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (e: OutOfMemoryError) {
                        val msg = "Out of memory while decoding images. Try smaller images."
                        failures.add("${supportedFiles.size} images" to msg)
                        recordFailure("Merged images", "IMG", OutputFormat.PDF.label, msg)
                    } catch (e: Exception) {
                        val msg = e.message ?: "Could not merge images into PDF."
                        failures.add("${supportedFiles.size} images" to msg)
                        recordFailure("Merged images", "IMG", OutputFormat.PDF.label, msg)
                    }
                } else {
                    val target = state.selectedTarget ?: return@launch
                    val total = supportedFiles.size
                    supportedFiles.forEachIndexed { idx, file ->
                        _convertState.update {
                            it.copy(
                                resultState = BatchResultState.Running(
                                    ConversionProgress(
                                        fileIndex = idx + 1,
                                        totalFiles = total,
                                        currentFileName = file.displayName,
                                        stepLabel = "Starting conversion…",
                                        fraction = idx.toFloat() / total.coerceAtLeast(1)
                                    )
                                )
                            )
                        }
                        try {
                            val outcome = engine.convertSingle(file, target, currentOpts) { step, subFrac ->
                                val overall = ((idx + subFrac.coerceIn(0f, 1f)) / total.coerceAtLeast(1)).coerceIn(0f, 1f)
                                _convertState.update {
                                    it.copy(
                                        resultState = BatchResultState.Running(
                                            ConversionProgress(idx + 1, total, file.displayName, step, overall)
                                        )
                                    )
                                }
                            }
                            outcomes.add(outcome)
                            recordSuccess(outcome)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: OutOfMemoryError) {
                            val msg = "Out of memory. Lower PDF render resolution in Settings and retry."
                            failures.add(file.displayName to msg)
                            recordFailure(file.displayName, file.extension.uppercase(), target.label, msg)
                        } catch (e: Exception) {
                            val msg = e.message ?: "Conversion failed."
                            failures.add(file.displayName to msg)
                            recordFailure(file.displayName, file.extension.uppercase(), target.label, msg)
                        }
                    }
                }

                _convertState.update {
                    it.copy(
                        resultState = BatchResultState.Finished(
                            outcomes = outcomes,
                            failures = failures
                        )
                    )
                }
            } catch (_: CancellationException) {
                _convertState.update { it.copy(resultState = BatchResultState.Idle) }
                _toastMessage.value = "Conversion cancelled."
            }
        }
    }

    private suspend fun recordSuccess(outcome: ConversionOutcome) {
        val sep = ConversionRecord.SEPARATOR
        repository.insert(
            ConversionRecord(
                sourceName = outcome.sourceName,
                sourceExt = outcome.sourceExt,
                targetExt = outcome.targetFormat.label,
                outputNamesCsv = outcome.outputs.joinToString(sep) { it.fileName },
                outputUrisCsv = outcome.outputs.joinToString(sep) { it.uri.toString() },
                primaryMimeType = outcome.targetFormat.mimeType,
                outputCount = outcome.outputs.size,
                inputSizeBytes = outcome.inputSizeBytes,
                outputSizeBytes = outcome.outputSizeBytes,
                durationMs = outcome.durationMs,
                locationLabel = outcome.locationLabel,
                status = ConversionRecord.STATUS_COMPLETED
            )
        )
    }

    private suspend fun recordFailure(
        sourceName: String,
        sourceExt: String,
        targetExt: String,
        error: String
    ) {
        repository.insert(
            ConversionRecord(
                sourceName = sourceName,
                sourceExt = sourceExt,
                targetExt = targetExt,
                outputNamesCsv = "",
                outputUrisCsv = "",
                primaryMimeType = "",
                outputCount = 0,
                inputSizeBytes = -1L,
                outputSizeBytes = -1L,
                durationMs = 0L,
                locationLabel = currentLocationLabel(),
                status = ConversionRecord.STATUS_FAILED,
                errorMessage = error
            )
        )
    }

    fun setHistoryQuery(query: String) {
        _historyQuery.value = query
    }

    fun setHistoryFilter(filter: HistoryFilter) {
        _historyFilter.value = filter
    }

    fun deleteHistoryItem(id: Long) {
        viewModelScope.launch {
            repository.deleteById(id)
        }
    }

    fun deleteViewedItem(id: String) {
        viewModelScope.launch {
            viewerLibrary.deleteSavedItem(id)
        }
    }

    fun shareViewedItem(file: ViewerSavedFile) {
        val shareUri = viewerLibrary.shareUriFor(file)
        if (shareUri == null) {
            _toastMessage.value = "Saved file is no longer available."
            return
        }
        shareFile(shareUri, "*/*", file.displayName)
    }

    fun localUriForViewed(file: ViewerSavedFile): Uri? {
        val local = viewerLibrary.localFileFor(file)
        return if (local.exists()) Uri.fromFile(local) else null
    }

    fun clearHistory() {
        viewModelScope.launch {
            repository.clearAll()
            viewerLibrary.clearAll()
            _toastMessage.value = "Recent cleared. Your files on device storage stay untouched."
        }
    }

    fun setPdfRenderScale(scale: PdfRenderScale) = settingsStore.setPdfRenderScale(scale)
    fun setPdfPageSize(size: PdfPageSize) = settingsStore.setPdfPageSize(size)
    fun setImageQuality(quality: Int) = settingsStore.setImageQuality(quality)
    fun setAutoSaveViewerFiles(enabled: Boolean) = settingsStore.setAutoSaveViewerFiles(enabled)

    fun setCustomFolderUri(treeUri: Uri?) {
        if (treeUri == null) {
            settingsStore.setCustomFolder(null, null)
            return
        }
        val app = getApplication<Application>()
        runCatching {
            app.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        }
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
        val label = docId?.substringAfter(':')?.takeIf { it.isNotBlank() } ?: "Custom folder"
        settingsStore.setCustomFolder(treeUri.toString(), label)
    }

    fun openFile(uri: Uri, mimeType: String) {
        val app = getApplication<Application>()
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(intent) }.onFailure {
            _toastMessage.value = "No app found to open this file type."
        }
    }

    fun shareFile(uri: Uri, mimeType: String, fileName: String) {
        val app = getApplication<Application>()
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_TITLE, fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(sendIntent, "Share $fileName").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { app.startActivity(chooser) }.onFailure {
            _toastMessage.value = "Unable to share this file."
        }
    }

    fun shareAppApk() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val info = app.applicationInfo
                    if (!info.splitPublicSourceDirs.isNullOrEmpty()) {
                        error("Installed as split APKs; share the universal Ayo-Converter.apk release instead.")
                    }
                    val srcPath = info.publicSourceDir ?: info.sourceDir
                        ?: error("APK path unavailable.")
                    val src = java.io.File(srcPath)
                    if (!src.exists()) error("APK file not found.")
                    val dir = java.io.File(app.cacheDir, "apk_share").apply { mkdirs() }
                    val out = java.io.File(dir, "Ayo-Converter.apk")
                    src.copyTo(out, overwrite = true)
                    androidx.core.content.FileProvider.getUriForFile(
                        app,
                        "${app.packageName}.fileprovider",
                        out
                    )
                }
            }
            result.onSuccess { uri ->
                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.android.package-archive"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_TITLE, "Ayo-Converter.apk")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                val chooser = Intent.createChooser(sendIntent, "Share Ayo Converter (.apk)").apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                runCatching { app.startActivity(chooser) }.onFailure {
                    _toastMessage.value = "Unable to share APK on this device."
                }
            }.onFailure { err ->
                _toastMessage.value = err.message ?: "Unable to prepare APK for sharing."
            }
        }
    }

    fun consumeToast() {
        _toastMessage.value = null
    }

    /**
     * Refreshes relative timestamps and safely re-inspects queued file metadata off the main thread.
     * Room's Flow already pushes new/deleted history entries automatically with zero polling.
     * When [fromAutoResume] is true, enforces a 15-second cooldown to protect battery life.
     */
    fun refreshAppData(fromAutoResume: Boolean = false) {
        if (_isRefreshing.value) return
        val now = System.currentTimeMillis()
        if (fromAutoResume && now - lastAutoRefreshMs < 15_000L) return
        lastAutoRefreshMs = now

        viewModelScope.launch {
            _isRefreshing.value = !fromAutoResume
            try {
                _refreshTick.value = now
                val current = _convertState.value
                if (!current.isConverting && current.queue.isNotEmpty()) {
                    val refreshed = withContext(Dispatchers.IO) {
                        current.queue.mapNotNull { item ->
                            runCatching { engine.inspectUri(item.uri) }.getOrNull()
                        }
                    }
                    if (!_convertState.value.isConverting) {
                        _convertState.update { state ->
                            val targets = ConversionMatrix.commonTargetsFor(refreshed)
                            val selected = state.selectedTarget?.takeIf { it in targets } ?: targets.firstOrNull()
                            val canMerge = refreshed.size >= 2 && refreshed.all { it.category == FileCategory.IMAGE }
                            val removedCount = (state.queue.size - refreshed.size).coerceAtLeast(0)
                            state.copy(
                                queue = refreshed,
                                availableTargets = targets,
                                selectedTarget = selected,
                                mergeImagesToPdf = if (canMerge) state.mergeImagesToPdf else false,
                                statusNotice = if (removedCount > 0) {
                                    "$removedCount file(s) are no longer available and were removed."
                                } else state.statusNotice
                            )
                        }
                    }
                }
                runCatching { viewerLibrary.checkExternalUpdates() }
                if (!fromAutoResume) {
                    delay(280)
                }
            } finally {
                _isRefreshing.value = false
            }
        }
    }
}
