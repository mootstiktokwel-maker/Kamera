package com.gwix.r30.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.SegmentationMask
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayInputStream
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

object PortraitProcessor {
    private val worker = Executors.newSingleThreadExecutor()

    fun process(context: Context, uri: Uri, onDone: (Boolean) -> Unit) {
        val appContext = context.applicationContext
        val main = ContextCompat.getMainExecutor(appContext)

        worker.execute {
            var bitmap: Bitmap? = null
            var segmenter: com.google.mlkit.vision.segmentation.Segmenter? = null
            try {
                val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Foto tidak bisa dibaca")
                val raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    ?: error("Format foto tidak valid")
                val rotation = runCatching {
                    ExifInterface(ByteArrayInputStream(bytes)).rotationDegrees
                }.getOrDefault(0)
                bitmap = if (rotation != 0) {
                    val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
                    Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true).also {
                        if (it !== raw) raw.recycle()
                    }
                } else raw

                val options = SelfieSegmenterOptions.Builder()
                    .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                    .build()
                val currentSegmenter = Segmentation.getClient(options)
                segmenter = currentSegmenter
                val activeBitmap = bitmap ?: error("Foto tidak tersedia")
                val task = currentSegmenter.process(InputImage.fromBitmap(activeBitmap, 0))
                task.addOnSuccessListener(main) { mask ->
                    worker.execute {
                        val success = try {
                            applyPortraitBlur(activeBitmap, mask)
                            val output = appContext.contentResolver.openOutputStream(uri, "w")
                                ?: error("Tidak bisa menulis foto Portrait")
                            output.use {
                                if (!activeBitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) {
                                    error("Gagal menyimpan hasil Portrait")
                                }
                            }
                            true
                        } catch (_: Throwable) {
                            false
                        } finally {
                            activeBitmap.recycle()
                            runCatching { currentSegmenter.close() }
                        }
                        main.execute { onDone(success) }
                    }
                }.addOnFailureListener(main) {
                    activeBitmap.recycle()
                    runCatching { currentSegmenter.close() }
                    onDone(false)
                }
            } catch (_: Throwable) {
                bitmap?.recycle()
                runCatching { segmenter?.close() }
                main.execute { onDone(false) }
            }
        }
    }

    private fun applyPortraitBlur(source: Bitmap, mask: SegmentationMask) {
        val width = source.width
        val height = source.height
        val maskWidth = mask.width
        val maskHeight = mask.height
        val maskBuffer = mask.buffer.duplicate().order(ByteOrder.nativeOrder())
        val expectedBytes = maskWidth * maskHeight * 4
        require(maskBuffer.capacity() >= expectedBytes) { "Mask Portrait tidak lengkap" }

        var foregroundSamples = 0
        val sampleStepX = max(1, maskWidth / 80)
        val sampleStepY = max(1, maskHeight / 80)
        for (y in 0 until maskHeight step sampleStepY) {
            for (x in 0 until maskWidth step sampleStepX) {
                val confidence = maskBuffer.getFloat((y * maskWidth + x) * 4)
                if (confidence >= 0.5f) foregroundSamples++
            }
        }
        val totalSamples = ((maskWidth + sampleStepX - 1) / sampleStepX) *
            ((maskHeight + sampleStepY - 1) / sampleStepY)
        val coverage = foregroundSamples.toFloat() / max(1, totalSamples)
        require(coverage in 0.02f..0.92f) { "Subjek tidak terdeteksi dengan jelas" }

        val smallWidth = min(900, width)
        val smallHeight = max(1, (height.toFloat() * smallWidth / width).toInt())
        val small = Bitmap.createScaledBitmap(source, smallWidth, smallHeight, true)
        var pixels = IntArray(smallWidth * smallHeight)
        small.getPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        if (small !== source) small.recycle()
        repeat(3) { pixels = boxBlur(pixels, smallWidth, smallHeight, 10) }
        val blurredSmall = Bitmap.createBitmap(smallWidth, smallHeight, Bitmap.Config.ARGB_8888)
        blurredSmall.setPixels(pixels, 0, smallWidth, 0, 0, smallWidth, smallHeight)
        val blurred = Bitmap.createScaledBitmap(blurredSmall, width, height, true)
        blurredSmall.recycle()

        val result = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val rowSource = IntArray(width)
        val rowBackground = IntArray(width)
        val rowOutput = IntArray(width)
        for (y in 0 until height) {
            source.getPixels(rowSource, 0, width, 0, y, width, 1)
            blurred.getPixels(rowBackground, 0, width, 0, y, width, 1)
            val maskY = min(maskHeight - 1, (y.toLong() * maskHeight / height).toInt())
            for (x in 0 until width) {
                val maskX = min(maskWidth - 1, (x.toLong() * maskWidth / width).toInt())
                val confidence = maskBuffer.getFloat((maskY * maskWidth + maskX) * 4)
                val alpha = ((confidence - 0.28f) / 0.48f).coerceIn(0f, 1f)
                rowOutput[x] = blend(rowBackground[x], rowSource[x], alpha)
            }
            result.setPixels(rowOutput, 0, width, 0, y, width, 1)
        }
        blurred.recycle()
        result.copyTo(source)
    }

    private fun blend(background: Int, foreground: Int, alpha: Float): Int {
        val inverse = 1f - alpha
        val a = 0xFF shl 24
        val r = (((background shr 16 and 0xFF) * inverse) + ((foreground shr 16 and 0xFF) * alpha)).toInt()
        val g = (((background shr 8 and 0xFF) * inverse) + ((foreground shr 8 and 0xFF) * alpha)).toInt()
        val b = (((background and 0xFF) * inverse) + ((foreground and 0xFF) * alpha)).toInt()
        return a or (r.coerceIn(0, 255) shl 16) or (g.coerceIn(0, 255) shl 8) or b.coerceIn(0, 255)
    }

    private fun boxBlur(input: IntArray, width: Int, height: Int, radius: Int): IntArray {
        val horizontal = IntArray(input.size)
        val output = IntArray(input.size)
        val span = radius * 2 + 1

        for (y in 0 until height) {
            var red = 0
            var green = 0
            var blue = 0
            for (offset in -radius..radius) {
                val pixel = input[y * width + offset.coerceIn(0, width - 1)]
                red += pixel shr 16 and 0xFF
                green += pixel shr 8 and 0xFF
                blue += pixel and 0xFF
            }
            for (x in 0 until width) {
                horizontal[y * width + x] = (0xFF shl 24) or
                    ((red / span) shl 16) or ((green / span) shl 8) or (blue / span)
                val remove = input[y * width + (x - radius).coerceIn(0, width - 1)]
                val add = input[y * width + (x + radius + 1).coerceIn(0, width - 1)]
                red += (add shr 16 and 0xFF) - (remove shr 16 and 0xFF)
                green += (add shr 8 and 0xFF) - (remove shr 8 and 0xFF)
                blue += (add and 0xFF) - (remove and 0xFF)
            }
        }

        for (x in 0 until width) {
            var red = 0
            var green = 0
            var blue = 0
            for (offset in -radius..radius) {
                val pixel = horizontal[offset.coerceIn(0, height - 1) * width + x]
                red += pixel shr 16 and 0xFF
                green += pixel shr 8 and 0xFF
                blue += pixel and 0xFF
            }
            for (y in 0 until height) {
                output[y * width + x] = (0xFF shl 24) or
                    ((red / span) shl 16) or ((green / span) shl 8) or (blue / span)
                val remove = horizontal[(y - radius).coerceIn(0, height - 1) * width + x]
                val add = horizontal[(y + radius + 1).coerceIn(0, height - 1) * width + x]
                red += (add shr 16 and 0xFF) - (remove shr 16 and 0xFF)
                green += (add shr 8 and 0xFF) - (remove shr 8 and 0xFF)
                blue += (add and 0xFF) - (remove and 0xFF)
            }
        }
        return output
    }

    private fun Bitmap.copyTo(target: Bitmap) {
        if (target.config != Bitmap.Config.ARGB_8888 || width != target.width || height != target.height) return
        val row = IntArray(width)
        for (y in 0 until height) {
            getPixels(row, 0, width, 0, y, width, 1)
            target.setPixels(row, 0, width, 0, y, width, 1)
        }
        recycle()
    }
}
