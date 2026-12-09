package com.nuvio.app.features.downloads

import com.nuvio.app.features.player.SubtitleRequestExtras
import com.nuvio.app.features.player.addonSubtitleRequests
import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

object DownloadsRepository {
    private val _uiState = MutableStateFlow(DownloadsUiState())
    val uiState: StateFlow<DownloadsUiState> = _uiState.asStateFlow()

    private val _hasUnseenCompleted = MutableStateFlow(false)
    val hasUnseenCompleted: StateFlow<Boolean> = _hasUnseenCompleted.asStateFlow()

    private val activeHandles = mutableMapOf<String, DownloadsTaskHandle>()
    private val sourceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var hasLoaded = false
    private var nextDownloadOrdinal = 0L

    fun ensureLoaded() {
        if (hasLoaded) return
        loadFromDisk()
    }

    fun onProfileChanged() {
        activeHandles.values.forEach(DownloadsTaskHandle::cancel)
        activeHandles.clear()
        SmartDownloadsRepository.onProfileChanged()
        loadFromDisk()
    }

    fun markCompletedSeen() {
        _hasUnseenCompleted.value = false
    }

    fun clearLocalState() {
        activeHandles.values.forEach(DownloadsTaskHandle::cancel)
        activeHandles.clear()
        hasLoaded = false
        _hasUnseenCompleted.value = false
        _uiState.value = DownloadsUiState()
        notifyLiveStatusPlatform()
    }

    fun findPlayableDownloadByVideoId(videoId: String?): DownloadItem? {
        ensureLoaded()
        val normalizedVideoId = videoId?.trim().orEmpty()
        if (normalizedVideoId.isBlank()) return null
        return _uiState.value.items.firstOrNull { item ->
            item.videoId == normalizedVideoId && item.hasPlayableLocalFile()
        }
    }

    fun findPlayableDownload(
        parentMetaId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
    ): DownloadItem? {
        ensureLoaded()
        val items = _uiState.value.items
        val normalizedParentMetaId = parentMetaId.trim()

        findPlayableDownloadByVideoId(videoId)?.let { return it }

        return if (seasonNumber != null && episodeNumber != null) {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == seasonNumber &&
                    item.episodeNumber == episodeNumber &&
                    item.hasPlayableLocalFile()
            }
        } else {
            items.firstOrNull { item ->
                item.parentMetaId == normalizedParentMetaId &&
                    item.seasonNumber == null &&
                    item.episodeNumber == null &&
                    item.hasPlayableLocalFile()
            }
        }
    }

    fun playableLocalFileUri(item: DownloadItem): String? {
        ensureLoaded()
        if (item.status != DownloadStatus.Completed) return null
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return null

        if (resolvedUri != item.localFileUri) {
            mutateItem(item.id) { current ->
                if (current.fileName == item.fileName) {
                    current.copy(
                        localFileUri = resolvedUri,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    )
                } else {
                    current
                }
            }
        }

        return resolvedUri
    }

    fun enqueueFromStream(
        contentType: String,
        videoId: String,
        parentMetaId: String,
        parentMetaType: String,
        title: String,
        logo: String?,
        poster: String?,
        background: String?,
        seasonNumber: Int?,
        episodeNumber: Int?,
        episodeTitle: String?,
        episodeThumbnail: String?,
        durationMinutes: Int? = null,
        stream: StreamItem,
        verifiedHeight: Int? = null,
    ): DownloadEnqueueResult {
        ensureLoaded()

        if (OfflineQualityPolicy.rejectionReason(stream, durationMinutes, seasonNumber != null, verifiedHeight = verifiedHeight) != null) {
            return DownloadEnqueueResult.QualityRestricted
        }

        val sourceUrl = stream.playableDirectUrl
            ?.trim()
            ?.takeIf { it.isNotBlank() }
            ?: return DownloadEnqueueResult.MissingUrl

        if (!sourceUrl.isSupportedDownloadUrl()) {
            return DownloadEnqueueResult.UnsupportedFormat
        }

        val now = DownloadsClock.nowEpochMs()
        val logicalKey = buildLogicalKey(
            parentMetaId = parentMetaId,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
        )

        var replacedExisting = false
        val currentItems = _uiState.value.items.toMutableList()
        val existing = currentItems.firstOrNull { it.logicalContentKey == logicalKey }
        if (existing != null) {
            replacedExisting = true
            activeHandles.remove(existing.id)?.cancel()
            DownloadsPlatformDownloader.removeFile(playableLocalFileUri(existing) ?: existing.localFileUri)
            DownloadsPlatformDownloader.removePartialFile(existing.fileName)
            currentItems.removeAll { it.id == existing.id }
        }

        val downloadId = nextDownloadId(now)
        val fileName = buildFileName(
            title = title,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            fallbackTitle = stream.streamLabel,
            sourceUrl = sourceUrl,
            downloadId = downloadId,
        )

        val item = DownloadItem(
            id = downloadId,
            contentType = contentType,
            parentMetaId = parentMetaId,
            parentMetaType = parentMetaType,
            videoId = videoId,
            title = title,
            logo = logo,
            poster = poster,
            background = background,
            seasonNumber = seasonNumber,
            episodeNumber = episodeNumber,
            episodeTitle = episodeTitle,
            episodeThumbnail = episodeThumbnail,
            durationMinutes = durationMinutes,
            streamTitle = stream.streamLabel,
            streamSubtitle = stream.streamSubtitle,
            providerName = stream.addonName,
            providerAddonId = stream.addonId,
            sourceUrl = sourceUrl,
            sourceHeaders = sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request),
            sourceResponseHeaders = sanitizeResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
            subtitleRequests = addonSubtitleRequests(
                type = contentType,
                videoId = videoId,
                extras = SubtitleRequestExtras.from(stream.behaviorHints, sourceUrl),
            ),
            sourceSubtitles = stream.externalSubtitles,
            localFileUri = null,
            fileName = fileName,
            status = DownloadStatus.Queued,
            downloadedBytes = 0L,
            totalBytes = null,
            errorMessage = null,
            createdAtEpochMs = now,
            updatedAtEpochMs = now,
        )

        currentItems.add(0, item)
        publish(currentItems)
        persist()
        startNextQueued()

        return if (replacedExisting) {
            DownloadEnqueueResult.Replaced
        } else {
            DownloadEnqueueResult.Started
        }
    }

    fun pauseDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Downloading) return

        activeHandles.remove(downloadId)?.cancel()
        mutateItem(downloadId) { current ->
            current.copy(
                status = DownloadStatus.Paused,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                errorMessage = null,
            )
        }
        startNextQueued()
    }

    internal fun enqueueSmartEpisode(series: SmartSeries, episode: SmartEpisode) {
        ensureLoaded()
        if (_uiState.value.items.any { it.parentMetaId == series.id && it.seasonNumber == episode.season && it.episodeNumber == episode.episode }) return
        val now = DownloadsClock.nowEpochMs()
        val id = nextDownloadId(now)
        val item = DownloadItem(
            id = id, contentType = "series", parentMetaId = series.id, parentMetaType = "series",
            videoId = episode.id, title = series.name, logo = series.logo, poster = series.poster,
            background = series.background, seasonNumber = episode.season, episodeNumber = episode.episode,
            episodeTitle = episode.title, episodeThumbnail = episode.thumbnail, durationMinutes = episode.runtimeMinutes,
            streamTitle = "Smart Download", providerName = "", sourceUrl = "",
            fileName = buildFileName(series.name, episode.season, episode.episode, episode.title, series.name, "", id),
            status = DownloadStatus.Queued, createdAtEpochMs = now, updatedAtEpochMs = now, smartDownload = true,
        )
        publish(_uiState.value.items + item)
        persist()
        startNextQueued()
    }

    fun pauseActiveDownloads() {
        ensureLoaded()
        val paused = _uiState.value.items.filter { it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Queued }
        paused.forEach { item ->
            activeHandles.remove(item.id)?.cancel()
        }
        publish(_uiState.value.items.map { item ->
            if (paused.any { it.id == item.id }) item.copy(status = DownloadStatus.Paused) else item
        })
        persist()
    }

    fun resumePausedDownloads() {
        ensureLoaded()
        _uiState.value.items
            .filter { it.status == DownloadStatus.Paused }
            .map { it.id }
            .forEach(::resumeDownload)
    }

    fun resumeDownload(downloadId: String) = resumeDownload(downloadId, allow1080p = false)

    private fun resumeDownload(downloadId: String, allow1080p: Boolean) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        if (item.status != DownloadStatus.Paused && item.status != DownloadStatus.Failed && item.status != DownloadStatus.Queued) return

        if (allow1080p && !OfflineQualityPolicy.canAllow1080p(item)) return

        val reset = item.copy(
            status = DownloadStatus.Queued,
            allow1080pForAttempt = allow1080p || (item.status != DownloadStatus.Failed && item.allow1080pForAttempt),
            resolvingSource = allow1080p || item.resolvingSource ||
                (item.status == DownloadStatus.Failed && item.allow1080pForAttempt),
            errorMessage = null,
            localFileUri = null,
            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
            sourceRefreshAttempts = 0,
            sizeFallbackAttempts = 0,
            rejectedSizeSources = emptyList(),
        )

        replaceItem(reset)
        persist()
        startNextQueued()
    }

    fun retryDownload(downloadId: String) {
        resumeDownload(downloadId)
    }

    internal fun retryEpisodeAllowing1080p(downloadId: String) {
        resumeDownload(downloadId, allow1080p = true)
    }

    internal fun reattachBackgroundDownload(downloadId: String) {
        if (!hasLoaded) return
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return
        activeHandles.remove(downloadId)?.cancel()
        val restored = DownloadsPlatformDownloader.restoreItem(item)
        replaceItem(restored)
        persist()
        if (restored.status == DownloadStatus.Downloading) startDownload(restored)
        else startNextQueued()
    }

    fun cancelDownload(downloadId: String) {
        ensureLoaded()
        val item = _uiState.value.items.firstOrNull { it.id == downloadId } ?: return

        activeHandles.remove(downloadId)?.cancel()
        DownloadsPlatformDownloader.removeFile(playableLocalFileUri(item) ?: item.localFileUri)
        DownloadsPlatformDownloader.removePartialFile(item.fileName)

        publish(_uiState.value.items.filterNot { it.id == downloadId })
        persist()
        startNextQueued()
    }

    private fun loadFromDisk() {
        _hasUnseenCompleted.value = false
        hasLoaded = true
        val payload = DownloadsStorage.loadPayload().orEmpty().trim()
        if (payload.isEmpty()) {
            _uiState.value = DownloadsUiState()
            notifyLiveStatusPlatform()
            return
        }

        var shouldPersistNormalized = false
        val normalized = DownloadsCodec.decodeItems(payload)
            .map { item ->
                val migrated = if (item.isEpisode && item.status != DownloadStatus.Completed &&
                    SmartDownloadsRepository.isFollowing(item.parentMetaId)) item.copy(smartDownload = true) else item
                val statusNormalized = when {
                    migrated.status == DownloadStatus.Queued -> migrated
                    migrated.status == DownloadStatus.Downloading && migrated.resolvingSource -> migrated.copy(status = DownloadStatus.Queued)
                    migrated.status == DownloadStatus.Failed && migrated.smartDownload && !item.smartDownload && migrated.errorMessage?.isDownloadSizeFailure() != true ->
                        migrated.copy(status = DownloadStatus.Queued, errorMessage = null)
                    migrated.status == DownloadStatus.Failed -> migrated
                    else -> DownloadsPlatformDownloader.restoreItem(migrated).copy(smartDownload = migrated.smartDownload)
                }

                val recovered = if (!item.smartDownload && statusNormalized.smartDownload && statusNormalized.status == DownloadStatus.Failed &&
                    statusNormalized.errorMessage?.isDownloadSizeFailure() != true)
                    statusNormalized.copy(status = DownloadStatus.Queued, errorMessage = null) else statusNormalized
                // Recover failures from older builds (or a worker completed while the UI was absent).
                val sizeRecovered = if (recovered.status == DownloadStatus.Failed && recovered.smartDownload &&
                    recovered.errorMessage?.isDownloadSizeFailure() == true && (recovered.sizeFallbackAttempts ?: 0) < MAX_SIZE_FALLBACKS) {
                    DownloadsPlatformDownloader.removePartialFile(recovered.fileName)
                    recovered.rejectOversizedSource().copy(status = DownloadStatus.Queued, errorMessage = null, downloadedBytes = 0L, totalBytes = null)
                } else recovered
                val searchRecovered = if (sizeRecovered.smartDownload && sizeRecovered.status == DownloadStatus.Failed &&
                    sizeRecovered.errorMessage == "No eligible download source found. Tap retry.")
                    sizeRecovered.copy(status = DownloadStatus.Queued, errorMessage = null) else sizeRecovered
                val localUriNormalized = normalizeCompletedLocalFileUri(searchRecovered)
                if (localUriNormalized != item) {
                    shouldPersistNormalized = true
                }
                localUriNormalized
            }

        // Older builds started every transfer immediately. Pause excess Android jobs,
        // retaining their partial files, before migrating to the ordered queue.
        val oldActive = normalized.filter { it.status == DownloadStatus.Downloading }
        val allowedActive = oldActive.minWithOrNull(downloadQueueComparator(normalized))
        oldActive.filterNot { it.id == allowedActive?.id }.forEach {
            DownloadsPlatformDownloader.pauseTransfer(it.fileName)
        }
        val sequenced = normalized.map { item ->
            if (item.status == DownloadStatus.Downloading && item.id != allowedActive?.id) item.copy(status = DownloadStatus.Queued)
            else item
        }
        _uiState.value = DownloadsUiState(sequenced)
        notifyLiveStatusPlatform()
        if (shouldPersistNormalized || sequenced != normalized) {
            persist()
        }
        sequenced.filter { it.status == DownloadStatus.Downloading && it.id !in activeHandles }
            .forEach(::startDownload)
        startNextQueued()
    }

    private fun startNextQueued() {
        if (_uiState.value.items.any { it.status == DownloadStatus.Downloading }) return
        val next = _uiState.value.items.filter { it.status == DownloadStatus.Queued }
            .minWithOrNull(downloadQueueComparator(_uiState.value.items)) ?: return
        val active = next.copy(status = DownloadStatus.Downloading, updatedAtEpochMs = DownloadsClock.nowEpochMs())
        replaceItem(active)
        persist()
        // A paused or timed-out transfer with saved bytes should first resume the
        // same source. Expired links still enter the bounded source-refresh path.
        val hasResumableSource = active.downloadedBytes > 0L && !active.resolvingSource && active.sourceUrl.isSupportedDownloadUrl()
        if (active.smartDownload && !hasResumableSource) resolveSmartSource(active) else startDownload(active)
    }

    private fun resolveSmartSource(item: DownloadItem) {
        replaceItem(item.copy(resolvingSource = true))
        persist()
        val job = sourceScope.launch(start = CoroutineStart.LAZY) {
            // A Wi-Fi-blocked queue should not obtain a link that will expire before use.
            while (OfflineWifiPlatform.restrictionLabel() != null) delay(2_000)
            val result = try {
                OfflineAutoDownload.freshSource(item)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                OfflineSourceResult(null, "Source search failed before completion. Tap retry.")
            }
            val stream = result.stream
            val current = _uiState.value.items.firstOrNull { it.id == item.id && it.status == DownloadStatus.Downloading } ?: return@launch
            activeHandles.remove(item.id)
            val url = stream?.playableDirectUrl
            if (stream == null || url == null) {
                mutateItem(item.id) { it.copy(status = DownloadStatus.Failed, resolvingSource = false, errorMessage =
                    result.error ?: "No matching sources. Tap retry.") }
                startNextQueued()
                return@launch
            }
            // Different source URLs can represent different encodes. Never append bytes from one to another.
            val changedSource = current.sourceUrl != url || current.sourceHeaders != sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request)
            val fileName = if (changedSource) buildFileName(current.title, current.seasonNumber, current.episodeNumber,
                current.episodeTitle, stream.streamLabel, url, nextDownloadId(DownloadsClock.nowEpochMs())) else current.fileName
            val ready = current.copy(
                sourceUrl = url, streamTitle = stream.streamLabel, streamSubtitle = stream.streamSubtitle,
                providerName = stream.addonName, providerAddonId = stream.addonId,
                sourceHeaders = sanitizeRequestHeaders(stream.behaviorHints.proxyHeaders?.request),
                sourceResponseHeaders = sanitizeResponseHeaders(stream.behaviorHints.proxyHeaders?.response),
                sourceSubtitles = stream.externalSubtitles,
                subtitleRequests = addonSubtitleRequests(current.contentType, current.videoId, SubtitleRequestExtras.from(stream.behaviorHints, url)),
                fileName = fileName, downloadedBytes = if (changedSource) 0L else current.downloadedBytes,
                totalBytes = if (changedSource) null else current.totalBytes,
                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                resolvingSource = false,
                sizeFallbackAttempts = current.sizeFallbackAttempts ?: 0,
                sourceCandidateKey = stream.downloadCandidateKey(),
            )
            if (changedSource) DownloadsPlatformDownloader.removePartialFile(current.fileName)
            replaceItem(ready)
            persist()
            startDownload(ready)
        }
        activeHandles[item.id] = object : DownloadsTaskHandle { override fun cancel() { job.cancel() } }
        job.start()
    }

    private fun startDownload(item: DownloadItem) {
        val request = DownloadPlatformRequest(item)

        val handle = DownloadsPlatformDownloader.start(
            request = request,
            onProgress = { downloadedBytes, totalBytes ->
                mutateItem(item.id) { current ->
                    if (current.status != DownloadStatus.Downloading) {
                        current
                    } else {
                        current.copy(
                            downloadedBytes = downloadedBytes.coerceAtLeast(0L),
                            totalBytes = totalBytes?.takeIf { it > 0L },
                            updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                            errorMessage = null,
                        )
                    }
                }
            },
            onSuccess = { localFileUri, totalBytes ->
                activeHandles.remove(item.id)
                mutateItem(item.id) { current ->
                    if (current.status != DownloadStatus.Downloading) return@mutateItem current
                    current.copy(
                        status = DownloadStatus.Completed,
                        allow1080pForAttempt = false,
                        localFileUri = localFileUri,
                        downloadedBytes = if (totalBytes != null && totalBytes > 0L) {
                            totalBytes
                        } else {
                            current.downloadedBytes
                        },
                        totalBytes = totalBytes?.takeIf { it > 0L } ?: current.totalBytes,
                        errorMessage = null,
                        updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                    )
                }
                startNextQueued()
            },
            onFailure = { message ->
                activeHandles.remove(item.id)
                val current = _uiState.value.items.firstOrNull { it.id == item.id }
                if (current != null && current.shouldTrySmallerSource(message)) {
                    DownloadsPlatformDownloader.removePartialFile(current.fileName)
                    val next = current.rejectOversizedSource().copy(downloadedBytes = 0L, totalBytes = null)
                    replaceItem(next)
                    persist()
                    resolveSmartSource(next)
                } else if (current != null && current.shouldRefreshSmartSource(message)) {
                    val refresh = current.copy(sourceRefreshAttempts = current.sourceRefreshAttempts + 1, errorMessage = null)
                    replaceItem(refresh)
                    persist()
                    resolveSmartSource(refresh)
                } else {
                    mutateItem(item.id) { current ->
                        if (current.status != DownloadStatus.Downloading) current else current.copy(
                                status = DownloadStatus.Failed,
                                errorMessage = message.ifBlank { runBlocking { getString(Res.string.download_failed) } },
                                updatedAtEpochMs = DownloadsClock.nowEpochMs(),
                            )
                    }
                    startNextQueued()
                }
            },
            onPaused = {
                activeHandles.remove(item.id)
                mutateItem(item.id) { current ->
                    if (current.status != DownloadStatus.Downloading) return@mutateItem current
                    current.copy(status = DownloadStatus.Paused, errorMessage = null)
                }
                startNextQueued()
            },
        )

        activeHandles[item.id] = handle
    }

    private fun mutateItem(downloadId: String, transform: (DownloadItem) -> DownloadItem) {
        var changed = false
        val updated = _uiState.value.items.map { item ->
            if (item.id == downloadId) {
                changed = true
                transform(item)
            } else {
                item
            }
        }

        if (changed) {
            publish(updated)
            persist()
        }
    }

    private fun replaceItem(item: DownloadItem) {
        val updated = _uiState.value.items.map { existing ->
            if (existing.id == item.id) item else existing
        }
        publish(updated)
    }

    private fun publish(items: List<DownloadItem>) {
        val previousStatuses = _uiState.value.items.associate { it.id to it.status }
        if (items.any { it.status == DownloadStatus.Completed && previousStatuses[it.id].let { status -> status != null && status != DownloadStatus.Completed } }) {
            _hasUnseenCompleted.value = true
        }
        _uiState.value = DownloadsUiState(
            items = items,
        )
        notifyLiveStatusPlatform()
    }

    private fun notifyLiveStatusPlatform() {
        runCatching {
            DownloadsLiveStatusPlatform.onItemsChanged(_uiState.value.items)
        }
    }

    private fun persist() {
        DownloadsStorage.savePayload(
            DownloadsCodec.encodeItems(_uiState.value.items),
        )
    }

    private fun nextDownloadId(nowEpochMs: Long): String {
        nextDownloadOrdinal += 1L
        return buildString {
            append(nowEpochMs.toString(36))
            append('_')
            append(nextDownloadOrdinal.toString(36))
        }
    }

    private fun normalizeCompletedLocalFileUri(item: DownloadItem): DownloadItem {
        if (item.status != DownloadStatus.Completed) return item
        val resolvedUri = DownloadsPlatformDownloader.resolveLocalFileUri(
            localFileUri = item.localFileUri,
            destinationFileName = item.fileName,
        ) ?: return item
        return if (resolvedUri != item.localFileUri) {
            item.copy(localFileUri = resolvedUri)
        } else {
            item
        }
    }

    private fun DownloadItem.hasPlayableLocalFile(): Boolean =
        status == DownloadStatus.Completed &&
            DownloadsPlatformDownloader.resolveLocalFileUri(
                localFileUri = localFileUri,
                destinationFileName = fileName,
            ) != null
}

@Serializable
private data class StoredDownloadsPayload(
    val items: List<DownloadItem> = emptyList(),
)

private object DownloadsCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeItems(payload: String): List<DownloadItem> =
        runCatching {
            json.decodeFromString<StoredDownloadsPayload>(payload).items
        }.getOrDefault(emptyList())

    fun encodeItems(items: Collection<DownloadItem>): String =
        json.encodeToString(
            StoredDownloadsPayload(
                items = items.toList(),
            ),
        )
}

internal fun sanitizeRequestHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (
                normalizedKey.isBlank() ||
                normalizedValue.isBlank() ||
                normalizedKey.equals("Accept-Encoding", ignoreCase = true) ||
                normalizedKey.equals("Range", ignoreCase = true)
            ) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun sanitizeResponseHeaders(headers: Map<String, String>?): Map<String, String> =
    headers
        .orEmpty()
        .mapNotNull { (key, value) ->
            val normalizedKey = key.trim()
            val normalizedValue = value.trim()
            if (normalizedKey.isBlank() || normalizedValue.isBlank()) {
                null
            } else {
                normalizedKey to normalizedValue
            }
        }
        .toMap()

private fun buildLogicalKey(
    parentMetaId: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
): String = if (seasonNumber != null && episodeNumber != null) {
    "${parentMetaId.trim()}|$seasonNumber|$episodeNumber"
} else {
    "${parentMetaId.trim()}|movie"
}

private fun buildFileName(
    title: String,
    seasonNumber: Int?,
    episodeNumber: Int?,
    episodeTitle: String?,
    fallbackTitle: String,
    sourceUrl: String,
    downloadId: String,
): String {
    val baseTitle = if (seasonNumber != null && episodeNumber != null) {
        buildString {
            append(title)
            append(" S")
            append(seasonNumber.toString().padStart(2, '0'))
            append('E')
            append(episodeNumber.toString().padStart(2, '0'))
            if (!episodeTitle.isNullOrBlank()) {
                append(' ')
                append(episodeTitle)
            }
        }
    } else {
        title.ifBlank { fallbackTitle }
    }

    val extension = sourceUrl.fileExtensionFromUrl()
    return buildString {
        append(baseTitle.sanitizeFileName().ifBlank { "download" }.take(92))
        append('_')
        append(downloadId)
        append('.')
        append(extension)
    }
}

private fun String.sanitizeFileName(): String =
    trim().replace(Regex("[^A-Za-z0-9._ -]"), "_")

private fun String.fileExtensionFromUrl(): String {
    val withoutQuery = substringBefore('?').substringBefore('#')
    val suffix = withoutQuery.substringAfterLast('.', missingDelimiterValue = "")
        .lowercase()
        .trim()

    return if (suffix.length in 2..5 && suffix.all { it.isLetterOrDigit() }) {
        suffix
    } else {
        "mp4"
    }
}

internal fun String.isSupportedDownloadUrl(): Boolean {
    val normalized = trim().lowercase()
    if (normalized.startsWith("magnet:")) return false
    if (normalized.endsWith(".m3u8") || normalized.contains(".m3u8?")) return false
    if (normalized.endsWith(".mpd") || normalized.contains(".mpd?")) return false
    if (normalized.endsWith(".torrent") || normalized.contains(".torrent?")) return false
    return normalized.startsWith("http://") || normalized.startsWith("https://")
}

internal fun downloadQueueComparator(items: List<DownloadItem>): Comparator<DownloadItem> =
    compareBy<DownloadItem> { candidate ->
        // An earlier-followed show remains ahead of newer shows; manual movies use their own timestamp.
        items.filter { it.parentMetaId == candidate.parentMetaId }
            .minOfOrNull { it.createdAtEpochMs } ?: candidate.createdAtEpochMs
    }.thenBy { it.seasonNumber ?: Int.MAX_VALUE }
        .thenBy { it.episodeNumber ?: Int.MAX_VALUE }
        .thenBy { it.createdAtEpochMs }
        .thenBy { it.id }

internal fun DownloadItem.shouldRefreshSmartSource(message: String): Boolean =
    status == DownloadStatus.Downloading && smartDownload && sourceRefreshAttempts < 1 &&
        Regex("HTTP (401|403|410)\\b").containsMatchIn(message)

internal const val MAX_SIZE_FALLBACKS = 5

internal fun String.isDownloadSizeFailure(): Boolean = contains("duration-based", ignoreCase = true) && contains("size limit", ignoreCase = true)

internal fun DownloadItem.shouldTrySmallerSource(message: String): Boolean =
    smartDownload && status == DownloadStatus.Downloading && (sizeFallbackAttempts ?: 0) < MAX_SIZE_FALLBACKS && message.isDownloadSizeFailure()

internal fun DownloadItem.rejectOversizedSource(): DownloadItem = copy(
    sizeFallbackAttempts = (sizeFallbackAttempts ?: 0) + 1,
    rejectedSizeSources = (rejectedSizeSources + listOfNotNull(sourceCandidateKey, sourceUrl.takeIf { it.isNotBlank() }?.let { "url:$it" })).distinct(),
    sourceRefreshAttempts = 0,
    errorMessage = null,
    resolvingSource = true,
)
