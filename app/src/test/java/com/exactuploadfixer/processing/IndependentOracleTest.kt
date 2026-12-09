package com.exactuploadfixer.processing

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import com.exactuploadfixer.domain.FitMode
import com.exactuploadfixer.domain.FixConstraints
import com.exactuploadfixer.domain.FixFailure
import com.exactuploadfixer.domain.FixResult
import com.exactuploadfixer.domain.PRESETS
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Independent oracle verification suite for [ImageProcessor].
 *
 * Every test decodes the actual emitted bytes independently (via [BitmapFactory],
 * magic-byte inspection, and [ExifInterface]) without trusting internal solver
 * reports, and verifies source immutability, EXIF/GPS metadata stripping,
 * format matrix, and explicit rejection of invalid/impossible inputs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IndependentOracleTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val cleanup = mutableListOf<File>()
    private val processor = ImageProcessor(context)

    @After
    fun tearDown() {
        cleanup.forEach { it.delete() }
        cleanup.clear()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun buildPatternBitmap(width: Int, height: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint()
        val step = maxOf(1, minOf(width, height) / 40)
        for (y in 0 until height step step) {
            for (x in 0 until width step step) {
                paint.color = Color.rgb(
                    (x * 255 / maxOf(1, width)),
                    (y * 255 / maxOf(1, height)),
                    ((x + y) * 255 / maxOf(1, width + height))
                )
                canvas.drawRect(x.toFloat(), y.toFloat(), (x + step).toFloat(), (y + step).toFloat(), paint)
            }
        }
        return bmp
    }

    private fun writeImageFile(
        name: String,
        ext: String,
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat,
        quality: Int = 92
    ): File {
        val bmp = buildPatternBitmap(width, height)
        val file = File(context.cacheDir, "${name}_${System.nanoTime()}.$ext")
        FileOutputStream(file).use { bmp.compress(format, quality, it) }
        bmp.recycle()
        cleanup += file
        return file
    }

    private fun writeBytesFile(name: String, ext: String, bytes: ByteArray): File {
        val file = File(context.cacheDir, "${name}_${System.nanoTime()}.$ext")
        file.writeBytes(bytes)
        cleanup += file
        return file
    }

    private fun sha256(bytes: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(bytes)

    private suspend fun Flow<FixResult>.terminal(): FixResult =
        toList().last { it is FixResult.Success || it is FixResult.Degraded || it is FixResult.Failure }

    private fun assertValidJpegOracle(
        bytes: ByteArray,
        expectedWidth: Int? = null,
        expectedHeight: Int? = null,
        maxBytes: Long,
        minBytes: Long = 0L
    ) {
        assertTrue("JPEG must have at least 4 bytes", bytes.size >= 4)
        // SOI marker: FF D8 FF
        assertEquals(0xFF.toByte(), bytes[0])
        assertEquals(0xD8.toByte(), bytes[1])
        assertEquals(0xFF.toByte(), bytes[2])
        // EOI marker: FF D9
        assertEquals(0xFF.toByte(), bytes[bytes.size - 2])
        assertEquals(0xD9.toByte(), bytes[bytes.size - 1])

        assertTrue("actual bytes ${bytes.size} must be <= maxBytes $maxBytes", bytes.size.toLong() <= maxBytes)
        assertTrue("actual bytes ${bytes.size} must be >= minBytes $minBytes", bytes.size.toLong() >= minBytes)

        val opts = BitmapFactory.Options()
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        assertNotNull("emitted bytes must decode independently", decoded)
        try {
            assertEquals("image/jpeg", opts.outMimeType)
            if (expectedWidth != null) assertEquals(expectedWidth, decoded!!.width)
            if (expectedHeight != null) assertEquals(expectedHeight, decoded!!.height)
        } finally {
            decoded?.recycle()
        }
    }

    // ── Metadata & Privacy Stripping Oracle ───────────────────────────────────

    @Test
    fun outputStripsSensitiveExifAndGpsAndNormalizesOrientation() = runBlocking {
        // Create 800x400 source with EXIF orientation 6 (90° CW -> upright is 400x800)
        // and sensitive GPS/camera/date metadata.
        val file = writeImageFile("exif_gps_src", "jpg", 800, 400, Bitmap.CompressFormat.JPEG)
        val exif = ExifInterface(file.absolutePath)
        exif.setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        exif.setAttribute(ExifInterface.TAG_MAKE, "TestCameraCorp")
        exif.setAttribute(ExifInterface.TAG_MODEL, "Model-X")
        exif.setAttribute(ExifInterface.TAG_DATETIME, "2026:12:08 12:00:00")
        exif.setAttribute(ExifInterface.TAG_SOFTWARE, "SecretEditor 1.0")
        exif.setAttribute(ExifInterface.TAG_USER_COMMENT, "Private comment")
        exif.setLatLong(37.7749, -122.4194)
        exif.saveAttributes()

        val sourceHashBefore = sha256(file.readBytes())
        val sourceSizeBefore = file.length()

        val result = processor.process(
            Uri.fromFile(file),
            FixConstraints.fromKb(200L)
        ).terminal()

        assertTrue("expected Success, got $result", result is FixResult.Success)
        val img = (result as FixResult.Success).image

        // Source immutability
        assertEquals(sourceSizeBefore, file.length())
        assertArrayEquals(sourceHashBefore, sha256(file.readBytes()))

        // Independent decode + upright orientation (400x800)
        assertValidJpegOracle(img.bytes, expectedWidth = 400, expectedHeight = 800, maxBytes = 200_000L)

        // Independent EXIF inspection on emitted bytes
        val outExif = ExifInterface(ByteArrayInputStream(img.bytes))
        assertNull("GPS latitude must be stripped", outExif.getAttribute(ExifInterface.TAG_GPS_LATITUDE))
        assertNull("GPS longitude must be stripped", outExif.getAttribute(ExifInterface.TAG_GPS_LONGITUDE))
        assertNull("Camera Make must be stripped", outExif.getAttribute(ExifInterface.TAG_MAKE))
        assertNull("Camera Model must be stripped", outExif.getAttribute(ExifInterface.TAG_MODEL))
        assertNull("DateTime must be stripped", outExif.getAttribute(ExifInterface.TAG_DATETIME))
        assertNull("Software must be stripped", outExif.getAttribute(ExifInterface.TAG_SOFTWARE))
        assertNull("UserComment must be stripped", outExif.getAttribute(ExifInterface.TAG_USER_COMMENT))
        val outOrientation = outExif.getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_UNDEFINED
        )
        assertTrue(
            "Output orientation must be NORMAL or UNDEFINED, was $outOrientation",
            outOrientation == ExifInterface.ORIENTATION_UNDEFINED ||
                outOrientation == ExifInterface.ORIENTATION_NORMAL
        )
    }

    // ── Format Matrix Oracle ──────────────────────────────────────────────────

    @Test
    @Suppress("DEPRECATION")
    fun webpInput_convertsToValidJpegWithinCap() = runBlocking {
        val file = writeImageFile("webp_src", "webp", 900, 600, Bitmap.CompressFormat.WEBP, 90)
        val result = processor.process(
            Uri.fromFile(file),
            FixConstraints.fromKb(150L, width = 450, height = 300)
        ).terminal()

        assertTrue("expected Success, got $result", result is FixResult.Success)
        val img = (result as FixResult.Success).image
        assertValidJpegOracle(img.bytes, expectedWidth = 450, expectedHeight = 300, maxBytes = 150_000L)
    }

    @Test
    fun pngInput_convertsToValidJpegWithinCap() = runBlocking {
        val file = writeImageFile("png_src", "png", 800, 800, Bitmap.CompressFormat.PNG, 100)
        val result = processor.process(
            Uri.fromFile(file),
            FixConstraints.fromKb(120L, width = 400, height = 400)
        ).terminal()

        assertTrue("expected Success, got $result", result is FixResult.Success)
        val img = (result as FixResult.Success).image
        assertValidJpegOracle(img.bytes, expectedWidth = 400, expectedHeight = 400, maxBytes = 120_000L)
    }

    // ── All Presets Oracle ────────────────────────────────────────────────────

    @Test
    fun allPresets_produceIndependentlyVerifiedOutputsWithinBounds() = runBlocking {
        val source = writeImageFile("presets_src", "jpg", 1800, 1400, Bitmap.CompressFormat.JPEG, 95)
        for (preset in PRESETS) {
            val result = processor.process(
                Uri.fromFile(source),
                FixConstraints.fromPreset(preset)
            ).terminal()
            assertTrue("preset ${preset.id} failed: $result", result.isSuccess)
            val img = when (result) {
                is FixResult.Success -> result.image
                is FixResult.Degraded -> result.image
                else -> throw AssertionError()
            }
            assertValidJpegOracle(
                bytes = img.bytes,
                expectedWidth = preset.width,
                expectedHeight = preset.height,
                maxBytes = preset.maxBytes,
                minBytes = preset.minBytes
            )
        }
    }

    // ── Extreme Aspect Ratio Oracle ───────────────────────────────────────────

    @Test
    fun extremeAspectRatio_cropAndFitPadProduceExactTargetWithoutOom() = runBlocking {
        val banner = writeImageFile("banner_src", "jpg", 2400, 48, Bitmap.CompressFormat.JPEG, 90)
        for (mode in listOf(FitMode.CROP, FitMode.FIT_PAD)) {
            val result = processor.process(
                Uri.fromFile(banner),
                FixConstraints(
                    maxBytes = 200_000L,
                    targetWidth = 400,
                    targetHeight = 400,
                    fitMode = mode
                )
            ).terminal()
            assertTrue("mode $mode failed: $result", result.isSuccess)
            val img = when (result) {
                is FixResult.Success -> result.image
                is FixResult.Degraded -> result.image
                else -> throw AssertionError()
            }
            assertValidJpegOracle(img.bytes, expectedWidth = 400, expectedHeight = 400, maxBytes = 200_000L)
        }
    }

    // ── Negative Cases Oracle ─────────────────────────────────────────────────

    @Test
    fun invalidMaxBytes_returnsInvalidInputFailure() = runBlocking {
        val src = writeImageFile("neg_max", "jpg", 200, 200, Bitmap.CompressFormat.JPEG)
        for (badMax in listOf(0L, -1L, -5000L)) {
            val result = processor.process(Uri.fromFile(src), FixConstraints(maxBytes = badMax)).terminal()
            assertEquals("maxBytes=$badMax must fail with InvalidInput", FixResult.Failure(FixFailure.InvalidInput), result)
        }
    }

    @Test
    fun minBytesExceedingMaxBytes_returnsInvalidInputFailure() = runBlocking {
        val src = writeImageFile("neg_minmax", "jpg", 200, 200, Bitmap.CompressFormat.JPEG)
        val result = processor.process(
            Uri.fromFile(src),
            FixConstraints(maxBytes = 50_000L, minBytes = 60_000L)
        ).terminal()
        assertEquals(FixResult.Failure(FixFailure.InvalidInput), result)
    }

    @Test
    fun invalidDimensions_returnsInvalidTargetDimensionsFailure() = runBlocking {
        val src = writeImageFile("neg_dims", "jpg", 200, 200, Bitmap.CompressFormat.JPEG)
        val badConstraints = listOf(
            FixConstraints(maxBytes = 100_000L, targetWidth = 400, targetHeight = null),
            FixConstraints(maxBytes = 100_000L, targetWidth = null, targetHeight = 400),
            FixConstraints(maxBytes = 100_000L, targetWidth = 0, targetHeight = 400),
            FixConstraints(maxBytes = 100_000L, targetWidth = 400, targetHeight = -10)
        )
        for (c in badConstraints) {
            val result = processor.process(Uri.fromFile(src), c).terminal()
            assertEquals("constraints=$c must fail with InvalidTargetDimensions", FixResult.Failure(FixFailure.InvalidTargetDimensions), result)
        }
    }

    @Test
    fun corruptJpegAndEmptyFile_returnDecodeFailed() = runBlocking {
        // JPEG magic bytes followed by garbage
        val corrupt = writeBytesFile("corrupt", "jpg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x01, 0x02))
        val corruptResult = processor.process(Uri.fromFile(corrupt), FixConstraints.fromKb(100L)).terminal()
        assertEquals(FixResult.Failure(FixFailure.DecodeFailed), corruptResult)

        // 0-byte file
        val empty = writeBytesFile("empty", "jpg", ByteArray(0))
        val emptyResult = processor.process(Uri.fromFile(empty), FixConstraints.fromKb(100L)).terminal()
        assertEquals(FixResult.Failure(FixFailure.DecodeFailed), emptyResult)
    }

    @Test
    fun unsupportedFormatRenamedToJpg_returnsUnsupportedMimeType() = runBlocking {
        val gifBytes = "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000\u0000;".toByteArray(Charsets.US_ASCII)
        val fakeJpg = writeBytesFile("fake", "jpg", gifBytes)
        val result = processor.process(Uri.fromFile(fakeJpg), FixConstraints.fromKb(100L)).terminal()
        assertEquals(FixResult.Failure(FixFailure.UnsupportedMimeType), result)
    }

    @Test
    fun impossibleByteCapWithFixedDimensions_returnsCompressionFailure() = runBlocking {
        val src = writeImageFile("impossible_fixed", "jpg", 600, 600, Bitmap.CompressFormat.JPEG)
        val result = processor.process(
            Uri.fromFile(src),
            FixConstraints(maxBytes = 10L, targetWidth = 400, targetHeight = 400)
        ).terminal()
        assertEquals(FixResult.Failure(FixFailure.CompressionCouldNotMeetMaxSize), result)
    }
}
