package com.example.data

import android.content.Context
import android.content.SharedPreferences
import com.example.converter.ConversionOptions
import com.example.converter.PdfPageSize
import com.example.converter.PdfRenderScale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Strictly local SharedPreferences store for converter output options.
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _options = MutableStateFlow(loadOptions())
    val options: StateFlow<ConversionOptions> = _options.asStateFlow()

    private fun loadOptions(): ConversionOptions {
        val scaleName = prefs.getString(KEY_PDF_SCALE, PdfRenderScale.HIGH.name)
        val pageName = prefs.getString(KEY_PAGE_SIZE, PdfPageSize.A4.name)
        val quality = prefs.getInt(KEY_IMAGE_QUALITY, 95).coerceIn(70, 100)
        val customUri = prefs.getString(KEY_CUSTOM_TREE_URI, null)
        val customLabel = prefs.getString(KEY_CUSTOM_FOLDER_LABEL, null)
        return ConversionOptions(
            pdfRenderScale = PdfRenderScale.entries.find { it.name == scaleName } ?: PdfRenderScale.HIGH,
            pdfPageSize = PdfPageSize.A4,
            imageQuality = quality,
            customTreeUri = customUri,
            customFolderLabel = customLabel
        )
    }

    fun setPdfRenderScale(scale: PdfRenderScale) {
        prefs.edit().putString(KEY_PDF_SCALE, scale.name).apply()
        _options.value = loadOptions()
    }

    fun setPdfPageSize(size: PdfPageSize) {
        prefs.edit().putString(KEY_PAGE_SIZE, size.name).apply()
        _options.value = loadOptions()
    }

    fun setImageQuality(quality: Int) {
        prefs.edit().putInt(KEY_IMAGE_QUALITY, quality.coerceIn(70, 100)).apply()
        _options.value = loadOptions()
    }

    fun setCustomFolder(treeUri: String?, label: String?) {
        prefs.edit()
            .putString(KEY_CUSTOM_TREE_URI, treeUri)
            .putString(KEY_CUSTOM_FOLDER_LABEL, label)
            .apply()
        _options.value = loadOptions()
    }

    private val _autoSaveViewerFiles = MutableStateFlow(loadAutoSaveViewerFiles())
    val autoSaveViewerFiles: StateFlow<Boolean> = _autoSaveViewerFiles.asStateFlow()

    private fun loadAutoSaveViewerFiles(): Boolean =
        prefs.getBoolean(KEY_VIEWER_AUTO_SAVE, true)

    fun setAutoSaveViewerFiles(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VIEWER_AUTO_SAVE, enabled).apply()
        _autoSaveViewerFiles.value = enabled
    }

    companion object {
        private const val PREFS_NAME = "yo_hydrogen_settings"
        private const val KEY_PDF_SCALE = "pdf_scale"
        private const val KEY_PAGE_SIZE = "page_size"
        private const val KEY_IMAGE_QUALITY = "image_quality"
        private const val KEY_CUSTOM_TREE_URI = "custom_tree_uri"
        private const val KEY_CUSTOM_FOLDER_LABEL = "custom_folder_label"
        private const val KEY_VIEWER_AUTO_SAVE = "viewer_auto_save"
    }
}
