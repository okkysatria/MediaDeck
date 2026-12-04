package com.mediadeck.app

import com.mediadeck.app.viewmodel.ScannerViewModel
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ScannerViewModelReconcileTest {

    @Test
    fun prunesDeletedSafAndSmbComicFoldersWhenRootScanSucceeds() {
        val safRoot = "content://com.android.externalstorage.documents/tree/primary%3AComics"
        val safKept = "$safRoot/document/primary%3AComics%2FKeptComic"
        val safDeleted = "$safRoot/document/primary%3AComics%2FDeletedComic"

        val smbRoot = "smb://192.168.1.10/Share/Comics/"
        val smbKept = "smb://192.168.1.10/Share/Comics/KeptSmb"
        val smbDeleted = "smb://192.168.1.10/Share/Comics/DeletedSmb"

        val failedRoot = "smb://192.168.1.10/Share/OfflineComics/"
        val offlineComic = "smb://192.168.1.10/Share/OfflineComics/StillThere"

        val result = ScannerViewModel.findMissingComicKeysToPrune(
            existingComicKeys = listOf(safKept, safDeleted, smbKept, smbDeleted, offlineComic),
            successfulRootFolders = listOf(safRoot, smbRoot),
            foundComicKeys = setOf(safKept, smbKept),
            skippedCacheFolders = emptySet(),
            isManualRefresh = true,
        )

        assertEquals(listOf(safDeleted, smbDeleted), result)
    }

    @Test
    fun skipsPruningInsideSkippedSafCacheFoldersDuringAutoScan() {
        val safRoot = "content://com.android.externalstorage.documents/tree/primary%3AComics"
        val skippedParentDoc = "$safRoot/document/primary%3AComics%2FSeriesA"
        val comicInsideSkipped = "$safRoot/document/primary%3AComics%2FSeriesA%2FVol1"
        val comicDeletedOutsideSkipped = "$safRoot/document/primary%3AComics%2FSeriesB"

        val result = ScannerViewModel.findMissingComicKeysToPrune(
            existingComicKeys = listOf(comicInsideSkipped, comicDeletedOutsideSkipped),
            successfulRootFolders = listOf(safRoot),
            foundComicKeys = emptySet(),
            skippedCacheFolders = setOf(skippedParentDoc),
            isManualRefresh = false,
        )

        assertEquals(listOf(comicDeletedOutsideSkipped), result)
    }
}
