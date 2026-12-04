package com.mediadeck.app.util.smb
import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.codelibs.jcifs.smb.SmbRandomAccess
import java.io.IOException

@OptIn(UnstableApi::class)
class SmbDataSource(private val context: Context) : BaseDataSource(true) {
    private var randomAccessFile: SmbRandomAccess? = null
    private var uri: Uri? = null
    private var bytesRemaining: Long = 0
    private var totalLength: Long = 0
    private var readPosition: Long = 0
    private var opened = false
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val randomAccessLock = Any()
    private val initialBufferSize = 256 * 1024
    private val steadyBufferSize = 2 * 1024 * 1024
    private var nextBufferSize = initialBufferSize
    private var currentBuffer = ByteArray(initialBufferSize)
    private var currentBufferStart = -1L
    private var currentBufferLength = 0
    private var prefetchJob: Deferred<FetchResult?>? = null
    private class FetchResult(val data: ByteArray, val length: Int, val startPos: Long)
    override fun open(dataSpec: DataSpec): Long {
        transferInitializing(dataSpec)
        uri = dataSpec.uri
        val uriStr = dataSpec.uri.toString()
        val smbUrl = com.mediadeck.app.util.media.MediaUtils.getSmbUrlFromUri(uriStr)
            ?: throw IOException("Invalid SMB URI: $uriStr")
        try {
            val (file, raf) = runBlocking {
                withTimeoutOrNull(SMB_IO_TIMEOUT_MS) {
                    val smbFile = SmbConnectionManager.getSmbFile(context, smbUrl)
                    val randomAccess = SmbConnectionManager.openRandomAccess(smbFile)
                    smbFile to randomAccess
                }
            } ?: throw IOException("Timed out opening SMB file: $smbUrl")
            randomAccessFile = raf
            totalLength = file.length()
            if (dataSpec.position > totalLength) {
                throw IOException("Position ${dataSpec.position} out of bounds")
            }
            readPosition = dataSpec.position
            bytesRemaining = if (dataSpec.length != C.LENGTH_UNSET.toLong()) {
                dataSpec.length
            } else {
                totalLength - dataSpec.position
            }
            currentBufferStart = -1L
            currentBufferLength = 0
            nextBufferSize = initialBufferSize
            cancelPrefetch()
            opened = true
            transferStarted(dataSpec)
            return bytesRemaining
        } catch (e: Exception) {
            close()
            throw IOException("Failed to open SMB: ${e.message}", e)
        }
    }
    override fun read(targetBuffer: ByteArray, offset: Int, length: Int): Int {
        if (!opened || length == 0) return 0
        if (bytesRemaining == 0L) return C.RESULT_END_OF_INPUT
        val raf = randomAccessFile ?: throw IOException("SMB source is not open")
        val currentPos = readPosition
        if (currentPos < currentBufferStart || currentPos >= currentBufferStart + currentBufferLength) {
            val pfResult = runBlocking { withTimeoutOrNull(SMB_IO_TIMEOUT_MS) { prefetchJob?.await() } }
            if (pfResult != null && currentPos == pfResult.startPos) {
                currentBuffer = pfResult.data
                currentBufferStart = pfResult.startPos
                currentBufferLength = pfResult.length
                prefetchJob = null
            } else {
                cancelPrefetch()
                val readSize = minOf(nextBufferSize.toLong(), minOf(totalLength - currentPos, bytesRemaining)).toInt()
                if (readSize <= 0) return C.RESULT_END_OF_INPUT
                if (currentBuffer.size < readSize) currentBuffer = ByteArray(readSize)
                val read = readSmbAt(raf, currentPos, currentBuffer, readSize)
                if (read == -1) return C.RESULT_END_OF_INPUT
                currentBufferStart = currentPos
                currentBufferLength = read
                nextBufferSize = steadyBufferSize
            }
        }
        val offsetInBuffer = (currentPos - currentBufferStart).toInt()
        val availableInBuffer = currentBufferLength - offsetInBuffer
        val bytesToCopy = minOf(length, availableInBuffer)
        System.arraycopy(currentBuffer, offsetInBuffer, targetBuffer, offset, bytesToCopy)
        readPosition += bytesToCopy
        if (prefetchJob == null && (offsetInBuffer + bytesToCopy) > currentBufferLength / 2) {
            triggerPrefetch(currentBufferStart + currentBufferLength)
        }
        bytesRemaining -= bytesToCopy
        bytesTransferred(bytesToCopy)
        return bytesToCopy
    }
    private fun triggerPrefetch(startPos: Long) {
        if (startPos >= totalLength || prefetchJob != null) return
        val chunkSize = minOf(nextBufferSize.toLong(), totalLength - startPos).toInt()
        if (chunkSize <= 0) return
        prefetchJob = scope.async {
            try {
                val raf = randomAccessFile ?: return@async null
                val buffer = ByteArray(chunkSize)
                val read = readSmbAt(raf, startPos, buffer, chunkSize)
                if (read != -1) FetchResult(buffer, read, startPos) else null
            } catch (e: Exception) {
                Log.e("SmbDataSource", "Prefetch failed at $startPos", e)
                null
            }
        }
    }

    private fun readSmbAt(raf: SmbRandomAccess, position: Long, buffer: ByteArray, length: Int): Int =
        synchronized(randomAccessLock) {
            try {
                raf.seek(position)
                var totalRead = 0
                while (totalRead < length) {
                    val read = raf.read(buffer, totalRead, length - totalRead)
                    if (read < 0) break
                    if (read == 0) break
                    totalRead += read
                }
                if (totalRead == 0) -1 else totalRead
            } catch (e: Exception) {
                throw IOException("SMB read failed at $position", e)
            }
        }
    private fun cancelPrefetch() {
        prefetchJob?.cancel()
        prefetchJob = null
    }
    override fun getUri(): Uri? = uri
    override fun close() {
        opened = false
        uri = null
        cancelPrefetch()
        try {
            scope.coroutineContext.cancelChildren()
        } catch (_: Exception) {}
        try {
            synchronized(randomAccessLock) { randomAccessFile?.close() }
        } catch (_: Exception) {
        } finally {
            randomAccessFile = null
            readPosition = 0
            transferEnded()
        }
    }

    private companion object {
        const val SMB_IO_TIMEOUT_MS = 30_000L
    }
}
