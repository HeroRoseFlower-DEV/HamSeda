package com.hamseda.walkie.ui.screens

import org.junit.Assert.assertEquals
import org.junit.Test

class AttachmentPreviewSampleSizeTest {

    @Test
    fun smallImagesAreNotDownsampled() {
        assertEquals(1, attachmentPreviewSampleSize(width = 480, height = 320))
    }

    @Test
    fun landscapeImagesAreDownsampledToThePreviewEdge() {
        assertEquals(8, attachmentPreviewSampleSize(width = 4096, height = 2048))
    }

    @Test
    fun portraitImagesUseTheirLongestEdgeForSampling() {
        assertEquals(8, attachmentPreviewSampleSize(width = 1200, height = 2400))
    }

    @Test
    fun invalidDimensionsUseTheSafeDefault() {
        assertEquals(1, attachmentPreviewSampleSize(width = 0, height = 2400))
        assertEquals(1, attachmentPreviewSampleSize(width = 1200, height = -1))
        assertEquals(1, attachmentPreviewSampleSize(width = 1200, height = 2400, maxDimension = 0))
    }

    @Test
    fun exactPreviewEdgeDoesNotNeedDownsampling() {
        assertEquals(1, attachmentPreviewSampleSize(width = 512, height = 512))
    }
}
