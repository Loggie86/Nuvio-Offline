package com.nuvio.app.features.downloads

import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import com.nuvio.app.features.streams.StreamItem
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import okio.Buffer

private const val ProbeBytes = 1024 * 1024
private val probeClient by lazy {
    downloadHttpClient.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()
}

internal actual suspend fun probeOfflineVideo(stream: StreamItem): OfflineVideoMetadata? =
    withContext(Dispatchers.IO) {
        val url = stream.playableDirectUrl ?: return@withContext null
        try {
            val request = Request.Builder().url(url).apply {
                sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request).forEach { (key, value) ->
                    if (!key.equals("If-Range", ignoreCase = true)) header(key, value)
                }
                header("Accept-Encoding", "identity")
                header("Range", "bytes=0-${ProbeBytes - 1}")
            }.build()
            probeClient.newCall(request).execute().use { response ->
                val body = response.body ?: return@use null
                val total = when (response.code) {
                    200 -> body.contentLength().takeIf { it > 0 }
                    206 -> {
                        val range = response.header("Content-Range")?.let(::parseDownloadContentRange)
                        if (range == null || range.start != 0L) return@use null
                        range.total
                    }
                    else -> return@use null
                }
                val data = Buffer()
                val source = body.source()
                while (data.size < ProbeBytes) {
                    if (source.read(data, ProbeBytes - data.size) == -1L) break
                }
                if (OfflineWifiPlatform.restrictionLabel() != null) return@use null
                val height = inspectVideoHeight(data.readByteArray()) ?: return@use null
                OfflineVideoMetadata(height, total)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

private fun inspectVideoHeight(data: ByteArray): Int? {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (size == 0) return 0
                if (position < 0 || position >= data.size) return -1
                val start = position.toInt()
                val count = minOf(size, data.size - start)
                data.copyInto(buffer, offset, start, start + count)
                return count
            }

            override fun getSize(): Long = data.size.toLong()
            override fun close() = Unit
        })
        return (0 until extractor.trackCount).mapNotNull { index ->
            val track = extractor.getTrackFormat(index)
            if (track.getString(MediaFormat.KEY_MIME)?.startsWith("video/") != true) return@mapNotNull null
            val width = track.getInteger(MediaFormat.KEY_WIDTH)
            val height = track.getInteger(MediaFormat.KEY_HEIGHT)
            if (width <= 0 || height <= 0) return null
            // A cropped widescreen encode can have fewer lines than its nominal resolution.
            val longSide = maxOf(width, height)
            val shortSide = minOf(width, height)
            when {
                longSide > 1920 || shortSide > 1080 -> 2160
                longSide > 1280 || shortSide > 720 -> 1080
                else -> 720
            }
        }.maxOrNull()
    } finally {
        extractor.release()
    }
}
