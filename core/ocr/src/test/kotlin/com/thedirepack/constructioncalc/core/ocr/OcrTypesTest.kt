package com.thedirepack.constructioncalc.core.ocr

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class OcrTypesTest {

    @Test
    fun coordinateTransformRoundTripsDeskewedBox() {
        val transform = OcrCoordinateTransform(
            scaleX = 2.0,
            scaleY = 2.0,
            targetWidth = 1000.0,
            targetHeight = 800.0,
            deskewDegrees = 4.5,
            pivotX = 1000.0,
            pivotY = 800.0,
        )
        val origX = 1200.0
        val origY = 920.0
        val rad = 4.5 * PI / 180.0
        val dx = origX - 1000.0
        val dy = origY - 800.0
        val rotX = 1000.0 + dx * cos(rad) + dy * sin(rad)
        val rotY = 800.0 - dx * sin(rad) + dy * cos(rad)

        val mapped = transform.mapBitmapBox(rotX - 1.0, rotY - 1.0, rotX + 1.0, rotY + 1.0)
        assertNotNull(mapped)
        assertEquals(origX / 2.0, mapped!!.centerX, 0.2)
        assertEquals(origY / 2.0, mapped.centerY, 0.2)
    }

    @Test
    fun skewAngleConsensusFoldsVerticalsAndRejectsNoise() {
        val skewed = listOf(-3.4, -3.5, -3.6, -3.5, 86.5, 86.6, -93.4, -93.5)
        assertEquals(-3.5, computeDominantSkewAngle(skewed), 0.15)
        assertEquals(0.0, computeDominantSkewAngle(listOf(0.1, -0.2, 0.0, 0.2, 90.0, -90.0)), 0.001)
    }
}
