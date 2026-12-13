package com.mediadeck.app.util.smb
import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import com.mediadeck.app.data.AppRepository
import com.mediadeck.app.util.cache.SimpleDiskLruCache
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration.Companion.milliseconds

class SmbContentProvider : ContentProvider() {
    private val scope = CoroutineScope(Dispatchers.IO)
    private val cache: SimpleDiskLruCache by lazy {
        val ctx = requireNotNull(context) { "ContentProvider context unavailable" }
        SimpleDiskLruCache(ctx.cacheDir, "smb_files")
    }
    private val repository: AppRepository by lazy {
        val ctx = requireNotNull(context) { "ContentProvider context unavailable" }
        EntryPointAccessors.fromApplication(ctx.applicationContext, ProviderEntryPoint::class.java).appRepository()
    }
    companion object {
        const val AUTHORITY = "com.mediadeck.app.smbprovider"
        private val isPruning = AtomicBoolean(false)
        private val openFileSemaphore = kotlinx.coroutines.sync.Semaphore(3)

        internal fun buildCacheKey(uriString: String): String {
            return try {
                val digest = MessageDigest.getInstance("SHA-256")
                    .digest(uriString.toByteArray(Charsets.UTF_8))
                "smb_" + digest.joinToString("") { "%02x".format(it) }
            } catch (_: Exception) {
                "smb_${uriString.hashCode()}"
            }
        }
    }
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ProviderEntryPoint {
        fun appRepository(): AppRepository
    }
    override fun onCreate(): Boolean = context != null
    override fun query(uri: Uri, p: Array<out String>?, s: String?, sa: Array<out String>?, so: String?): Cursor? = null
    override fun getType(uri: Uri): String? {
        val path = uri.path?.lowercase() ?: ""
        return when {
            path.endsWith(".png") -> "image/png"
            path.endsWith(".webp") -> "image/webp"
            path.endsWith(".gif") -> "image/gif"
            path.endsWith(".jpg") || path.endsWith(".jpeg") -> "image/jpeg"
            path.endsWith(".mp4") -> "video/mp4"
            path.endsWith(".mkv") -> "video/x-matroska"
            path.endsWith(".webm") -> "video/webm"
            path.endsWith(".avi") -> "video/x-msvideo"
            path.endsWith(".mov") -> "video/quicktime"
            else -> "application/octet-stream"
        }
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, sa: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, sa: Array<out String>?): Int = 0
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val context = context ?: return null
        try {
            val encodedPath = uri.encodedPath ?: return null
            var path = encodedPath.trimStart('/')
            if (path.isEmpty()) return null
            val atIndex = path.indexOf('@')
            val firstSlash = path.indexOf('/')
            if (atIndex != -1 && (firstSlash == -1 || atIndex < firstSlash)) {
                path = path.substring(atIndex + 1)
            }
            val smbUrl = "smb://$path"
            Log.d("SmbContentProvider", "Opening: $smbUrl")
            val cacheKey = buildCacheKey(uri.toString())
            val cachedFile = cache.get(cacheKey)
            if (cachedFile != null && cachedFile.exists() && cachedFile.length() > 0L) {
                return ParcelFileDescriptor.open(cachedFile, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            pruneCacheIfNecessary()
            return runBlocking {
                withTimeoutOrNull(20.seconds) {
                    val settings = repository.getSettingsDirect()
                    openFileSemaphore.withPermit {
                        val doubleCheckFile = cache.get(cacheKey)
                        if (doubleCheckFile != null && doubleCheckFile.exists() && doubleCheckFile.length() > 0L) {
                            return@withPermit ParcelFileDescriptor.open(doubleCheckFile, ParcelFileDescriptor.MODE_READ_ONLY)
                        }
                        try {
                            val smbFile = SmbConnectionManager.getSmbFile(context, smbUrl, settings)
                            if (!smbFile.exists()) {
                                Log.w("SmbContentProvider", "File not found: $smbUrl")
                                return@withPermit null
                            }
                            val fileSize = smbFile.length()
                            val isVideo = getType(uri)?.startsWith("video") == true
                            if (fileSize > 50 * 1024 * 1024L && isVideo) {
                                Log.w("SmbContentProvider", "Video exceeds 50 MB provider cache limit ($fileSize bytes); use SmbDataSource for streaming")
                                return@withPermit null
                            }
                            val resultFile = cache.put(cacheKey) { output ->
                                smbFile.inputStream.use { input ->
                                    input.copyTo(output)
                                }
                            }
                            if (resultFile != null && resultFile.exists()) {
                                ParcelFileDescriptor.open(resultFile, ParcelFileDescriptor.MODE_READ_ONLY)
                            } else {
                                null
                            }
                        } catch (e: Exception) {
                            Log.e("SmbContentProvider", "Error reading $smbUrl: ${e.message}")
                            null
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.e("SmbContentProvider", "Error opening SMB file", e)
            return null
        }
    }
    private fun pruneCacheIfNecessary() {
        if (!isPruning.compareAndSet(false, true)) return
        scope.launch {
            try {
                val settings = repository.getCacheSettingsSync()
                val limit = settings.limitMB * 1024 * 1024L
                val target = settings.targetMB * 1024 * 1024L
                cache.prune(limit, target)
            } catch (e: Exception) {
                Log.e("SmbContentProvider", "Failed to prune cache", e)
            } finally {
                isPruning.set(false)
            }
        }
    }
}
