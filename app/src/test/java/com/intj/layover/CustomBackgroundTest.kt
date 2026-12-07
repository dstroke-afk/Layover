package com.intj.layover

import androidx.compose.ui.geometry.Offset
import com.intj.layover.ble.LayoverAppRuntime
import com.intj.layover.ui.screens.BACKGROUND_MAX_LONG_EDGE_PX
import com.intj.layover.ui.screens.BACKGROUND_MAX_SHORT_EDGE_PX
import com.intj.layover.ui.screens.clampBackgroundPanOffset
import com.intj.layover.ui.screens.computeBackgroundOutputSize
import com.intj.layover.ui.screens.computeBackgroundViewportGeometry
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CustomBackgroundTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun computeBackgroundViewportGeometry_coversViewportAtZeroNinetyAndFortyFiveDegrees() {
        // Portrait viewport (1080 x 2400) with landscape image (2400 x 1080)
        val atZero = computeBackgroundViewportGeometry(
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 0f
        )
        assertEquals(2400f / 1080f, atZero.coverScale, 0.001f)
        assertTrue(atZero.scaledWidth >= 1080f)
        assertEquals(2400f, atZero.scaledHeight, 0.5f)

        // Rotating 90 degrees aligns 2400x1080 perfectly to 1080x2400 with coverScale == 1f
        val atNinety = computeBackgroundViewportGeometry(
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 90f
        )
        assertEquals(1f, atNinety.coverScale, 0.001f)
        assertEquals(2400f, atNinety.scaledWidth, 0.5f)
        assertEquals(1080f, atNinety.scaledHeight, 0.5f)

        // At 45 degrees, rotated image still covers all 4 viewport corners
        val atFortyFive = computeBackgroundViewportGeometry(
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 45f
        )
        assertTrue(atFortyFive.scaledWidth >= atFortyFive.requiredLocalWidth - 0.1f)
        assertTrue(atFortyFive.scaledHeight >= atFortyFive.requiredLocalHeight - 0.1f)

        // Zoom clamps cleanly to [1f, 5f]
        val clampedHigh = computeBackgroundViewportGeometry(
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 12f,
            rotationDegrees = 0f
        )
        assertEquals(1080f * 5f, clampedHigh.scaledWidth, 0.5f)
    }

    @Test
    fun clampBackgroundPanOffset_restrictsPanWithinImageBoundsAtZeroAndNinetyDegrees() {
        // Exact match at zoom = 1f -> zero pan allowed
        val zeroSlack = clampBackgroundPanOffset(
            rawPan = Offset(250f, -400f),
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 1f,
            rotationDegrees = 0f
        )
        assertEquals(0f, zeroSlack.x, 0.01f)
        assertEquals(0f, zeroSlack.y, 0.01f)

        // At zoom = 2f on 1080x2400 -> scaled is 2160x4800, max pan is (540, 1200)
        val zoomedClamp = clampBackgroundPanOffset(
            rawPan = Offset(900f, -2000f),
            srcWidth = 1080f,
            srcHeight = 2400f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 2f,
            rotationDegrees = 0f
        )
        assertEquals(540f, zoomedClamp.x, 0.1f)
        assertEquals(-1200f, zoomedClamp.y, 0.1f)

        // Landscape 2400x1080 rotated 90 deg on 1080x2400 viewport at zoom = 2f -> max screen pan (540, 1200)
        val rotatedClamp = clampBackgroundPanOffset(
            rawPan = Offset(-999f, 1999f),
            srcWidth = 2400f,
            srcHeight = 1080f,
            viewportWidth = 1080f,
            viewportHeight = 2400f,
            zoom = 2f,
            rotationDegrees = 90f
        )
        assertEquals(-540f, rotatedClamp.x, 0.5f)
        assertEquals(1200f, rotatedClamp.y, 0.5f)
    }

    @Test
    fun computeBackgroundOutputSize_preservesAspectRatioAndCapsEdges() {
        // High-DPI tall phone (1440 x 3120) -> capped to 1080 short edge
        val highDpi = computeBackgroundOutputSize(1440, 3120)
        assertEquals(BACKGROUND_MAX_SHORT_EDGE_PX, highDpi.first)
        assertEquals(2340, highDpi.second)
        assertTrue(highDpi.second <= BACKGROUND_MAX_LONG_EDGE_PX)

        // Standard 1080 x 2400 -> unchanged
        val standard = computeBackgroundOutputSize(1080, 2400)
        assertEquals(1080 to 2400, standard)

        // Smaller screen (720 x 1280) -> never upscaled
        val small = computeBackgroundOutputSize(720, 1280)
        assertEquals(720 to 1280, small)

        // Ultra-tall screen (1080 x 3000) -> capped by long edge (2400)
        val ultraTall = computeBackgroundOutputSize(1080, 3000)
        assertEquals(864, ultraTall.first)
        assertEquals(BACKGROUND_MAX_LONG_EDGE_PX, ultraTall.second)
    }

    @Test
    fun customBackgroundPersistence_writeHydrateReplaceAndClear_roundTripsCleanly() {
        val fakeFilesDir = tempFolder.newFolder("files")
        val initialBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 4)

        // Before saving -> target file does not exist and hydration returns null
        val targetPath = LayoverAppRuntime.customBackgroundFile(fakeFilesDir)
        assertFalse(targetPath.exists())
        assertEquals("layover_background", targetPath.parentFile?.name)
        assertEquals("app_background.jpg", targetPath.name)
        assertEquals(
            null to 0L,
            LayoverAppRuntime.resolveHydratedCustomBackground(targetPath.absolutePath, 1234L)
        )

        // Save creates parent dir and writes bytes
        val saved = LayoverAppRuntime.writeCustomBackgroundBytes(fakeFilesDir, initialBytes)
        assertNotNull(saved)
        assertEquals(targetPath.absolutePath, saved!!.absolutePath)
        assertTrue(saved.exists())
        assertArrayEquals(initialBytes, saved.readBytes())

        // Hydration succeeds when file exists
        val hydrated = LayoverAppRuntime.resolveHydratedCustomBackground(saved.absolutePath, 999_001L)
        assertEquals(saved.absolutePath, hydrated.first)
        assertEquals(999_001L, hydrated.second)

        // Replacing overwrites cleanly
        val replacedBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 8, 7, 6, 5)
        val replaced = LayoverAppRuntime.writeCustomBackgroundBytes(fakeFilesDir, replacedBytes)
        assertNotNull(replaced)
        assertArrayEquals(replacedBytes, replaced!!.readBytes())

        // Clearing deletes the file and subsequent hydration resets to null
        assertTrue(LayoverAppRuntime.deleteCustomBackgroundFile(fakeFilesDir))
        assertFalse(saved.exists())
        val afterClear = LayoverAppRuntime.resolveHydratedCustomBackground(saved.absolutePath, 999_002L)
        assertNull(afterClear.first)
        assertEquals(0L, afterClear.second)
    }
}
