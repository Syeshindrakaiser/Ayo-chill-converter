package com.example

import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.data.ViewerImportStatus
import com.example.data.ViewerLibraryStore
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.io.path.createTempDirectory

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ViewerLibraryStoreTest {

    @Test
    fun import_deduplicatesByHash_andUpdatesInPlaceByUri() = runTest {
        val context = ApplicationProvider.getApplicationContext<android.app.Application>()
        val tempRoot = createTempDirectory("viewer_lib_test").toFile()
        try {
            val libDir = File(tempRoot, "library")
            val srcFile1 = File(tempRoot, "report.txt").apply { writeText("Version 1 content") }
            val srcFileDup = File(tempRoot, "report_copy.txt").apply { writeText("Version 1 content") }

            val store = ViewerLibraryStore(context, libDir)

            val first = store.importOpenedFile(
                sourceUri = Uri.parse("content://docs.provider/document/101"),
                sourceFile = srcFile1,
                displayName = "report.txt",
                resolvedExt = "txt",
                autoSave = true
            )
            assertEquals(ViewerImportStatus.SAVED_NEW, first.status)
            assertNotNull(first.item)
            assertEquals(1, store.items.value.size)

            // Reopening identical bytes from another URI must reuse the saved copy without duplicating
            val dup = store.importOpenedFile(
                sourceUri = Uri.parse("content://other.provider/document/202"),
                sourceFile = srcFileDup,
                displayName = "report_copy.txt",
                resolvedExt = "txt",
                autoSave = true
            )
            assertEquals(ViewerImportStatus.ALREADY_SAVED_DEDUPED, dup.status)
            assertEquals(first.item?.id, dup.item?.id)
            assertEquals(1, store.items.value.size)

            // Reopening the same original URI with modified bytes updates in-place (still 1 item)
            val updatedSrc = File(tempRoot, "report_v2.txt").apply { writeText("Version 2 edited content") }
            val updated = store.importOpenedFile(
                sourceUri = Uri.parse("content://docs.provider/document/101"),
                sourceFile = updatedSrc,
                displayName = "report.txt",
                resolvedExt = "txt",
                autoSave = true
            )
            assertEquals(ViewerImportStatus.UPDATED_FROM_ORIGINAL, updated.status)
            assertEquals(first.item?.id, updated.item?.id)
            val updatedItem = updated.item!!
            assertEquals(1, store.items.value.size)
            assertEquals("Version 2 edited content", store.localFileFor(updatedItem).readText())

            // Persistence & Pinning across a fresh store instance
            val pinned = store.togglePin(updatedItem.id)
            assertTrue(pinned?.pinned == true)

            val reloadedStore = ViewerLibraryStore(context, libDir)
            assertEquals(1, reloadedStore.items.value.size)
            assertTrue(reloadedStore.items.value.first().pinned)

            // Deleting item removes both index entry and local file
            val savedFile = reloadedStore.localFileFor(reloadedStore.items.value.first())
            assertTrue(savedFile.exists())
            assertTrue(reloadedStore.deleteSavedItem(updatedItem.id))
            assertEquals(0, reloadedStore.items.value.size)
            assertFalse(savedFile.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
