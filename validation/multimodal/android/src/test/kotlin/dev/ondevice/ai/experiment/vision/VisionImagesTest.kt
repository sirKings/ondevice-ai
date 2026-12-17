package dev.ondevice.ai.experiment.vision

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class VisionImagesTest {
    @Test
    fun keepsSmallPhotosAndBoundsLargePhotosInEitherOrientation() {
        assertEquals(1, visionImageSampleSize(640, 480))
        assertEquals(1, visionImageSampleSize(1_024, 1_024))
        assertEquals(2, visionImageSampleSize(1_025, 1_024))
        assertEquals(4, visionImageSampleSize(2_049, 1_024))
        assertEquals(4, visionImageSampleSize(4_032, 3_024))
        assertEquals(4, visionImageSampleSize(3_024, 4_032))
        assertEquals(16, visionImageSampleSize(16_384, 16_384))
    }

    @Test
    fun rejectsUnknownOrUnsupportedDimensionsBeforeDecode() {
        assertFailsWith<IllegalArgumentException> { visionImageSampleSize(0, 100) }
        assertFailsWith<IllegalArgumentException> { visionImageSampleSize(100, -1) }
        assertFailsWith<IllegalArgumentException> { visionImageSampleSize(16_385, 100) }
    }
}
