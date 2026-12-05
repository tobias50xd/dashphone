package com.dashphone.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CameraLensMathTest {
    @Test
    fun `normalizes focal length for cameras with different sensor sizes`() {
        val zoom = relativeZoomFactor(
            mainSensorWidth = 8f,
            mainSensorHeight = 6f,
            mainFocalLength = 6f,
            candidateSensorWidth = 4.8f,
            candidateSensorHeight = 3.6f,
            candidateFocalLength = 2.2f,
        )

        assertEquals(0.61f, zoom!!, 0.01f)
        assertEquals("0.6×", zoomLabel(zoom))
    }

    @Test
    fun `rejects incomplete camera metadata`() {
        assertNull(
            relativeZoomFactor(
                mainSensorWidth = 0f,
                mainSensorHeight = 0f,
                mainFocalLength = 0f,
                candidateSensorWidth = 4f,
                candidateSensorHeight = 3f,
                candidateFocalLength = 2f,
            ),
        )
    }

    @Test
    fun `rounds stock camera style zoom labels to one decimal`() {
        assertEquals("0.5×", zoomLabel(0.54f))
        assertEquals("0.6×", zoomLabel(0.57f))
        assertEquals("0.7×", zoomLabel(0.66f))
    }
}
