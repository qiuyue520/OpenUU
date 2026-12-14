package ren.onekb.openuu

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamQualityPresetTest {
    @Test
    fun frameRateOptionsAreStableAndUnknownPrefsFallBackToSixty() {
        assertEquals(listOf(30, 60, 90, 144), StreamFrameRate.entries.map { it.fps })
        assertEquals(StreamFrameRate.FPS_60, StreamFrameRate.fromPref(120))
        assertEquals(StreamFrameRate.FPS_144, StreamFrameRate.fromPref(144))
    }

    @Test
    fun originalAndUltraPresetsRequestTheExpectedResolutionAndBitrate() {
        val ultra = StreamQualityPreset.ULTRA.resolveForLink("lan", 8, maxFps = 144)
        assertEquals(5, ultra.qualityMode)
        assertEquals(3840, ultra.maxLongEdge)
        assertEquals(14_000, ultra.maxBitrateKbps)
        assertEquals(144, ultra.maxFps)

        val original = StreamQualityPreset.ORIGINAL.resolveForLink("lan", 8, maxFps = 90)
        assertEquals(6, original.qualityMode)
        assertEquals(0, original.maxLongEdge) // zero means use the host's native edge
        assertEquals(30_000, original.maxBitrateKbps)
        assertEquals(90, original.maxFps)
    }

    @Test
    fun automaticModeLeavesResolutionAndBitrateToTheHostButKeepsTheFpsCap() {
        val auto = StreamQualityPreset.AUTO.resolveForLink("wan_relay", 280, maxFps = 144)
        assertEquals(0, auto.qualityMode)
        assertEquals(0, auto.maxLongEdge)
        assertEquals(0, auto.maxBitrateKbps)
        assertEquals(144, auto.maxFps)
        assertTrue(auto.preferHevc)
    }

    @Test
    fun customBitrateRequestsNativeResolutionAndOverridesThePreset() {
        val custom = StreamQualityPreset.HIGH.resolveForLink(
            "lan",
            8,
            maxFps = 90,
            customBitrateKbps = 17_000
        )
        assertEquals(0, custom.qualityMode)
        assertEquals(0, custom.maxLongEdge)
        assertEquals(17_000, custom.maxBitrateKbps)
        assertEquals(90, custom.maxFps)
        assertTrue(custom.preferHevc)
    }

    @Test
    fun customAndOriginalKeepTheSameLimitsOnEveryLink() {
        for (link in listOf("lan", "wan_direct", "wan_relay")) {
            val custom = StreamQualityPreset.LOW.resolveForLink(link, 280, 144, 500_000)
            assertEquals(ResolvedStreamQuality(0, 0, 144, 500_000, true), custom)
            val original = StreamQualityPreset.ORIGINAL.resolveForLink(link, 280, 144)
            assertEquals(ResolvedStreamQuality(6, 0, 144, 30_000, false), original)
        }
    }

    @Test
    fun customLimitsRemainBoundedBeforeConversionToBitsPerSecond() {
        fun request(kbps: Int) = StreamQualityPreset.AUTO.resolveForLink("wan_relay", 180, 144, kbps)
        assertEquals(0, request(0).maxBitrateKbps)
        assertEquals(1_000, request(1).maxBitrateKbps)
        assertEquals(31_000, request(31_000).maxBitrateKbps)
        assertEquals(500_000, request(Int.MAX_VALUE).maxBitrateKbps)
        assertEquals(500_000_000, OpenUUConstants.MAX_STREAM_BPS)
    }
}
