package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OfflineQualityPolicyTest {
    private val stream = StreamItem(
        url = "https://example.com/video.mkv",
        addonName = "Provider",
        addonId = "provider",
    )

    @Test
    fun verifiedQualityCanQualifyAnUnlabelledSource() {
        assertEquals(OfflineQualityPolicy.UnknownQuality, OfflineQualityPolicy.rejectionReason(stream))
        assertNull(OfflineQualityPolicy.rejectionReason(stream, verifiedHeight = 720))
        assertEquals(
            OfflineQualityPolicy.ExcludedQuality,
            OfflineQualityPolicy.rejectionReason(stream, allow1080p = true, verifiedHeight = 2160),
        )
    }

    @Test
    fun allowing1080pKeepsSizeAndRemuxRestrictions() {
        OfflineQualityPolicy.ensureLoaded()
        val previousHeight = OfflineQualityPolicy.maxHeight
        OfflineQualityPolicy.setMaxHeight(720)
        try {
            val hd = stream.copy(name = "1080p")
            assertContains(OfflineQualityPolicy.rejectionReason(hd).orEmpty(), "720p")
            assertNull(OfflineQualityPolicy.rejectionReason(hd, allow1080p = true))
            assertContains(
                OfflineQualityPolicy.rejectionReason(
                    hd.copy(behaviorHints = StreamBehaviorHints(videoSize = Long.MAX_VALUE)),
                    allow1080p = true,
                ).orEmpty(),
                "size limit",
            )
            assertEquals(
                OfflineQualityPolicy.ExcludedQuality,
                OfflineQualityPolicy.rejectionReason(hd.copy(name = "1080p Remux"), allow1080p = true),
            )
            assertEquals(720, OfflineQualityPolicy.maxHeight)
        } finally {
            OfflineQualityPolicy.setMaxHeight(previousHeight)
        }
    }
}
