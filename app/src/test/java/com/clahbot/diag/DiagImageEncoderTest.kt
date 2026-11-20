package com.clahbot.diag

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

/**
 * The image side of the storage bound.
 *
 * A diagnostic run photographs the player's game, so an image that would break
 * the size budget must be refused rather than silently truncated: a truncated
 * screenshot is misleading evidence. These tests pin the two limits the policy
 * promises — a longest-edge cap and a per-image byte cap — and prove that a
 * refused image leaves no file behind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DiagImageEncoderTest {

    private fun tempDir(): File =
        Files.createTempDirectory("clahbot-diag-images").toFile()

    private fun frame(width: Int = 2720, height: Int = 1224): Bitmap =
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

    @Test
    fun `an image larger than the edge cap is scaled down to it`() {
        val dir = tempDir()
        val policy = DiagStoragePolicy(maxImageEdgePx = 1280)
        val encoder = DiagImageEncoder(policy)

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(0, 0, 2720, 1224),
            name = "frame-1.jpg",
            dir = dir
        )

        assertNotNull("the frame must be encodable", ref)
        assertEquals(1280, ref!!.width)
        assertTrue("height must keep the aspect ratio, was ${ref.height}", ref.height in 570..582)
        assertTrue("an image under the cap must be within it", ref.bytes <= policy.maxImageBytes)
        assertEquals(ref.bytes, File(dir, "frame-1.jpg").length())
    }

    @Test
    fun `an image inside the edge cap is not scaled`() {
        val dir = tempDir()
        val policy = DiagStoragePolicy(maxImageEdgePx = 1280)
        val encoder = DiagImageEncoder(policy)

        val ref = encoder.encode(
            bitmap = frame(800, 600),
            region = DiagBox(0, 0, 800, 600),
            name = "strip-1.jpg",
            dir = dir
        )

        assertEquals(800, ref!!.width)
        assertEquals(600, ref.height)
    }

    @Test
    fun `an empty region produces no image and no file`() {
        val dir = tempDir()
        val encoder = DiagImageEncoder(DiagStoragePolicy())

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(100, 100, 100, 100),
            name = "empty.jpg",
            dir = dir
        )

        assertNull("an empty region must not become an image", ref)
        assertTrue("no file may be written for a refused image", !File(dir, "empty.jpg").exists())
    }

    @Test
    fun `a region entirely outside the frame produces no image`() {
        val dir = tempDir()
        val encoder = DiagImageEncoder(DiagStoragePolicy())

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(5000, 5000, 6000, 6000),
            name = "outside.jpg",
            dir = dir
        )

        assertNull(ref)
        assertTrue(!File(dir, "outside.jpg").exists())
    }

    @Test
    fun `a region partly outside the frame is clamped, not refused`() {
        val dir = tempDir()
        val encoder = DiagImageEncoder(DiagStoragePolicy(maxImageEdgePx = 1280))

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(-100, -100, 200, 200),
            name = "clamped.jpg",
            dir = dir
        )

        assertNotNull(ref)
        assertTrue(ref!!.width <= 200)
        assertTrue(ref.height <= 200)
        assertTrue(File(dir, "clamped.jpg").isFile)
    }

    @Test
    fun `an image over the byte cap is refused and leaves no file`() {
        val dir = tempDir()
        // 10 bytes cannot hold even a tiny JPEG, so every attempt is refused.
        val policy = DiagStoragePolicy(maxImageEdgePx = 1280, maxImageBytes = 10L)
        val encoder = DiagImageEncoder(policy)

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(0, 0, 2720, 1224),
            name = "huge.jpg",
            dir = dir
        )

        assertNull("an over-budget image must be refused outright", ref)
        assertTrue("a refused image must not be left on disk", !File(dir, "huge.jpg").exists())
    }

    @Test
    fun `the encoder never exceeds the policy byte cap for a normal frame`() {
        val dir = tempDir()
        val policy = DiagStoragePolicy()
        val encoder = DiagImageEncoder(policy)

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(0, 0, 2720, 1224),
            name = "frame-2.jpg",
            dir = dir
        )

        assertNotNull(ref)
        assertTrue(
            "encoded ${ref!!.bytes} bytes, cap ${policy.maxImageBytes}",
            ref.bytes <= policy.maxImageBytes
        )
        assertEquals(ref.bytes, File(dir, "frame-2.jpg").length())
    }

    @Test
    fun `a saved image is a real JPEG`() {
        val dir = tempDir()
        val encoder = DiagImageEncoder(DiagStoragePolicy(maxImageEdgePx = 640))

        val ref = encoder.encode(
            bitmap = frame(),
            region = DiagBox(0, 0, 2720, 1224),
            name = "frame-3.jpg",
            dir = dir
        )

        assertNotNull(ref)
        val bytes = File(dir, "frame-3.jpg").readBytes()
        assertTrue("not a JPEG: ${bytes.take(3)}", bytes.size > 3 &&
            bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte())
    }
}
