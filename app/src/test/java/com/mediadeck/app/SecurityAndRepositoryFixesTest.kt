package com.mediadeck.app

import android.content.Context
import androidx.room.Room
import com.mediadeck.app.data.AppDatabase
import com.mediadeck.app.data.AppRepository
import com.mediadeck.app.data.gallery.GalleryItem
import com.mediadeck.app.data.movie.Movie
import com.mediadeck.app.util.cache.CacheEntryLock
import com.mediadeck.app.util.cache.SimpleDiskLruCache
import com.mediadeck.app.util.media.VideoThumbnailHelper
import com.mediadeck.app.util.smb.SmbContentProvider
import com.mediadeck.app.util.zip.ExtractResult
import com.mediadeck.app.util.zip.PageExtractor
import com.mediadeck.app.util.zip.ZipContentProvider
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SecurityAndRepositoryFixesTest {

    private lateinit var context: Context
    private lateinit var db: AppDatabase
    private lateinit var repository: AppRepository

    @Before
    fun setUp() {
        context = org.robolectric.RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = AppRepository(
            comicDao = db.comicDao(),
            galleryDao = db.galleryDao(),
            settingsDao = db.settingsDao(),
            movieDao = db.movieDao(),
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun zipContentProvider_validatesTraversalSegmentsWithoutBlockingDoubleDotsInFilename() {
        assertTrue(ZipContentProvider.isSafeZipPath("/storage/emulated/0/Comics/vol..1.cbz"))
        assertFalse(ZipContentProvider.isSafeZipPath("/storage/emulated/0/../secret.cbz"))
        assertFalse(ZipContentProvider.isSafeZipPath("..\\secret.cbz"))
        assertFalse(ZipContentProvider.isSafeZipPath(""))
    }

    @Test
    fun smbContentProvider_cacheKeyUsesSha256() {
        val key1 = SmbContentProvider.buildCacheKey("content://com.mediadeck.app.smbprovider/host/share/a.jpg")
        val key2 = SmbContentProvider.buildCacheKey("content://com.mediadeck.app.smbprovider/host/share/b.jpg")
        assertTrue(key1.startsWith("smb_"))
        assertEquals(68, key1.length) // "smb_" + 64 hex chars
        assertNotEquals(key1, key2)
        assertEquals(key1, SmbContentProvider.buildCacheKey("content://com.mediadeck.app.smbprovider/host/share/a.jpg"))
    }

    @Test
    fun appRepository_removesSmbGalleryAndMoviesByFolderUri() = runTest {
        val smbRoot = "smb://192.168.1.50/Media/Album/"
        val otherRoot = "smb://192.168.1.50/Media/Other/"

        repository.insertGalleryItems(
            listOf(
                GalleryItem(
                    uri = "content://com.mediadeck.app.smbprovider/192.168.1.50/Media/Album/Sub/photo1.jpg",
                    name = "photo1",
                    mimeType = "image/jpeg",
                    size = 100L,
                    dateAdded = 1L,
                    folderName = "Sub",
                    folderUri = "smb://192.168.1.50/Media/Album/Sub/",
                ),
                GalleryItem(
                    uri = "content://com.mediadeck.app.smbprovider/192.168.1.50/Media/Other/photo2.jpg",
                    name = "photo2",
                    mimeType = "image/jpeg",
                    size = 100L,
                    dateAdded = 2L,
                    folderName = "Other",
                    folderUri = otherRoot,
                ),
            ),
        )
        repository.insertMovies(
            listOf(
                Movie(
                    title = "clip1",
                    uri = "content://com.mediadeck.app.smbprovider/192.168.1.50/Media/Album/clip1.mp4",
                    size = 500L,
                    dateAdded = 1L,
                    folderName = "Album",
                    folderUri = smbRoot,
                ),
            ),
        )

        val summary = repository.getFolderRemovalSummary(smbRoot)
        assertEquals(2, summary.mediaCount)

        repository.deleteMediaByFolderUri(context, smbRoot)

        val remainingGallery = repository.getAllGalleryItemsDirect()
        val remainingMovies = repository.getAllMoviesDirect()
        assertEquals(1, remainingGallery.size)
        assertEquals("photo2", remainingGallery.first().name)
        assertTrue(remainingMovies.isEmpty())
    }

    @Test
    fun pageExtractor_extractsEntryAndHandlesMissingCases() = runTest {
        val tempDir = File(context.cacheDir, "test_zip_${System.nanoTime()}").apply { mkdirs() }
        val zipFile = File(tempDir, "sample.cbz")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("001.jpg"))
            zos.write(byteArrayOf(1, 2, 3, 4))
            zos.closeEntry()
        }

        val extractor = PageExtractor(SimpleDiskLruCache(tempDir, "pages"), CacheEntryLock())
        val ok = extractor.extractPage(zipFile.absolutePath, "001.jpg")
        assertTrue(ok is ExtractResult.Success)
        assertEquals(4L, (ok as ExtractResult.Success).file.length())

        val notFound = extractor.extractPage(zipFile.absolutePath, "missing.jpg")
        assertTrue(notFound is ExtractResult.NotFound)

        val missingSource = extractor.extractPage(File(tempDir, "nope.cbz").absolutePath, "001.jpg")
        assertTrue(missingSource is ExtractResult.SourceMissing)

        tempDir.deleteRecursively()
    }

    @Test
    fun videoThumbnailHelper_persistsAndClearsPermanentFailureMarkers() {
        val uriA = "content://com.mediadeck.app.smbprovider/192.168.1.50/NAS/Video/broken.ts"
        val uriB = "content://com.mediadeck.app.smbprovider/192.168.1.50/NAS/Video/other.ts"

        VideoThumbnailHelper.markPermanentThumbnailFailure(context, 42L, "movie", uriA)
        assertTrue(VideoThumbnailHelper.hasPermanentThumbnailFailure(context, 42L, "movie", uriA))

        // Survives in-memory cache eviction (cold app restart simulation).
        VideoThumbnailHelper.clearMemoryCache()
        assertTrue(VideoThumbnailHelper.hasPermanentThumbnailFailure(context, 42L, "movie", uriA))

        // Invalidated if a different URI occupies the same ID.
        assertFalse(VideoThumbnailHelper.hasPermanentThumbnailFailure(context, 42L, "movie", uriB))

        // Cleared when thumbnail cache is wiped.
        VideoThumbnailHelper.markPermanentThumbnailFailure(context, 42L, "movie", uriA)
        repository.clearAllThumbnails(context)
        assertFalse(VideoThumbnailHelper.hasPermanentThumbnailFailure(context, 42L, "movie", uriA))
    }
}
