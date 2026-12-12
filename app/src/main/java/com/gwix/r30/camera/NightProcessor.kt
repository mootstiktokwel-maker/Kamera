package com.gwix.r30.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Night Sight multi-frame (mirip konsep GCam):
 * 1. ambil beberapa frame, jumlahnya menyesuaikan gelapnya scene,
 * 2. sejajarkan frame (kompensasi goyangan tangan),
 * 3. rata-ratakan untuk membuang noise,
 * 4. angkat kecerahan dengan tone mapping yang disesuaikan dengan gelapnya foto.
 */
object NightProcessor {
    private const val TAG = "GwixNight"
    private val worker = Executors.newSingleThreadExecutor()

    class Frame(val jpeg: ByteArray, val rotation: Int, val crop: Rect? = null)

    /** Pengaturan HDR+: ev = kompensasi eksposur yang dipakai saat frame diambil (<= 0). */
    class HdrSettings(val ev: Float, val enhanced: Boolean)

    private class Luma(val w: Int, val h: Int, val v: IntArray)

    private val srgbToLinear = FloatArray(256) { (it / 255.0).pow(2.2).toFloat() }

    /** Makin gelap scene, makin banyak frame (3..8) dan makin lama waktunya. */
    fun framesFor(meanLuma: Float): Int {
        val darkness = (1f - meanLuma / 120f).coerceIn(0f, 1f)
        return 3 + Math.round(darkness * 5f)
    }

    /** Rata-rata kecerahan 0..255 dari satu frame JPEG. */
    fun meanLuma(jpeg: ByteArray): Float {
        val luma = lumaOf(jpeg, 8) ?: return 128f
        var sum = 0L
        for (v in luma.v) sum += v
        return sum.toFloat() / max(1, luma.v.size)
    }

    fun process(context: Context, frames: List<Frame>, hdr: HdrSettings?, onDone: (Uri?, String?) -> Unit) {
        val app = context.applicationContext
        val main = ContextCompat.getMainExecutor(app)
        worker.execute {
            var uri: Uri? = null
            var error: String? = null
            try {
                uri = stack(app, frames, hdr)
            } catch (t: Throwable) {
                Log.e(TAG, "Night stacking failed", t)
                error = t.javaClass.simpleName + ": " + (t.message ?: "unknown")
            }
            main.execute { onDone(uri, error) }
        }
    }

    private fun decode(jpeg: ByteArray, sample: Int): Bitmap? {
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
    }

    private fun lumaOf(jpeg: ByteArray, sample: Int): Luma? {
        val bitmap = decode(jpeg, sample) ?: return null
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        bitmap.recycle()
        val out = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            out[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }
        return Luma(w, h, out)
    }

    /** Selisih rata-rata jika cur digeser (dx, dy) terhadap ref. */
    private fun sad(ref: Luma, cur: Luma, dx: Int, dy: Int, stride: Int): Float {
        val w = ref.w
        val h = ref.h
        val x0 = max(0, -dx)
        val x1 = min(w, w - dx)
        val y0 = max(0, -dy)
        val y1 = min(h, h - dy)
        if (x1 - x0 < w / 2 || y1 - y0 < h / 2) return Float.MAX_VALUE
        var sum = 0L
        var count = 0
        var y = y0
        while (y < y1) {
            val refBase = y * w
            val curBase = (y + dy) * w + dx
            var x = x0
            while (x < x1) {
                sum += abs(ref.v[refBase + x] - cur.v[curBase + x])
                count++
                x += stride
            }
            y += stride
        }
        return sum.toFloat() / max(1, count)
    }

    private fun search(ref: Luma, cur: Luma, cx: Int, cy: Int, radius: Int, stride: Int): IntArray {
        val centerScore = sad(ref, cur, cx, cy, stride)
        var best = centerScore
        var bx = cx
        var by = cy
        for (dy in (cy - radius)..(cy + radius)) {
            for (dx in (cx - radius)..(cx + radius)) {
                val score = sad(ref, cur, dx, dy, stride)
                if (score < best) {
                    best = score
                    bx = dx
                    by = dy
                }
            }
        }
        // Di scene sangat gelap noise bisa menipu pencarian; hanya terima jika jelas lebih baik.
        return if (best < centerScore * 0.98f) intArrayOf(bx, by) else intArrayOf(cx, cy)
    }

    private fun stack(context: Context, input: List<Frame>, hdr: HdrSettings?): Uri {
        require(input.isNotEmpty()) { "Tidak ada frame" }
        val ref = input[0]
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(ref.jpeg, 0, ref.jpeg.size, bounds)
        val fullWidth = bounds.outWidth
        val fullHeight = bounds.outHeight
        require(fullWidth > 0 && fullHeight > 0) { "Frame tidak valid" }
        // Area foto sesuai rasio yang dipilih (viewport kamera), dalam koordinat JPEG.
        val cropRect = ref.crop?.takeIf {
            it.left >= 0 && it.top >= 0 && it.right <= fullWidth && it.bottom <= fullHeight &&
                it.width() > 0 && it.height() > 0
        } ?: Rect(0, 0, fullWidth, fullHeight)
        val width = cropRect.width()
        val height = cropRect.height()

        // Hanya pakai frame dengan ukuran sama dengan frame pertama.
        val frames = ArrayList<Frame>()
        val decoders = ArrayList<BitmapRegionDecoder>()
        try {
            for (f in input) {
                val d = runCatching { BitmapRegionDecoder.newInstance(f.jpeg, 0, f.jpeg.size, false) }.getOrNull()
                    ?: continue
                if (d.width == fullWidth && d.height == fullHeight) {
                    frames.add(f)
                    decoders.add(d)
                } else {
                    d.recycle()
                }
            }
            require(frames.isNotEmpty()) { "Frame tidak bisa dibaca" }
            val n = frames.size

            // 1) Penyejajaran frame (3 tahap: 1/8 -> 1/4 -> 1/2 resolusi).
            val dxs = IntArray(n)
            val dys = IntArray(n)
            if (n > 1) {
                val r8 = lumaOf(frames[0].jpeg, 8)
                val r4 = lumaOf(frames[0].jpeg, 4)
                val r2 = lumaOf(frames[0].jpeg, 2)
                if (r8 != null && r4 != null && r2 != null) {
                    for (i in 1 until n) {
                        try {
                            val c8 = lumaOf(frames[i].jpeg, 8) ?: continue
                            val c4 = lumaOf(frames[i].jpeg, 4) ?: continue
                            val c2 = lumaOf(frames[i].jpeg, 2) ?: continue
                            if (c8.w != r8.w || c8.h != r8.h || c4.w != r4.w || c2.w != r2.w || c2.h != r2.h) continue
                            val s1 = search(r8, c8, 0, 0, 8, 1)
                            val s2 = search(r4, c4, s1[0] * 2, s1[1] * 2, 3, 2)
                            val s3 = search(r2, c2, s2[0] * 2, s2[1] * 2, 2, 2)
                            dxs[i] = s3[0] * 2
                            dys[i] = s3[1] * 2
                        } catch (t: Throwable) {
                            Log.w(TAG, "Alignment skipped for frame $i", t)
                        }
                    }
                }
            }
            val maxShift = min(width, height) / 12
            for (i in 0 until n) {
                dxs[i] = dxs[i].coerceIn(-maxShift, maxShift)
                dys[i] = dys[i].coerceIn(-maxShift, maxShift)
            }
            var margin = 0
            for (i in 0 until n) margin = max(margin, max(abs(dxs[i]), abs(dys[i])))
            val outW = width - 2 * margin
            val outH = height - 2 * margin

            // 2) Tone mapping: Night menyesuaikan gelapnya foto, HDR+ mengembalikan eksposur frame
            //    yang sengaja digelapkan lalu mengangkat bayangan dengan highlight tetap terjaga.
            val lut = if (hdr != null) hdrLut(n, hdr) else {
                val tone = analyseTone(frames, n)
                val gain = tone[0]
                val white = tone[1]
                Log.i(TAG, "frames=$n margin=$margin gain=$gain white=$white")
                // Strength 0 = foto sudah terang, hanya rata-rata frame (tanpa dicerahkan). Makin gelap makin kuat.
                val strength = ((gain - 1f) / 2f).coerceIn(0f, 1f)
                IntArray(255 * n + 1) { i ->
                    val x = i / (255.0 * n)
                    val linear = (x.pow(2.2) * gain).toFloat()
                    val mapped = linear * (1f + linear / (white * white)) / (1f + linear)
                    val bright = mapped.coerceIn(0f, 1f).toDouble().pow(1.0 / 2.4)
                    ((x * (1f - strength) + bright * strength) * 255.0 + 0.5).toInt().coerceIn(0, 255)
                }
            }

            // 3) Rata-rata frame per strip supaya hemat memori.
            val result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val stripRows = 256
            var y0 = 0
            while (y0 < outH) {
                val y1 = min(outH, y0 + stripRows)
                val rows = y1 - y0
                val count = outW * rows
                val sumR = IntArray(count)
                val sumG = IntArray(count)
                val sumB = IntArray(count)
                val buffer = IntArray(count)
                for (i in 0 until n) {
                    val left = cropRect.left + margin + dxs[i]
                    val top = cropRect.top + margin + y0 + dys[i]
                    val piece = decoders[i].decodeRegion(Rect(left, top, left + outW, top + rows), options)
                        ?: error("Gagal membaca area foto")
                    check(piece.width == outW && piece.height == rows) { "Ukuran area foto tidak cocok" }
                    piece.getPixels(buffer, 0, outW, 0, 0, outW, rows)
                    piece.recycle()
                    for (k in 0 until count) {
                        val p = buffer[k]
                        sumR[k] += (p shr 16) and 0xFF
                        sumG[k] += (p shr 8) and 0xFF
                        sumB[k] += p and 0xFF
                    }
                }
                for (k in 0 until count) {
                    val r = lut[sumR[k]]
                    val g = lut[sumG[k]]
                    val b = lut[sumB[k]]
                    // Saturasi +12% agar warna tidak pucat setelah dicerahkan.
                    val l = (r * 54 + g * 183 + b * 19) shr 8
                    val rr = (l + (((r - l) * 287) shr 8)).coerceIn(0, 255)
                    val gg = (l + (((g - l) * 287) shr 8)).coerceIn(0, 255)
                    val bb = (l + (((b - l) * 287) shr 8)).coerceIn(0, 255)
                    buffer[k] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
                result.setPixels(buffer, 0, outW, 0, y0, outW, rows)
                y0 = y1
            }

            // 4) Putar sesuai orientasi, simpan ke galeri.
            val finalBitmap = if (ref.rotation != 0) {
                val matrix = Matrix().apply { postRotate(ref.rotation.toFloat()) }
                Bitmap.createBitmap(result, 0, 0, outW, outH, matrix, true).also {
                    if (it !== result) result.recycle()
                }
            } else result
            val savedUri = try {
                save(context, finalBitmap, if (hdr != null) "GWIX_HDR_" else "GWIX_NIGHT_")
            } finally {
                finalBitmap.recycle()
            }
            return savedUri
        } finally {
            decoders.forEach { runCatching { it.recycle() } }
        }
    }

    /** Kurva HDR+: kembalikan eksposur, redam highlight di atas knee, angkat bayangan. */
    private fun hdrLut(n: Int, hdr: HdrSettings): IntArray {
        val gain = 2.0.pow(-hdr.ev.toDouble()).toFloat()
        val knee = 0.5f
        val lift = if (hdr.enhanced) 0.42f else 0.26f
        return IntArray(255 * n + 1) { i ->
            val x = i / (255.0 * n)
            var linear = (x.pow(2.2) * gain).toFloat()
            if (linear > knee) {
                val t = (linear - knee) / (1f - knee)
                linear = knee + (1f - knee) * (1f - exp(-t * 2.0).toFloat())
            }
            val v = linear.coerceIn(0f, 1f).toDouble().pow(1.0 / 2.2)
            val out = v + lift * v * (1.0 - v) * (1.0 - v)
            (out * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
    }

    /** Hitung gain dan white point dari rata-rata frame ukuran kecil. Return [gain, white]. */
    private fun analyseTone(frames: List<Frame>, n: Int): FloatArray {
        var w = 0
        var h = 0
        var sumR: IntArray? = null
        var sumG: IntArray? = null
        var sumB: IntArray? = null
        var used = 0
        for (f in frames) {
            val bitmap = decode(f.jpeg, 8) ?: continue
            if (sumR == null) {
                w = bitmap.width
                h = bitmap.height
                sumR = IntArray(w * h)
                sumG = IntArray(w * h)
                sumB = IntArray(w * h)
            } else if (bitmap.width != w || bitmap.height != h) {
                bitmap.recycle()
                continue
            }
            val pixels = IntArray(w * h)
            bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
            bitmap.recycle()
            for (k in pixels.indices) {
                val p = pixels[k]
                sumR!![k] += (p shr 16) and 0xFF
                sumG!![k] += (p shr 8) and 0xFF
                sumB!![k] += p and 0xFF
            }
            used++
        }
        if (sumR == null || sumG == null || sumB == null || used == 0) return floatArrayOf(2f, 2f)

        val hist = IntArray(256)
        var logSum = 0.0
        val total = w * h
        for (k in 0 until total) {
            val r = sumR[k] / used
            val g = sumG[k] / used
            val b = sumB[k] / used
            val luma = ((r * 54 + g * 183 + b * 19) shr 8).coerceIn(0, 255)
            hist[luma]++
            logSum += ln(srgbToLinear[luma] + 1e-4)
        }
        val logAvg = max(1e-4, exp(logSum / total) - 1e-4).toFloat()
        var acc = 0
        var p99 = 255
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= total * 0.99) {
                p99 = i
                break
            }
        }
        val lin99 = srgbToLinear[p99]
        // Makin gelap rata-rata foto, makin besar pengangkatan. Frame lebih banyak = noise lebih rendah = gain boleh lebih besar.
        val maxGain = 4f + 2.5f * n
        val gain = (0.22f / logAvg).coerceIn(1f, maxGain)
        val white = max(2f, gain * lin99)
        return floatArrayOf(gain, white)
    }

    private fun save(context: Context, bitmap: Bitmap, prefix: String): Uri {
        val values = ContentValues().apply {
            put(
                MediaStore.MediaColumns.DISPLAY_NAME,
                prefix + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".jpg"
            )
            put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GwixR30")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Tidak bisa membuat file foto")
        try {
            val stream = resolver.openOutputStream(uri) ?: error("Tidak bisa menulis foto")
            stream.use {
                if (!bitmap.compress(Bitmap.CompressFormat.JPEG, 95, it)) error("Gagal menyimpan foto")
            }
        } catch (t: Throwable) {
            runCatching { resolver.delete(uri, null, null) }
            throw t
        }
        MediaStoreSaver.publish(context, uri)
        return uri
    }
}
