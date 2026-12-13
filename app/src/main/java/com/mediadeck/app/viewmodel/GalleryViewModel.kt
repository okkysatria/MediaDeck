package com.mediadeck.app.viewmodel
import android.content.Context
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mediadeck.app.data.AppRepository
import com.mediadeck.app.data.gallery.GalleryItem
import com.mediadeck.app.data.settings.AppSettings
import com.mediadeck.app.util.media.MediaFolderIdentity
import com.mediadeck.app.util.media.MediaUtils
import com.mediadeck.app.util.media.VideoThumbnailHelper
import com.mediadeck.app.util.scan.MediaProcessingEngine
import dagger.hilt.android.lifecycle.HiltViewModel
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

@OptIn(kotlinx.coroutines.FlowPreview::class)
@HiltViewModel
class GalleryViewModel @Inject constructor(
    private val repository: AppRepository,
) : ViewModel() {
    private val _gallerySearch = MutableStateFlow("")
    val gallerySearch = _gallerySearch.asStateFlow()
    private val _selectedTagsFilter = MutableStateFlow<Set<String>>(emptySet())
    val selectedTagsFilter = _selectedTagsFilter.asStateFlow()
    private val _galleryFavoriteOnlyFilter = MutableStateFlow(value = false)
    val galleryFavoriteOnlyFilter = _galleryFavoriteOnlyFilter.asStateFlow()
    private val _galleryMediaType = MutableStateFlow("all")
    val galleryMediaType = _galleryMediaType.asStateFlow()
    private val _shuffleSeed = MutableStateFlow(kotlin.random.Random.nextInt())
    private val _gallerySort = MutableStateFlow("date_desc")
    val gallerySort = _gallerySort.asStateFlow()
    private val _selectedGalleryIds = MutableStateFlow<Set<Long>>(emptySet())
    val selectedGalleryIds = _selectedGalleryIds.asStateFlow()
    private val _isGalleryMultiSelectMode = MutableStateFlow(value = false)
    val isGalleryMultiSelectMode = _isGalleryMultiSelectMode.asStateFlow()
    private val _isGalleryGroupedByFolder = MutableStateFlow(value = true)
    val isGalleryGroupedByFolder = _isGalleryGroupedByFolder.asStateFlow()
    private val _selectedGalleryFolderName = MutableStateFlow<String?>(null)
    val selectedGalleryFolderName = _selectedGalleryFolderName.asStateFlow()
    private val _scrollIndex = MutableStateFlow(0)
    val scrollIndex = _scrollIndex.asStateFlow()
    private val _scrollOffset = MutableStateFlow(0)
    val scrollOffset = _scrollOffset.asStateFlow()
    private val _scrollToTopEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val scrollToTopEvent = _scrollToTopEvent.asSharedFlow()
    fun requestScrollToTop() {
        _scrollToTopEvent.tryEmit(Unit)
    }
    private val _isSmbOnline = MutableStateFlow(value = true)
    val isSmbOnline = _isSmbOnline.asStateFlow()
    private data class GalleryFilterState(
        val search: String,
        val tags: Set<String>,
        val favoriteOnly: Boolean,
        val mediaType: String,
        val sort: String,
        val shuffleSeed: Int,
        val folderName: String?,
    )
    private val galleryFilterState = combine(
        _gallerySearch,
        _selectedTagsFilter,
        _galleryFavoriteOnlyFilter,
        _galleryMediaType,
        combine(_gallerySort, _shuffleSeed) { sort, seed -> sort to seed },
    ) { search, tags, favorite, mediaType, pair ->
        val (sort, seed) = pair
        GalleryFilterState(search, tags, favorite, mediaType, sort, seed, null)
    }
    private val _isGalleryLoaded = MutableStateFlow(value = false)
    val isGalleryLoaded: StateFlow<Boolean> = _isGalleryLoaded.asStateFlow()
    fun reshuffleFolders() {
        _shuffleSeed.value = MediaUtils.nextShuffleSeed(_shuffleSeed.value)
    }
    private val offlineFilteredGalleryItems: Flow<List<GalleryItem>> = combine(
        repository.allGalleryItems,
        repository.appSettings,
        _isSmbOnline,
    ) { items, settings, smbOnline ->
        if (settings.hideOfflineSmb && !smbOnline) {
            items.filter { !MediaUtils.isSmbUri(it.uri) }
        } else {
            items
        }
    }
    val appSettings: StateFlow<AppSettings> = repository.appSettings
        .stateIn(viewModelScope, SharingStarted.Eagerly, AppSettings())
    val baseFilteredGalleryItems: StateFlow<List<GalleryItem>> = combine(
        offlineFilteredGalleryItems,
        galleryFilterState,
    ) { items, filters ->
        if (items.isEmpty()) return@combine emptyList()
        var list = items
        list = when (filters.mediaType) {
            "photos" -> list.filterNot { it.mimeType.startsWith("video/", ignoreCase = true) }
            "videos" -> list.filter { it.mimeType.startsWith("video/", ignoreCase = true) }
            else -> list
        }
        if (filters.search.isNotEmpty()) {
            list = list.filter {
                it.name.contains(filters.search, ignoreCase = true) ||
                    it.tags.contains(filters.search, ignoreCase = true)
            }
        }
        if (filters.tags.isNotEmpty()) {
            val lowercaseTags = filters.tags.map { it.lowercase() }
            list = list.filter { item ->
                val itemTags = item.tags.split(",").map { it.trim().lowercase() }
                lowercaseTags.all { tag -> itemTags.contains(tag) }
            }
        }
        if (filters.favoriteOnly) {
            list = list.filter { it.isFavorite }
        }
        list = when (filters.sort) {
            "date_desc" -> list.sortedByDescending { it.dateAdded }
            "date_asc" -> list.sortedBy { it.dateAdded }
            "name_asc" -> list.sortedBy { it.name.lowercase() }
            "name_desc" -> list.sortedByDescending { it.name.lowercase() }
            "size_desc" -> list.sortedByDescending { it.size }
            "size_asc" -> list.sortedBy { it.size }
            "random" -> list.sortedBy { MediaUtils.shuffleRank(it.id, filters.shuffleSeed) }
            else -> list.sortedByDescending { it.dateAdded }
        }
        list
    }
        .onEach { _isGalleryLoaded.value = true }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val galleryFolderEntries: StateFlow<List<GalleryFolderEntry>> = combine(
        baseFilteredGalleryItems,
        _gallerySort,
        _shuffleSeed,
    ) { items, sort, seed ->
        buildGalleryFolderEntries(items, sort, seed)
    }
        .flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val filteredGalleryItems: StateFlow<List<GalleryItem>> = combine(
        baseFilteredGalleryItems,
        _selectedGalleryFolderName,
    ) { items, folderName ->
        if (folderName != null) {
            items.filter { MediaFolderIdentity.key(it.folderUri, it.uri) == folderName }
        } else {
            items
        }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val galleryTagCounts: StateFlow<Map<String, Int>> = repository.allGalleryItems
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
    val availableTags: StateFlow<List<String>> = galleryTagCounts
        .map { it.keys.sorted() }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    fun setGallerySearch(query: String) {
        _gallerySearch.value = query
    }
    fun toggleTagFilter(tag: String) {
        val current = _selectedTagsFilter.value.toMutableSet()
        if (current.contains(tag)) {
            current.remove(tag)
        } else {
            current.add(tag)
        }
        _selectedTagsFilter.value = current
    }
    fun selectSingleTagFilter(tag: String) {
        _selectedTagsFilter.value = setOf(tag)
    }
    fun clearTagFilter() {
        _selectedTagsFilter.value = emptySet()
    }
    fun setGalleryFavoriteFilter(enabled: Boolean) {
        if (_galleryFavoriteOnlyFilter.value != enabled) clearGallerySelection()
        _galleryFavoriteOnlyFilter.value = enabled
    }
    fun setGalleryMediaType(type: String) {
        if (_galleryMediaType.value != type) clearGallerySelection()
        _galleryMediaType.value = type
    }
    fun updateGalleryItemDetails(item: GalleryItem, newFolderName: String, newTags: String, width: Int = 0, height: Int = 0) {
        viewModelScope.launch {
            repository.updateGalleryItem(item.copy(
                folderName = newFolderName,
                tags = newTags,
                width = if (width > 0) width else item.width,
                height = if (height > 0) height else item.height
            ))
        }
    }
    fun setGallerySort(sort: String) {
        if (sort == "random") {
            reshuffle()
        }
        if (_gallerySort.value != sort) {
            _gallerySort.value = sort
            viewModelScope.launch {
                repository.updateSettings { it.copy(defaultGallerySort = sort) }
            }
        }
    }
    fun setGalleryGridType(type: String) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(galleryGridType = type) }
        }
    }
    fun setLayoutMode(mode: String) {
        viewModelScope.launch {
            repository.updateSettings { it.copy(layoutMode = mode) }
        }
    }
    fun toggleGalleryFavorite(item: GalleryItem) {
        viewModelScope.launch {
            repository.updateGalleryItem(item.copy(isFavorite = !item.isFavorite))
        }
    }
    fun toggleGallerySelection(id: Long) {
        val current = _selectedGalleryIds.value.toMutableSet()
        if (current.contains(id)) {
            current.remove(id)
        } else {
            current.add(id)
        }
        _selectedGalleryIds.value = current
        if (current.isEmpty()) {
            _isGalleryMultiSelectMode.value = false
        }
    }
    fun startGalleryMultiSelect(initialId: Long? = null) {
        _isGalleryMultiSelectMode.value = true
        _selectedGalleryIds.value = initialId?.let { setOf(it) } ?: emptySet()
    }
    fun clearGallerySelection() {
        _isGalleryMultiSelectMode.value = false
        _selectedGalleryIds.value = emptySet()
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
    fun deleteSelectedGalleryItems(context: Context) {
        viewModelScope.launch(Dispatchers.IO) {
            val all = repository.getAllGalleryItemsDirect()
            val toDeleteIds = _selectedGalleryIds.value
            if (toDeleteIds.isEmpty()) return@launch
            val toDeleteItems = all.filter { toDeleteIds.contains(it.id) }
            toDeleteItems.forEach { item ->
                deletePhysicalFile(context, item.uri)
            }
            repository.deleteGalleryItemsByIds(context, toDeleteItems.map { it.id })
            withContext(Dispatchers.Main) {
                clearGallerySelection()
            }
        }
    }
    fun deleteGalleryItem(context: Context, item: GalleryItem) {
        viewModelScope.launch(Dispatchers.IO) {
            deletePhysicalFile(context, item.uri)
            repository.deleteGalleryItem(context, item)
        }
    }
    fun setGalleryGroupedByFolder(grouped: Boolean) {
        if (_isGalleryGroupedByFolder.value != grouped) clearGallerySelection()
        _isGalleryGroupedByFolder.value = grouped
        if (!grouped) {
            _selectedGalleryFolderName.value = null
        }
    }
    fun setSelectedGalleryFolderName(folder: String?) {
        if (_selectedGalleryFolderName.value != folder) clearGallerySelection()
        _selectedGalleryFolderName.value = folder
    }
    fun resetToExploreRoot() {
        _selectedGalleryFolderName.value = null
        _gallerySearch.value = ""
        _selectedTagsFilter.value = emptySet()
        _galleryFavoriteOnlyFilter.value = false
        clearGallerySelection()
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
            val items = repository.getAllGalleryItemsDirect()
            val candidates = items.asSequence()
                .filter {
                    (!it.hasThumbnail || !VideoThumbnailHelper.hasCachedThumbnail(context, it.id, "gallery")) &&
                        (force || !VideoThumbnailHelper.hasPermanentThumbnailFailure(context, it.id, "gallery", it.uri))
                }
                .map { MediaProcessingEngine.ThumbnailRequest(it.uri, it.id, "gallery") }
                .toList()
            if (candidates.isEmpty()) return@launch
            val queued = MediaProcessingEngine.enqueueMissingThumbnails(
                context = context,
                settings = settings,
                mediaItems = candidates,
            )
            android.util.Log.i("GalleryViewModel", "Queued $queued missing gallery thumbnails")
        }
    }
    fun enqueueFolderThumbnail(context: Context, folderKey: String, covers: List<GalleryItem>) {
        if (covers.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            if (VideoThumbnailHelper.hasCachedFolderThumbnail(context, folderKey)) return@launch
            val settings = repository.getSettingsDirect()
            val mediaItems = covers.take(4).map { item ->
                Triple(item.uri, item.id, "gallery")
            }
            MediaProcessingEngine.enqueueFolderMosaic(
                MediaProcessingEngine.FolderMosaicTask(context, folderKey, mediaItems, settings),
            )
        }
    }
    fun onFolderVisited(context: Context, folderName: String?) {
        if (folderName.isNullOrBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val settings = repository.getSettingsDirect()
            val mediaItems = repository.allGalleryItems.first()
                .asSequence()
                .filter { MediaFolderIdentity.key(it.folderUri, it.uri) == folderName }
                .map { item ->
                    MediaProcessingEngine.ThumbnailRequest(
                        uri = item.uri,
                        mediaId = item.id,
                        variant = "gallery",
                        sortKey = item.name.lowercase(),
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
    fun setScrollPosition(index: Int, offset: Int) {
        _scrollIndex.value = index
        _scrollOffset.value = offset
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
            _gallerySort.value = settings.defaultGallerySort
        }
    }
}

@androidx.compose.runtime.Immutable
data class GalleryFolderEntry(
    val key: String,
    val label: String,
    val sortName: String,
    val count: Int,
    val covers: List<GalleryItem>,
    val latestDate: Long,
    val earliestDate: Long,
    val totalSize: Long,
)

private fun buildGalleryFolderEntries(
    items: List<GalleryItem>,
    sortOption: String,
    shuffleSeed: Int,
): List<GalleryFolderEntry> {
    if (items.isEmpty()) return emptyList()
    val groups = LinkedHashMap<String, MutableList<GalleryItem>>()
    for (media in items) {
        val key = MediaFolderIdentity.key(media.folderUri, media.uri)
        groups.getOrPut(key) { ArrayList() }.add(media)
    }
    val names = HashMap<String, String>(groups.size * 2)
    val nameCounts = HashMap<String, Int>()
    for ((key, list) in groups) {
        val first = list.first()
        val name = MediaFolderIdentity.displayName(
            first.folderUri, first.uri, first.folderName,
        )
        names[key] = name
        nameCounts[name] = (nameCounts[name] ?: 0) + 1
    }
    val entries = ArrayList<GalleryFolderEntry>(groups.size)
    for ((key, list) in groups) {
        val first = list.first()
        val name = names[key].orEmpty()
        val latest = list.maxOf { it.dateAdded }
        val earliest = list.minOf { it.dateAdded }
        val total = list.sumOf { it.size }
        val label = if ((nameCounts[name] ?: 0) > 1) {
            val parent = MediaFolderIdentity.parentDisplayName(first.folderUri, first.uri)
            if (parent != null) "$name ($parent)" else name
        } else name
        entries.add(
            GalleryFolderEntry(
                key = key,
                label = label,
                sortName = name.lowercase(),
                count = list.size,
                covers = list.take(4),
                latestDate = latest,
                earliestDate = earliest,
                totalSize = total,
            )
        )
    }
    return when (sortOption) {
        "date_desc" -> entries.sortedByDescending { it.latestDate }
        "date_asc" -> entries.sortedBy { it.earliestDate }
        "name_desc" -> entries.sortedByDescending { it.sortName }
        "size_desc" -> entries.sortedByDescending { it.totalSize }
        "size_asc" -> entries.sortedBy { it.totalSize }
        "random" -> entries.shuffled(kotlin.random.Random(shuffleSeed))
        else -> entries.sortedBy { it.sortName }
    }
}
