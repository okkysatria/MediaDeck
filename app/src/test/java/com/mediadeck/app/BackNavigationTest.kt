package com.mediadeck.app

import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.runtime.CompositionLocalProvider
import androidx.media3.common.util.UnstableApi
import androidx.room.Room
import com.mediadeck.app.data.AppDatabase
import com.mediadeck.app.data.AppRepository
import com.mediadeck.app.data.movie.Movie
import com.mediadeck.app.ui.navigation.AppNavigationLayout
import com.mediadeck.app.ui.navigation.Routes
import com.mediadeck.app.ui.theme.MediaDeckTheme
import com.mediadeck.app.util.i18n.LocalLanguage
import com.mediadeck.app.util.media.MediaFolderIdentity
import com.mediadeck.app.util.smb.SmbCredentialStore
import com.mediadeck.app.viewmodel.ComicViewModel
import com.mediadeck.app.viewmodel.GalleryViewModel
import com.mediadeck.app.viewmodel.MovieViewModel
import com.mediadeck.app.viewmodel.ScannerViewModel
import com.mediadeck.app.viewmodel.SettingsViewModel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BackNavigationTest {
    private lateinit var db: AppDatabase

    @Before
    fun setup() {
        val appContext = org.robolectric.RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(appContext, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun teardown() {
        db.close()
    }

    @OptIn(UnstableApi::class)
    @Test
    fun backPressInsideMovieFolderExitsFolderWithoutFinishingActivity() {
        val actionFolderUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FAction"
        val comedyFolderUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FComedy"
        val movieUri = "$actionFolderUri%2Fvideo1.mp4"
        val expectedFolderKey = MediaFolderIdentity.key(actionFolderUri, movieUri)
        val movies = (1..25).map { index ->
            val inAction = index <= 15
            val folderUri = if (inAction) actionFolderUri else comedyFolderUri
            val folderName = if (inAction) "Action" else "Comedy"
            val itemUri = "$folderUri%2Fvideo$index.mp4"
            Movie(
                title = "Video $index",
                uri = itemUri,
                folderName = folderName,
                folderUri = folderUri,
                size = 1024L * index,
                duration = 60_000L,
            )
        }
        runBlocking {
            db.movieDao().insertMovies(movies)
        }

        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val activity = controller.get()
        val appContext = activity.applicationContext
        val repository = AppRepository(
            comicDao = db.comicDao(),
            galleryDao = db.galleryDao(),
            settingsDao = db.settingsDao(),
            movieDao = db.movieDao(),
        )
        val comicViewModel = ComicViewModel(repository)
        val galleryViewModel = GalleryViewModel(repository)
        val movieViewModel = MovieViewModel(repository)
        val settingsViewModel = SettingsViewModel(repository, appContext, SmbCredentialStore(appContext))
        val scannerViewModel = ScannerViewModel(appContext, repository)

        activity.setContent {
            CompositionLocalProvider(LocalLanguage provides "en") {
                MediaDeckTheme(themeName = "dark") {
                    AppNavigationLayout(
                        comicViewModel = comicViewModel,
                        galleryViewModel = galleryViewModel,
                        movieViewModel = movieViewModel,
                        settingsViewModel = settingsViewModel,
                        scannerViewModel = scannerViewModel,
                    )
                }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        scannerViewModel.requestNavigation(Routes.MOVIES)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, movieViewModel.movieFolderEntries.value.size)

        movieViewModel.setSelectedMovieFolderName(expectedFolderKey)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(expectedFolderKey, movieViewModel.selectedMovieFolderName.value)
        assertEquals(2, movieViewModel.movieFolderEntries.value.size)
        assertEquals(25, movieViewModel.baseFilteredMovies.value.size)

        activity.onBackPressedDispatcher.onBackPressed()
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        assertNull(movieViewModel.selectedMovieFolderName.value)
        assertEquals(2, movieViewModel.movieFolderEntries.value.size)
        assertFalse(activity.isFinishing)

        activity.onBackPressedDispatcher.onBackPressed()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(activity.isFinishing)
    }

    @Test
    fun randomSortPreservesItemsAfterClearingFilterAndReshuffles() {
        val folderUri = "content://com.android.externalstorage.documents/tree/primary%3AMovies/document/primary%3AMovies%2FAction"
        val movies = (1..20).map { index ->
            Movie(
                id = index.toLong(),
                title = "Movie $index",
                uri = "$folderUri%2Fmovie$index.mp4",
                folderName = "Action",
                folderUri = folderUri,
                size = 1024L * index,
            )
        }
        runBlocking {
            db.movieDao().insertMovies(movies)
        }
        val repository = AppRepository(
            comicDao = db.comicDao(),
            galleryDao = db.galleryDao(),
            settingsDao = db.settingsDao(),
            movieDao = db.movieDao(),
        )
        val movieViewModel = MovieViewModel(repository)

        movieViewModel.setMovieSearch("Movie 1")
        movieViewModel.setMovieSort("random")
        val deadline = System.currentTimeMillis() + 3000L
        while (movieViewModel.baseFilteredMovies.value.isEmpty() && System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertTrue(movieViewModel.baseFilteredMovies.value.size in 1..11)

        movieViewModel.setMovieSearch("")
        val deadlineAll = System.currentTimeMillis() + 3000L
        while (movieViewModel.baseFilteredMovies.value.size < 20 && System.currentTimeMillis() < deadlineAll) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(20, movieViewModel.baseFilteredMovies.value.size)

        runBlocking {
            db.movieDao().insertMovies(
                listOf(
                    Movie(
                        id = 21L,
                        title = "Movie 21",
                        uri = "$folderUri%2Fmovie21.mp4",
                        folderName = "Action",
                        folderUri = folderUri,
                        size = 1024L * 21,
                    )
                )
            )
        }
        val deadlineAdded = System.currentTimeMillis() + 3000L
        while (movieViewModel.baseFilteredMovies.value.size < 21 && System.currentTimeMillis() < deadlineAdded) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertEquals(21, movieViewModel.baseFilteredMovies.value.size)

        val orderBefore = movieViewModel.baseFilteredMovies.value.map { it.id }
        movieViewModel.setMovieSort("random")
        val deadlineReshuffle = System.currentTimeMillis() + 3000L
        while (movieViewModel.baseFilteredMovies.value.map { it.id } == orderBefore && System.currentTimeMillis() < deadlineReshuffle) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        val orderAfter = movieViewModel.baseFilteredMovies.value.map { it.id }
        assertTrue(orderBefore != orderAfter)
    }
}
