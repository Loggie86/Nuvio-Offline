package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamItem

internal data class OfflineVideoMetadata(val height: Int, val totalBytes: Long?)

internal expect suspend fun probeOfflineVideo(stream: StreamItem): OfflineVideoMetadata?
