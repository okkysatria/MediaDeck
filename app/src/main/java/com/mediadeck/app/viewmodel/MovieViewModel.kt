package com.mediadeck.app.viewmodel
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.widget.Toast
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mediadeck.app.data.AppRepository
import com.mediadeck.app.data.gallery.GalleryItem
import com.mediadeck.app.data.movie.Movie
import com.mediadeck.app.data.settings.AppSettings
import com.mediadeck.app.util.i18n.translate
import com.mediadeck.app.util.media.MediaFolderIdentity
import com.mediadeck.app.util.media.MediaUtils
import com.mediadeck.app.util.media.VideoThumbnailHelper
import com.mediadeck.app.util.scan.MediaProcessingEngine
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@OptIn(kotlinx.coroutines.FlowPreview::class)
@HiltViewModel
class MovieViewModel @Inject constructor(
    private val repository: AppRepository,
) : ViewModel() {
    private val _movieSearch = MutableStateFlow("")
    val movieSearch = _movieSearch.asStateFlow()
    private val _movieTabFilter = MutableStateFlow("all")
    val movieTabFilter = _movieTabFilter.asStateFlow()
    private val _movieSort = MutableStateFlow("name_asc")
    val movieSort = _movieSort.asStateFlow()
    private val _shuffleSeed = MutableStateFlow(kotlin.random.Random.nextInt())
    private val _movieSelectedTagsFilter = MutableStateFlow<Set<String>>(emptySet())
    val movieSelectedTagsFilter = _movieSelectedTagsFilter.asStateFlow()
    private val _selectedMovieIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedMovieIds = _selectedMovieIds.asStateFlow()
    private val _isMovieMultiSelectMode = MutableStateFlow(value = false)
    val isMovieMultiSelectMode = _isMovieMultiSelectMode.asStateFlow()
    private val _isMovieGroupedByFolder = MutableStateFlow(value = true)
    val isMovieGroupedByFolder = _isMovieGroupedByFolder.asStateFlow()
    private val _selectedMovieFolderName = MutableStateFlow<String?>(null)
    val selectedMovieFolderName = _selectedMovieFolderName.asStateFlow()
    private val _scrollIndex = MutableStateFlow(0)
    val scrollIndex = _scrollIndex.asStateFlow()
    private val _scrollOffset = MutableStateFlow(0)
    val scrollOffset = _scrollOffset.asStateFlow()
    private val _scrollToTopEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val scrollToTopEvent = _scrollToTopEvent.asSharedFlow()
    fun requestScrollToTop() {
        _scrollToTopEvent.tryEmit(Unit)
    }
    val appSettings: StateFlow<AppSettings> = repository.appSettings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    private data class GalleryFilterStateNested(
        val search: String,
        val tab: String,
        val sort: String,
        val tags: Set<String>,
        val shuffleSeed: Int,
        val folderName: String?,
    )
    private val _isSmbOnline = MutableStateFlow(value = true)
    val isSmbOnline = _isSmbOnline.asStateFlow()
    private val _isMoviesLoaded = MutableStateFlow(value = false)
    val isMoviesLoaded: StateFlow<Boolean> = _isMoviesLoaded.asStateFlow()
    fun reshuffleFolders() {
        _shuffleSeed.value = MediaUtils.nextShuffleSeed(_shuffleSeed.value)
    }
    private val offlineFilteredMovies: Flow<List<Movie>> = combine(
        repository.allMovies,
        repository.appSettings,
        _isSmbOnline,
    ) { items, settings, smbOnline ->
        if (settings.hideOfflineSmb && !smbOnline) {
            items.filter { !MediaUtils.isSmbUri(it.uri) }
        } else {
            items
        }
    }
    val baseFilteredMovies: StateFlow<List<Movie>> = combine(
        offlineFilteredMovies,
        combine(
            _movieSearch,
            _movieTabFilter,
            _movieSort,
            combine(_movieSelectedTagsFilter, _shuffleSeed) { tags, seed -> tags to seed }
        ) { search, tab, sort, pair ->
            val (tags, seed) = pair
            GalleryFilterStateNested(search, tab, sort, tags, seed, null)
        }
    ) { items, filters ->
        if (items.isEmpty()) return@combine emptyList()
        val search = filters.search
        val tab = filters.tab
        val sort = filters.sort
        val tags = filters.tags
        val shuffleSeed = filters.shuffleSeed
        var list = items
        if (search.isNotEmpty()) {
            list = list.filter { it.title.contains(search, ignoreCase = true) }
        }
        if (tags.isNotEmpty()) {
            val lowercaseTags = tags.map { it.lowercase() }
            list = list.filter { item ->
                val itemTags = item.tags.split(",").map { it.trim().lowercase() }
                lowercaseTags.all { tag -> itemTags.contains(tag) }
            }
        }
        when (tab) {
            "favorites" -> list = list.filter { it.isFavorite }
            "history" -> list = list.filter { it.lastPlayedPosition > 0 }
        }
        list = if (tab == "history") {
            list.sortedByDescending { it.lastPlayedPosition }
        } else {
            when (sort) {
                "name_asc" -> list.sortedBy { it.title.lowercase() }
                "name_desc" -> list.sortedByDescending { it.title.lowercase() }
                "date_desc" -> list.sortedByDescending { it.dateAdded }
                "date_asc" -> list.sortedBy { it.dateAdded }
                "size_desc" -> list.sortedByDescending { it.size }
                "size_asc" -> list.sortedBy { it.size }
                "random" -> list.sortedBy { MediaUtils.shuffleRank(it.id, shuffleSeed) }
                else -> list.sortedBy { it.title.lowercase() }
            }
        }
        list
    }
        .onEach { _isMoviesLoaded.value = true }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val movieFolderEntries: StateFlow<List<MovieFolderEntry>> = combine(
        baseFilteredMovies,
        _movieSort,
        _shuffleSeed,
    ) { movies, sort, seed ->
        buildMovieFolderEntries(movies, sort, seed)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val filteredMovies: StateFlow<List<Movie>> = combine(
        baseFilteredMovies,
        _selectedMovieFolderName,
        _movieTabFilter,
    ) { list, folderName, tab ->
        if (folderName != null && tab == "all") {
            list.filter { MediaFolderIdentity.key(it.folderUri, it.uri) == folderName }
        } else {
            list
        }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val movieTagCounts: StateFlow<Map<String, Int>> = repository.allMovies
        .debounce(500.milliseconds)
        .map { items ->
            val counts = mutableMapOf<String, Int>()
            items.forEach { item ->
                if (item.tags.isNotEmpty()) {
                    item.tags.split(",").forEach { raw ->
                        val tag = raw.trim()
                        if (tag.isNotEmpty()) {
                            counts[tag] = (counts[tag] ?: 0) + 1
                        }
                    }
                }
            }
            counts
        }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyMap())
    val allMovies: StateFlow<List<Movie>> = repository.allMovies
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val movieAvailableTags: StateFlow<List<String>> = movieTagCounts
        .map { it.keys.sorted() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    private val _activeMovie = MutableStateFlow<Movie?>(null)
    val activeMovie = _activeMovie.asStateFlow()
    private val _isPlayerPlaying = MutableStateFlow(true)
    val isPlayerPlaying = _isPlayerPlaying.asStateFlow()
    private val _isPickingFile = MutableStateFlow(false)
    val isPickingFile = _isPickingFile.asStateFlow()
    private val _isInPipMode = MutableStateFlow(false)
    val isInPipMode = _isInPipMode.asStateFlow()
    private val _downloadProgress = MutableStateFlow<Float?>(null)
    private val _downloadingFileName = MutableStateFlow<String?>(null)
    fun setMovieSearch(query: String) {
        _movieSearch.value = query
    }
    fun setMovieTab(tab: String) {
        if (_movieTabFilter.value != tab) {
            clearMovieSelection()
            if (tab != "all") _selectedMovieFolderName.value = null
        }
        _movieTabFilter.value = tab
    }
    fun setMovieSort(sort: String) {
        setMovieSortInternal(sort)
    }
    private fun setMovieSortInternal(sort: String) {
        if (sort == "random") {
            reshuffle()
        }
        if (_movieSort.value != sort) {
            _movieSort.value = sort
            viewModelScope.launch {
                repository.updateSettings { it.copy(defaultMovieSort = sort) }
            }
        }
    }
    fun setLayoutMode(mode: String) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(layoutMode = mode) }
        }
    }
    fun setMovieGroupedByFolder(grouped: Boolean) {
        if (_isMovieGroupedByFolder.value != grouped) clearMovieSelection()
        _isMovieGroupedByFolder.value = grouped
        if (!grouped) {
            _selectedMovieFolderName.value = null
        }
    }
    fun setSelectedMovieFolderName(folder: String?) {
        if (_selectedMovieFolderName.value != folder) clearMovieSelection()
        _selectedMovieFolderName.value = folder
    }
    fun resetToExploreRoot() {
        _selectedMovieFolderName.value = null
        _movieSearch.value = ""
        _movieSelectedTagsFilter.value = emptySet()
        _movieTabFilter.value = "all"
        clearMovieSelection()
        _scrollIndex.value = 0
        _scrollOffset.value = 0
    }
    @Volatile
    private var lastThumbnailEnqueueTimeMs = 0L

    fun enqueueMissingThumbnails(context: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && (now - lastThumbnailEnqueueTimeMs) < 60_000L) return
        lastThumbnailEnqueueTimeMs = now
        viewModelScope.launch(Dispatchers.IO) {
            val settings = repository.getSettingsDirect()
            val movies = repository.getAllMoviesDirect()
            val candidates = movies.asSequence()
                .filter {
                    (!it.hasThumbnail || !VideoThumbnailHelper.hasCachedThumbnail(context, it.id, "movie")) &&
                        (force || !VideoThumbnailHelper.hasPermanentThumbnailFailure(context, it.id, "movie", it.uri))
                }
                .map { MediaProcessingEngine.ThumbnailRequest(it.uri, it.id, "movie") }
                .toList()
            if (candidates.isEmpty()) return@launch
            val queued = MediaProcessingEngine.enqueueMissingThumbnails(
                context = context,
                settings = settings,
                mediaItems = candidates,
            )
            android.util.Log.i("MovieViewModel", "Queued $queued missing movie thumbnails")
        }
    }
    fun onFolderVisited(context: Context, folderName: String?) {
        if (folderName.isNullOrBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val settings = repository.getSettingsDirect()
            val mediaItems = repository.allMovies.first()
                .asSequence()
                .filter { MediaFolderIdentity.key(it.folderUri, it.uri) == folderName }
                .map { movie ->
                    MediaProcessingEngine.ThumbnailRequest(
                        uri = movie.uri,
                        mediaId = movie.id,
                        variant = "movie",
                        sortKey = movie.title.lowercase(),
                    )
                }
                .toList()
            MediaProcessingEngine.enqueueMissingThumbnails(
                context = context,
                settings = settings,
                mediaItems = mediaItems,
                folderKey = folderName,
            )
        }
    }
    fun enqueueFolderThumbnail(
        context: Context,
        folderKey: String,
        folderName: String?,
        movies: List<Movie>,
    ) {
        if (movies.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (VideoThumbnailHelper.hasCachedFolderThumbnail(context, folderKey, folderName)) return@launch
            val settings = repository.getSettingsDirect()
            val mediaItems = movies.asSequence()
                .sortedBy { it.title.lowercase() }
                .take(4)
                .map { Triple(it.uri, it.id, "movie") }
                .toList()
            if (mediaItems.isNotEmpty()) {
                MediaProcessingEngine.enqueueFolderMosaic(
                    MediaProcessingEngine.FolderMosaicTask(context, folderKey, mediaItems, settings),
                )
            }
        }
    }
    fun setScrollPosition(index: Int, offset: Int) {
        _scrollIndex.value = index
        _scrollOffset.value = offset
    }
    fun toggleMovieFavorite(movie: Movie) {
        viewModelScope.launch {
            repository.updateMovie(movie.copy(isFavorite = !movie.isFavorite))
        }
    }
    fun toggleMovieSelection(id: Long) {
        val current = _selectedMovieIds.value.toMutableSet()
        if (current.contains(id)) {
            current.remove(id)
        } else {
            current.add(id)
        }
        _selectedMovieIds.value = current
        if (current.isEmpty()) {
            _isMovieMultiSelectMode.value = false
        }
    }
    fun startMovieMultiSelect(initialId: Long? = null) {
        _isMovieMultiSelectMode.value = true
        _selectedMovieIds.value = if (initialId != null) setOf(initialId) else emptySet()
    }
    fun clearMovieSelection() {
        _isMovieMultiSelectMode.value = false
        _selectedMovieIds.value = emptySet()
    }
    fun toggleMovieTagFilter(tag: String) {
        val current = _movieSelectedTagsFilter.value.toMutableSet()
        if (current.contains(tag)) {
            current.remove(tag)
        } else {
            current.add(tag)
        }
        _movieSelectedTagsFilter.value = current
    }
    fun clearMovieTagFilter() {
        _movieSelectedTagsFilter.value = emptySet()
    }
    private fun deletePhysicalFile(context: Context, uriString: String) {
        try {
            val uri = uriString.toUri()
            when {
                uri.scheme == "content" -> {
                    val doc = androidx.documentfile.provider.DocumentFile.fromTreeUri(context, uri)
                        ?: androidx.documentfile.provider.DocumentFile.fromSingleUri(context, uri)
                    doc?.delete()
                }
                uri.scheme == "file" -> {
                    File(uri.path ?: return).let { if (it.exists()) it.delete() }
                }
                uriString.startsWith("/") -> {
                    File(uriString).let { if (it.exists()) it.delete() }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
    fun deleteSelectedMovies(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val all = repository.getAllMoviesDirect()
            val toDeleteIds = _selectedMovieIds.value
            val toDeleteItems = all.filter { toDeleteIds.contains(it.id) }
            toDeleteItems.forEach { movie ->
                deletePhysicalFile(context, movie.uri)
                repository.deleteMovie(context, movie)
            }
            withContext(Dispatchers.Main) {
                clearMovieSelection()
            }
        }
    }
    fun deleteMovie(context: Context, movie: Movie) {
        viewModelScope.launch(Dispatchers.IO) {
            deletePhysicalFile(context, movie.uri)
            repository.deleteMovie(context, movie)
        }
    }
    fun clearAllMovieHistory() {
        viewModelScope.launch {
            val all = repository.getAllMoviesDirect()
            val toUpdate = all.filter { it.lastPlayedPosition > 0 }
                .map { it.copy(lastPlayedPosition = 0) }
            if (toUpdate.isNotEmpty()) {
                toUpdate.forEach { repository.updateMovie(it) }
            }
        }
    }
    fun openMovieById(movieId: Long, onNotFound: () -> Unit = {}) {
        viewModelScope.launch(Dispatchers.IO) {
            val movie = repository.getMovieById(movieId)
            withContext(Dispatchers.Main) {
                if (movie != null) {
                    openMovie(movie)
                } else {
                    onNotFound()
                }
            }
        }
    }
    fun openMovie(movie: Movie) {
        _activeMovie.value = movie
        _isPlayerPlaying.value = true
    }
    fun closeMoviePlayer() {
        _activeMovie.value = null
    }
    fun setIsPickingFile(picking: Boolean) {
        _isPickingFile.value = picking
    }
    fun setPlayerPlaying(playing: Boolean) {
        _isPlayerPlaying.value = playing
    }
    fun setInPipMode(value: Boolean) {
        _isInPipMode.value = value
    }
    fun isUriAccessible(context: Context, uri: String?): Boolean {
        return MediaUtils.isUriAccessible(context, uri)
    }
    fun updateMovieSettings(
        movie: Movie,
        position: Long,
        speed: Float,
        subtitleUri: String?,
        audioIdx: Int,
        subIdx: Int,
        orientation: Int,
        zoomMode: Int,
    ) {
        viewModelScope.launch {
            repository.updateMovie(
                movie.copy(
                    lastPlayedPosition = position,
                    playbackSpeed = speed,
                    subtitleUri = subtitleUri,
                    audioTrackIndex = audioIdx,
                    subtitleTrackIndex = subIdx,
                    orientation = orientation,
                    zoomMode = zoomMode,
                )
            )
        }
    }
    fun downloadSmbFile(context: Context, uriString: String, title: String) {
        val appContext = context.applicationContext
        viewModelScope.launch(Dispatchers.IO) {
            _downloadingFileName.value = title
            _downloadProgress.value = 0f
            val settings = repository.getSettingsDirect()
            var localFile: File? = null
            try {
                val smbFile = VideoThumbnailHelper.getSmbFileForUri(appContext, uriString, settings)
                if (smbFile == null) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, translate(settings.language, "Failed to connect to SMB server", "Gagal menyambungkan ke server SMB"), Toast.LENGTH_LONG).show()
                    }
                    _downloadProgress.value = null
                    _downloadingFileName.value = null
                    return@launch
                }
                val downloadDir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "MediaDeck")
                if (!downloadDir.exists()) {
                    downloadDir.mkdirs()
                }
                val cleanFileName = title.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val extension = if (uriString.contains(".mp4", true)) "mp4"
                else if (uriString.contains(".mkv", true)) "mkv"
                else if (uriString.contains(".jpg", true) || uriString.contains(".jpeg", true)) "jpg"
                else if (uriString.contains(".png", true)) "png"
                else "bin"
                var finalFile = File(downloadDir, "$cleanFileName.$extension")
                var counter = 1
                while (finalFile.exists()) {
                    finalFile = File(downloadDir, "${cleanFileName}_$counter.$extension")
                    counter++
                }
                localFile = finalFile
                val fileLength = smbFile.length()
                var bytesCopied = 0L
                val buffer = ByteArray(1024 * 64)
                smbFile.getInputStream().use { input ->
                    FileOutputStream(finalFile).use { output ->
                        var bytes = input.read(buffer)
                        while (bytes >= 0) {
                            if (!isActive) throw CancellationException("Download cancelled")
                            output.write(buffer, 0, bytes)
                            bytesCopied += bytes
                            if (fileLength > 0L) {
                                _downloadProgress.value = bytesCopied.toFloat() / fileLength.toFloat()
                            }
                            bytes = input.read(buffer)
                        }
                    }
                }
                val localUri = Uri.fromFile(finalFile).toString()
                MediaScannerConnection.scanFile(appContext, arrayOf(finalFile.absolutePath), null, null)
                if ((extension == "mp4" || extension == "mkv")) {
                    val newMovie = Movie(
                        title = title,
                        uri = localUri,
                        size = finalFile.length(),
                        folderName = "Downloads",
                        dateAdded = System.currentTimeMillis(),
                    )
                    repository.insertMovies(listOf(newMovie))
                } else if (extension == "jpg" || extension == "png") {
                    val newItem = GalleryItem(
                        uri = localUri,
                        name = title,
                        mimeType = if (extension == "png") "image/png" else "image/jpeg",
                        size = finalFile.length(),
                        dateAdded = System.currentTimeMillis(),
                        folderName = "Downloads",
                    )
                    repository.insertGalleryItems(listOf(newItem))
                }
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, translate(settings.language, "Download completed: $title", "Selesai mengunduh: $title"), Toast.LENGTH_LONG).show()
                }
            } catch (e: Exception) {
                e.printStackTrace()
                localFile?.delete()
                withContext(Dispatchers.Main) {
                    Toast.makeText(appContext, translate(settings.language, "Download failed: ${e.message}", "Gagal mengunduh: ${e.message}"), Toast.LENGTH_LONG).show()
                }
            } finally {
                _downloadProgress.value = null
                _downloadingFileName.value = null
            }
        }
    }
    fun setSmbOnline(online: Boolean) {
        _isSmbOnline.value = online
    }
    fun reshuffle() {
        reshuffleFolders()
    }
    init {
        viewModelScope.launch {
            val settings = repository.getSettingsDirect()
            _movieSort.value = settings.defaultMovieSort
        }
    }
}

@androidx.compose.runtime.Immutable
data class MovieFolderEntry(
    val key: String,
    val label: String,
    val movies: List<Movie>,
)

private fun buildMovieFolderEntries(
    movies: List<Movie>,
    sortOption: String,
    shuffleSeed: Int,
): List<MovieFolderEntry> {
    if (movies.isEmpty()) return emptyList()
    val grouped = movies.groupBy { MediaFolderIdentity.key(it.folderUri, it.uri) }
    val folderNames = grouped.mapValues { (_, folderMovies) ->
        val first = folderMovies.firstOrNull()
        MediaFolderIdentity.displayName(
            first?.folderUri.orEmpty(), first?.uri.orEmpty(), first?.folderName.orEmpty(),
        )
    }
    val keys = grouped.keys.toList()
    val sortedKeys = when (sortOption) {
        "date_desc" -> keys.sortedByDescending { key -> grouped[key].orEmpty().maxOfOrNull { it.dateAdded } ?: 0L }
        "date_asc" -> keys.sortedBy { key -> grouped[key].orEmpty().minOfOrNull { it.dateAdded } ?: Long.MAX_VALUE }
        "name_desc" -> keys.sortedByDescending { folderNames[it].orEmpty().lowercase() }
        "size_desc" -> keys.sortedByDescending { key -> grouped[key].orEmpty().sumOf { it.size } }
        "size_asc" -> keys.sortedBy { key -> grouped[key].orEmpty().sumOf { it.size } }
        "random" -> keys.shuffled(kotlin.random.Random(shuffleSeed))
        else -> keys.sortedBy { folderNames[it].orEmpty().lowercase() }
    }
    val folderNameCounts = folderNames.values.groupingBy { it }.eachCount()
    return sortedKeys.map { folder ->
        val folderMovies = grouped[folder].orEmpty()
        val first = folderMovies.firstOrNull()
        val displayName = folderNames[folder] ?: "Folder"
        val duplicateName = (folderNameCounts[displayName] ?: 0) > 1
        val parentName = MediaFolderIdentity.parentDisplayName(
            first?.folderUri.orEmpty(), first?.uri.orEmpty(),
        )
        val folderLabel = if (duplicateName && parentName != null) "$displayName ($parentName)" else displayName
        MovieFolderEntry(
            key = folder,
            label = folderLabel,
            movies = folderMovies,
        )
    }
}
