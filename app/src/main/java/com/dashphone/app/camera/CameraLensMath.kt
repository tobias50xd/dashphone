package com.dashphone.app.camera

import java.util.Locale
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Calculates the stock-camera-style zoom factor of a candidate lens relative to the main lens.
 * Focal length is normalized by sensor diagonal so cameras with different sensor sizes can be
 * compared. For example, an ultrawide with roughly 60% of the main camera's equivalent focal
 * length is presented as 0.6×.
 */
internal fun relativeZoomFactor(
    mainSensorWidth: Float,
    mainSensorHeight: Float,
    mainFocalLength: Float,
    candidateSensorWidth: Float,
    candidateSensorHeight: Float,
    candidateFocalLength: Float,
): Float? {
    val mainDiagonal = hypot(mainSensorWidth.toDouble(), mainSensorHeight.toDouble()).toFloat()
    val candidateDiagonal = hypot(
        candidateSensorWidth.toDouble(),
        candidateSensorHeight.toDouble(),
    ).toFloat()
    if (mainDiagonal <= 0f || candidateDiagonal <= 0f ||
        mainFocalLength <= 0f || candidateFocalLength <= 0f
    ) return null

    val mainEquivalent = mainFocalLength / mainDiagonal
    val candidateEquivalent = candidateFocalLength / candidateDiagonal
    return (candidateEquivalent / mainEquivalent).takeIf { it.isFinite() && it > 0f }
}

internal fun zoomLabel(zoomFactor: Float): String {
    val roundedTenths = (zoomFactor * 10f).roundToInt().coerceIn(1, 9)
    return String.format(Locale.US, "%.1f×", roundedTenths / 10f)
}
