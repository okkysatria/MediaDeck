package com.mediadeck.app.util.media
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import androidx.core.graphics.createBitmap
import androidx.core.graphics.scale
import androidx.core.graphics.withClip
import androidx.core.net.toUri
import com.mediadeck.app.BuildConfig
import com.mediadeck.app.data.settings.AppSettings
import com.mediadeck.app.util.cache.CacheEntryLock
import com.mediadeck.app.util.smb.SmbConnectionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.codelibs.jcifs.smb.SmbRandomAccess
import org.codelibs.jcifs.smb.impl.SmbFile
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

object VideoThumbnailHelper {
    private const val MAX_THUMB_DIMENSION = 640
    private const val EXPLORE_THUMB_DIMENSION = MAX_THUMB_DIMENSION
    const val THUMBNAIL_JPEG_QUALITY = 78
    private val entryLock = CacheEntryLock()
    private val verifiedThumbnailSizes = ConcurrentHashMap<String, Long>()
    private val failedThumbnailSignatures = ConcurrentHashMap<String, String>()
    private val thumbnailGenerationVersions = ConcurrentHashMap<String, MutableStateFlow<Long>>()
    private val thumbnailProcessingStates = ConcurrentHashMap<String, MutableStateFlow<Boolean>>()
    private val folderThumbnailProcessingStates = ConcurrentHashMap<String, MutableStateFlow<Boolean>>()
    fun folderThumbnailProcessingState(folderKey: String): StateFlow<Boolean> =
        folderThumbnailProcessingStates.computeIfAbsent(folderKey) { MutableStateFlow(false) }.asStateFlow()
    fun setFolderThumbnailProcessing(folderKey: String, processing: Boolean) {
        folderThumbnailProcessingStates.computeIfAbsent(folderKey) { MutableStateFlow(false) }.value = processing
    }
    fun thumbnailProcessingState(mediaId: Long, variant: String = "explore"): StateFlow<Boolean> =
        thumbnailProcessingStates.computeIfAbsent("$variant:$mediaId") { MutableStateFlow(false) }.asStateFlow()
    fun setThumbnailProcessing(mediaId: Long, variant: String, processing: Boolean) {
        thumbnailProcessingStates.computeIfAbsent("$variant:$mediaId") { MutableStateFlow(false) }.value = processing
    }
    fun mediaThumbnailVersion(mediaId: Long, variant: String = "explore"): StateFlow<Long> =
        versionFlow("media:$variant:$mediaId").asStateFlow()
    fun folderThumbnailVersion(folderKey: String): StateFlow<Long> = versionFlow("folder:$folderKey").asStateFlow()
    fun notifyThumbnailReady(mediaId: Long, variant: String = "explore") {
        thumbnailGenerationVersions["media:$variant:$mediaId"]?.let { it.value += 1L }
    }
    fun notifyFolderThumbnailReady(folderKey: String) {
        thumbnailGenerationVersions["folder:$folderKey"]?.let { it.value += 1L }
    }
    private fun versionFlow(key: String): MutableStateFlow<Long> =
        thumbnailGenerationVersions.computeIfAbsent(key) { MutableStateFlow(0L) }
    private val memoryCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 10).toInt().coerceAtLeast(8 * 1024 * 1024),
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val localImageSemaphore = Semaphore(3)
    private val localVideoSemaphore = Semaphore(2)
    private val smbSemaphore = Semaphore(2)
    private fun downscaleBitmap(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        if ((w <= MAX_THUMB_DIMENSION && h <= MAX_THUMB_DIMENSION) || w <= 0 || h <= 0) return src
        val scale = MAX_THUMB_DIMENSION.toFloat() / maxOf(w, h)
        val newW = (w * scale).toInt().coerceAtLeast(1)
        val newH = (h * scale).toInt().coerceAtLeast(1)
        return try {
            val scaled = src.scale(newW, newH, filter = true)
            if (scaled !== src) src.recycle()
            scaled
        } catch (_: Exception) {
            src
        }
    }
    fun getCacheFilename(mediaId: Long, variant: String = "explore"): String =
        if (variant == "explore") "vthumb_v2_$mediaId.jpg" else "vthumb_v3_${variant}_$mediaId.jpg"
    fun getFailureMarkerFilename(mediaId: Long, variant: String = "explore"): String =
        "vthumb_fail_${variant}_$mediaId.flag"
    private fun failedSignature(uriString: String): String = uriString.hashCode().toString()
    fun hasPermanentThumbnailFailure(
        context: Context,
        mediaId: Long,
        variant: String = "explore",
        uriString: String,
    ): Boolean {
        if (mediaId <= 0L || uriString.isBlank()) return false
        val cacheKey = "$variant:$mediaId"
        val expected = failedSignature(uriString)
        if (failedThumbnailSignatures[cacheKey] == expected) return true
        val file = File(context.filesDir, "thumbnails/${getFailureMarkerFilename(mediaId, variant)}")
        if (!file.isFile) return false
        val stored = runCatching { file.readText().trim() }.getOrNull()
        return if (stored == expected) {
            failedThumbnailSignatures[cacheKey] = expected
            true
        } else {
            failedThumbnailSignatures.remove(cacheKey)
            file.delete()
            false
        }
    }
    fun markPermanentThumbnailFailure(
        context: Context,
        mediaId: Long,
        variant: String = "explore",
        uriString: String,
    ) {
        if (mediaId <= 0L || uriString.isBlank()) return
        val cacheKey = "$variant:$mediaId"
        val signature = failedSignature(uriString)
        failedThumbnailSignatures[cacheKey] = signature
        runCatching {
            val file = File(getThumbnailFolder(context), getFailureMarkerFilename(mediaId, variant))
            file.writeText(signature)
        }
    }
    fun clearPermanentThumbnailFailure(context: Context, mediaId: Long, variant: String = "explore") {
        if (mediaId <= 0L) return
        failedThumbnailSignatures.remove("$variant:$mediaId")
        runCatching {
            File(context.filesDir, "thumbnails/${getFailureMarkerFilename(mediaId, variant)}").delete()
        }
    }
    fun getFolderCacheFilename(folderName: String): String {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(folderName.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
        return "fthumb_v1_$hash.jpg"
    }
    fun getLegacyFolderCacheFilename(folderName: String): String {
        val hash = (folderName.hashCode() and 0x7FFFFFFF).toString()
        return "fthumb_v1_$hash.jpg"
    }
    fun hasCachedThumbnail(context: Context, mediaId: Long, variant: String = "explore"): Boolean {
        if (mediaId <= 0L) return false
        val file = File(context.filesDir, "thumbnails/${getCacheFilename(mediaId, variant)}")
        if (!file.isFile) return false
        val length = file.length()
        if (length <= 0L) return false
        val cacheKey = "$variant:$mediaId"
        if (verifiedThumbnailSizes[cacheKey] == length) return true
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, options)
        val isValid = options.outWidth > 0 && options.outHeight > 0
        if (isValid) {
            verifiedThumbnailSizes[cacheKey] = length
        } else {
            verifiedThumbnailSizes.remove(cacheKey)
            file.delete()
        }
        return isValid
    }
    fun hasCachedFolderThumbnail(context: Context, folderKey: String, legacyFolderName: String? = null): Boolean {
        val folder = File(context.filesDir, "thumbnails")
        val candidates = buildList {
            add(File(folder, getFolderCacheFilename(folderKey)))
            if (!legacyFolderName.isNullOrBlank()) add(File(folder, getLegacyFolderCacheFilename(legacyFolderName)))
        }
        return candidates.any { file ->
            if (!file.isFile || file.length() <= 0L) return@any false
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            val valid = options.outWidth > 0 && options.outHeight > 0
            if (!valid) file.delete()
            valid
        }
    }
    fun clearMemoryCache() {
        memoryCache.evictAll()
        verifiedThumbnailSizes.clear()
        failedThumbnailSignatures.clear()
    }
    fun createFolderMosaic(bitmaps: List<Bitmap>, dimension: Int = EXPLORE_THUMB_DIMENSION): Bitmap {
        val result = createBitmap(dimension, dimension)
        val canvas = Canvas(result)
        val half = dimension / 2
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawColor(Color.DKGRAY)
        bitmaps.take(4).forEachIndexed { index, bitmap ->
            val left = (index % 2) * half
            val top = (index / 2) * half
            val bW = bitmap.width
            val bH = bitmap.height
            val scale = maxOf(half.toFloat() / bW, half.toFloat() / bH)
            val scaledW = (bW * scale).toInt()
            val scaledH = (bH * scale).toInt()
            val dx = (half - scaledW) / 2
            val dy = (half - scaledH) / 2
            val dst = Rect(left + dx, top + dy, left + dx + scaledW, top + dy + scaledH)
            canvas.withClip(left, top, left + half, top + half) {
                drawBitmap(bitmap, null, dst, paint)
            }
        }
        return result
    }
    private fun decodeThumbnailFile(file: File): Bitmap? {
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, options)
            options.apply {
                inJustDecodeBounds = false
                inSampleSize = calculateInSampleSize(outWidth, outHeight)
            }
            BitmapFactory.decodeFile(file.absolutePath, options)
        } catch (_: Exception) {
            null
        }
    }
    private fun getThumbnailFolder(context: Context): File {
        val folder = File(context.filesDir, "thumbnails")
        if (!folder.exists()) folder.mkdirs()
        return folder
    }
    suspend fun loadThumbnail(
        context: Context,
        uriString: String,
        mediaId: Long,
        settings: AppSettings? = null,
        variant: String = "explore",
        durationMs: Long = 0L,
        onVideoMetadata: ((durationMs: Long, width: Int, height: Int) -> Unit)? = null,
        onImageMetadata: ((width: Int, height: Int) -> Unit)? = null,
    ): Bitmap? = withContext(Dispatchers.IO) {
        val cacheKey = "v3|$variant|$mediaId"
        memoryCache.get(cacheKey)?.let { return@withContext it }
        val cacheFilename = getCacheFilename(mediaId, variant)
        val thumbFolder = getThumbnailFolder(context)
        val cacheFile = File(thumbFolder, cacheFilename)
        if (cacheFile.exists() && cacheFile.length() > 0L) {
            val bmp = decodeThumbnailFile(cacheFile)
            if (bmp != null) {
                memoryCache.put(cacheKey, bmp)
                return@withContext bmp
            } else {
                cacheFile.delete()
            }
        }
        return@withContext entryLock.withLock(cacheFilename) {
            memoryCache.get(cacheKey)?.let { return@withLock it }
            if (cacheFile.exists() && cacheFile.length() > 0L) {
                decodeThumbnailFile(cacheFile)?.let {
                    memoryCache.put(cacheKey, it)
                    return@withLock it
                }
            }
            val isSmb = MediaUtils.isSmbUri(uriString)
            val isImage = MediaUtils.isImageMime(context.contentResolver.getType(uriString.toUri())) ||
                MediaUtils.isImageExt(MediaUtils.getFileExt(uriString))
            val generationSemaphore = when {
                isSmb -> smbSemaphore
                isImage -> localImageSemaphore
                else -> localVideoSemaphore
            }
            generationSemaphore.withPermit {
                yield()
                val generatedRaw = if (isImage) {
                    generateImageThumbnail(context, uriString, isSmb, settings, onImageMetadata)
                } else {
                    generateVideoThumbnail(context, uriString, isSmb, settings, durationMs, onVideoMetadata)
                }
                val generatedBmp = generatedRaw?.let(::downscaleBitmap)
                if (generatedBmp != null) {
                    val tempFile = File(thumbFolder, "$cacheFilename.tmp")
                    var saved = false
                    val saveStartedAt = SystemClock.elapsedRealtime()
                    try {
                        FileOutputStream(tempFile).use { out ->
                            if (!generatedBmp.compress(Bitmap.CompressFormat.JPEG, THUMBNAIL_JPEG_QUALITY, out)) {
                                throw IOException("Gagal mengompres thumbnail")
                            }
                        }
                        if (cacheFile.exists() && !cacheFile.delete()) {
                            throw IOException("Gagal mengganti thumbnail lama")
                        }
                        if (!tempFile.renameTo(cacheFile)) {
                            throw IOException("Gagal memindahkan thumbnail sementara")
                        }
                        saved = cacheFile.isFile && cacheFile.length() > 0L
                        if (!saved) throw IOException("File thumbnail kosong")
                    } catch (e: Exception) {
                        Log.e("VideoThumbnailHelper", "Gagal menyimpan thumbnail $uriString", e)
                    } finally {
                        if (tempFile.exists()) tempFile.delete()
                        if (isSmb) logSmbStage("compress+save", saveStartedAt)
                    }
                    if (saved) {
                        clearPermanentThumbnailFailure(context, mediaId, variant)
                        memoryCache.put(cacheKey, generatedBmp)
                        notifyThumbnailReady(mediaId, variant)
                    } else {
                        generatedBmp.recycle()
                        throw IOException("Thumbnail file could not be persisted")
                    }
                }
                generatedBmp
            }
        }
    }
    private suspend fun generateImageThumbnail(
        context: Context,
        uriString: String,
        isSmb: Boolean,
        settings: AppSettings?,
        onImageMetadata: ((width: Int, height: Int) -> Unit)?,
    ): Bitmap? {
        val bmp = try {
            if (isSmb) {
                val smbUrl = MediaUtils.getSmbUrlFromUri(uriString) ?: return null
                val fileStartedAt = SystemClock.elapsedRealtime()
                val smbFile = try {
                    SmbConnectionManager.getSmbFile(context, smbUrl, settings)
                } finally {
                    logSmbStage("image getSmbFile", fileStartedAt)
                }
                var smbBytes = 0L
                val decodeStartedAt = SystemClock.elapsedRealtime()
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                smbFile.getInputStream().use { raw ->
                    BufferedInputStream(countingInputStream(raw) { smbBytes += it }, 1 shl 20).use {
                        BitmapFactory.decodeStream(it, null, options)
                    }
                }
                if (options.outWidth > 0 && options.outHeight > 0) onImageMetadata?.invoke(options.outWidth, options.outHeight)
                options.apply {
                    inJustDecodeBounds = false
                    inSampleSize = calculateInSampleSize(outWidth, outHeight)
                }
                val decodedBmp = smbFile.getInputStream().use { raw ->
                    BufferedInputStream(countingInputStream(raw) { smbBytes += it }, 1 shl 20).use {
                        BitmapFactory.decodeStream(it, null, options)
                    }
                }
                logSmbStage("image bounds+decode", decodeStartedAt)
                if (BuildConfig.DEBUG) Log.d(TAG, "SMB image I/O uri=$uriString bytes=$smbBytes")
                decodedBmp
            } else {
                val uri = uriString.toUri()
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    BufferedInputStream(raw, 1 shl 20).use { inputStream ->
                        BitmapFactory.decodeStream(inputStream, null, options)
                    }
                }
                if (options.outWidth > 0 && options.outHeight > 0) onImageMetadata?.invoke(options.outWidth, options.outHeight)
                options.apply {
                    inJustDecodeBounds = false
                    inSampleSize = calculateInSampleSize(outWidth, outHeight)
                }
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    BufferedInputStream(raw, 1 shl 20).use { inputStream ->
                        BitmapFactory.decodeStream(inputStream, null, options)
                    }
                }
            }
        } catch (e: Exception) {
            throw e
        } ?: return null
        return downscaleBitmap(bmp)
    }
    private fun isMpegTsFormat(uriString: String): Boolean {
        val ext = MediaUtils.getFileExt(uriString).lowercase()
        return ext == "ts" || ext == "m2ts" || ext == "mts"
    }

    private class ByteArrayMediaDataSource(private val data: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0L || size < 0 || offset !in 0..(buffer.size - size)) {
                throw IndexOutOfBoundsException("Invalid in-memory read range")
            }
            if (size == 0) return 0
            if (position >= data.size) return -1
            val bytesToCopy = minOf(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, bytesToCopy)
            return bytesToCopy
        }

        override fun getSize(): Long = data.size.toLong()
        override fun close() {}
    }

    private fun extractMiddleSliceFrameTs(smbFile: SmbFile, fileSize: Long): Bitmap? {
        if (fileSize <= 8 * 1024 * 1024L) return null
        val targetOffset = ((fileSize * 0.45).toLong() / 188L) * 188L
        val chunkSize = minOf(4 * 1024 * 1024L, fileSize - targetOffset).toInt()
        if (chunkSize <= 188) return null

        val rawChunk = ByteArray(chunkSize)
        val readStartedAt = SystemClock.elapsedRealtime()
        try {
            smbFile.openRandomAccess("r").use { raf ->
                raf.seek(targetOffset)
                var totalRead = 0
                while (totalRead < chunkSize) {
                    val read = raf.read(rawChunk, totalRead, chunkSize - totalRead)
                    if (read < 0) break
                    if (read == 0) break
                    totalRead += read
                }
                if (totalRead < 256 * 1024) return null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal membaca middle slice SMB untuk .ts: ${e.message}")
            return null
        }
        logSmbStage("read TS middle 4MB chunk", readStartedAt)

        var syncOffset = 0
        while (syncOffset < 188 && syncOffset + 376 < rawChunk.size) {
            if (rawChunk[syncOffset] == 0x47.toByte() &&
                rawChunk[syncOffset + 188] == 0x47.toByte() &&
                rawChunk[syncOffset + 376] == 0x47.toByte()) {
                break
            }
            syncOffset++
        }
        if (syncOffset >= 188) syncOffset = 0

        val alignedData = if (syncOffset > 0) {
            rawChunk.copyOfRange(syncOffset, rawChunk.size)
        } else {
            rawChunk
        }

        val sliceRetriever = MediaMetadataRetriever()
        val decodeStartedAt = SystemClock.elapsedRealtime()
        return try {
            sliceRetriever.setDataSource(ByteArrayMediaDataSource(alignedData))
            val bmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                sliceRetriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_THUMB_DIMENSION,
                    MAX_THUMB_DIMENSION,
                ) ?: sliceRetriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_PREVIOUS_SYNC,
                    MAX_THUMB_DIMENSION,
                    MAX_THUMB_DIMENSION,
                ) ?: sliceRetriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_NEXT_SYNC,
                    MAX_THUMB_DIMENSION,
                    MAX_THUMB_DIMENSION,
                ) ?: sliceRetriever.getFrameAtTime(-1L)
            } else {
                sliceRetriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: sliceRetriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_PREVIOUS_SYNC)
                    ?: sliceRetriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_NEXT_SYNC)
                    ?: sliceRetriever.getFrameAtTime(-1L)
            }
            logSmbStage("decode TS middle slice frame", decodeStartedAt)
            bmp
        } catch (e: Exception) {
            Log.w(TAG, "Gagal decode TS middle slice frame: ${e.message}")
            null
        } finally {
            try { sliceRetriever.release() } catch (_: Exception) {}
        }
    }

    private suspend fun generateVideoThumbnail(
        context: Context,
        uriString: String,
        isSmb: Boolean,
        settings: AppSettings?,
        durationMs: Long = 0L,
        onVideoMetadata: ((durationMs: Long, width: Int, height: Int) -> Unit)? = null,
    ): Bitmap? {
        val retriever = MediaMetadataRetriever()
        try {
            return if (isSmb) {
                val smbUrl = MediaUtils.getSmbUrlFromUri(uriString) ?: return null
                val fileStartedAt = SystemClock.elapsedRealtime()
                val smbFile = try {
                    SmbConnectionManager.getSmbFile(context, smbUrl, settings)
                } finally {
                    logSmbStage("video getSmbFile", fileStartedAt)
                }
                val sourceStartedAt = SystemClock.elapsedRealtime()
                val smbSource = try {
                    SmbMediaDataSource(smbFile, SmbConnectionManager.openRandomAccess(smbFile))
                } finally {
                    logSmbStage("video open random-access source", sourceStartedAt)
                }
                smbSource.use { source ->
                    try {
                        val setDataSourceStartedAt = SystemClock.elapsedRealtime()
                        try {
                            retriever.setDataSource(source)
                        } finally {
                            logSmbStage("video setDataSource", setDataSourceStartedAt)
                        }
                        val metadataStartedAt = SystemClock.elapsedRealtime()
                        val finalDurationUs = try {
                            readVideoMetadata(retriever, durationMs, onVideoMetadata)
                        } finally {
                            logSmbStage("video read metadata", metadataStartedAt)
                        }
                        val frameStartedAt = SystemClock.elapsedRealtime()
                        val frame = try {
                            if (isMpegTsFormat(uriString)) {
                                extractMiddleSliceFrameTs(smbFile, smbSource.getSize())
                                    ?: extractFrame(retriever, 0L)
                            } else {
                                extractFrame(retriever, finalDurationUs)
                            }
                        } finally {
                            logSmbStage("video getScaledFrameAtTime", frameStartedAt)
                        }
                        frame
                    } finally {
                        if (BuildConfig.DEBUG) Log.d(TAG, source.ioSummary(uriString))
                    }
                }
            } else {
                val uri = uriString.toUri()
                if (uri.scheme == "content") {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                        retriever.setDataSource(pfd.fileDescriptor)
                        val finalDurationUs = readVideoMetadata(retriever, durationMs, onVideoMetadata)
                        extractFrame(retriever, finalDurationUs)
                    }
                } else {
                    retriever.setDataSource(context, uri)
                    val finalDurationUs = readVideoMetadata(retriever, durationMs, onVideoMetadata)
                    extractFrame(retriever, finalDurationUs)
                }
            }
        } catch (e: Exception) {
            Log.e("VideoThumbnailHelper", "Gagal extract data video: $uriString", e)
            throw e
        } finally {
            try { retriever.release() } catch (_: Exception) {}
        }
    }
    private fun readVideoMetadata(
        retriever: MediaMetadataRetriever,
        knownDurationMs: Long,
        onVideoMetadata: ((durationMs: Long, width: Int, height: Int) -> Unit)?,
    ): Long {
        val durationMs = if (knownDurationMs > 0L && onVideoMetadata == null) {
            knownDurationMs
        } else {
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: knownDurationMs
        }
        if (onVideoMetadata != null) {
            val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            onVideoMetadata(durationMs, width, height)
        }
        return durationMs * 1000L
    }
    private fun extractFrame(retriever: MediaMetadataRetriever, durationUs: Long = 0L): Bitmap? {
        val timeUs = if (durationUs > 0) (durationUs * 0.4).toLong() else 10_000_000L
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_THUMB_DIMENSION, MAX_THUMB_DIMENSION)
                    ?: retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, MAX_THUMB_DIMENSION, MAX_THUMB_DIMENSION)
                    ?: retriever.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_NEXT_SYNC, MAX_THUMB_DIMENSION, MAX_THUMB_DIMENSION)
                    ?: retriever.getFrameAtTime(-1L)
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_NEXT_SYNC)
                    ?: retriever.getFrameAtTime(-1L)
            }
        } catch (_: Exception) {
            retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(-1L)
        }
    }
    private fun calculateInSampleSize(width: Int, height: Int): Int {
        var inSampleSize = 1
        if (height > MAX_THUMB_DIMENSION || width > MAX_THUMB_DIMENSION) {
            val halfHeight: Int = height / 2
            val halfWidth: Int = width / 2
            while (halfHeight / inSampleSize >= MAX_THUMB_DIMENSION && halfWidth / inSampleSize >= MAX_THUMB_DIMENSION) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }
    suspend fun getSmbFileForUri(context: Context, uriString: String, providedSettings: AppSettings? = null): SmbFile? {
        val smbUrl = MediaUtils.getSmbUrlFromUri(uriString) ?: return null
        return try {
            SmbConnectionManager.getSmbFile(context, smbUrl, providedSettings)
        } catch (_: Exception) {
            null
        }
    }
    class SmbMediaDataSource(smbFile: SmbFile, private val raf: SmbRandomAccess) : MediaDataSource() {
        private val size = smbFile.length()
        private val lock = Any()
        private val blockSize = 256 * 1024
        private val maxCachedBlocks = 48
        private val pinnedRegionSize = 2 * 1024 * 1024L
        private val tailPinnedStart = ((size - pinnedRegionSize).coerceAtLeast(0L) / blockSize) * blockSize
        private val pinnedBlocks = HashMap<Long, ByteArray>()
        private val blocks = object : LinkedHashMap<Long, ByteArray>(maxCachedBlocks, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?): Boolean =
                this.size > maxCachedBlocks
        }
        private var fetchedBlocks = 0L
        private var fetchedBytes = 0L
        private var closed = false

        private fun isPinned(blockStart: Long): Boolean =
            blockStart !in pinnedRegionSize until tailPinnedStart

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = synchronized(lock) {
            if (closed) throw IOException("SMB data source is closed")
            if (position < 0L || size < 0 || offset !in 0..(buffer.size - size)) {
                throw IndexOutOfBoundsException("Invalid SMB read range")
            }
            if (size == 0) return 0
            if (position >= this.size) return -1
            val requestedBytes = minOf(size.toLong(), this.size - position).toInt()
            var copied = 0
            while (copied < requestedBytes) {
                val currentPosition = position + copied
                val blockStart = (currentPosition / blockSize) * blockSize
                val block = pinnedBlocks[blockStart]
                    ?: blocks[blockStart]
                    ?: fetchBlock(blockStart).also { fetched ->
                        if (isPinned(blockStart)) {
                            pinnedBlocks[blockStart] = fetched
                        } else {
                            blocks[blockStart] = fetched
                        }
                    }
                val inBlockOffset = (currentPosition - blockStart).toInt()
                val copyCount = minOf(requestedBytes - copied, block.size - inBlockOffset)
                if (copyCount <= 0) break
                System.arraycopy(block, inBlockOffset, buffer, offset + copied, copyCount)
                copied += copyCount
            }
            if (copied == 0) -1 else copied
        }
        private fun fetchBlock(blockStart: Long): ByteArray {
            val expectedBytes = minOf(blockSize.toLong(), size - blockStart).toInt()
            if (expectedBytes <= 0) return ByteArray(0)
            val data = ByteArray(expectedBytes)
            raf.seek(blockStart)
            var totalRead = 0
            while (totalRead < expectedBytes) {
                val read = raf.read(data, totalRead, expectedBytes - totalRead)
                if (read < 0) throw IOException("Short SMB block read at $blockStart: $totalRead/$expectedBytes")
                if (read == 0) throw IOException("SMB read made no progress at $blockStart")
                totalRead += read
                fetchedBytes += read
            }
            fetchedBlocks++
            return data
        }
        fun ioSummary(uri: String): String =
            "SMB thumbnail I/O uri=$uri blocks=$fetchedBlocks bytes=$fetchedBytes blockSize=$blockSize dynamicBlocks=${blocks.size} pinnedBlocks=${pinnedBlocks.size}"
        override fun getSize(): Long = size
        override fun close() {
            synchronized(lock) {
                if (closed) return
                closed = true
                pinnedBlocks.clear()
                blocks.clear()
                try { raf.close() } catch (_: Exception) { }
            }
        }
    }
    private const val TAG = "VideoThumbnailHelper"
    private fun logSmbStage(stage: String, startedAt: Long) {
        if (BuildConfig.DEBUG) Log.d(TAG, "$stage took ${SystemClock.elapsedRealtime() - startedAt}ms")
    }
    private fun countingInputStream(input: InputStream, onBytesRead: (Long) -> Unit): InputStream =
        object : FilterInputStream(input) {
            override fun read(): Int = super.read().also { if (it >= 0) onBytesRead(1L) }
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int =
                super.read(buffer, offset, length).also { if (it > 0) onBytesRead(it.toLong()) }
        }
}
