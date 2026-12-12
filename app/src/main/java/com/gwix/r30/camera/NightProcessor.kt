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

    class Frame(val jpeg: ByteArray, val rotation: Int, val crop: Rect? = null, val ev: Float = 0f)

    /** Pengaturan HDR+: frame bracket (gelap, normal, terang) digabung per piksel (exposure fusion). */
    class HdrSettings(val enhanced: Boolean)

    private class Luma(val w: Int, val h: Int, val v: IntArray)

    private val srgbToLinear = FloatArray(256) { (it / 255.0).pow(2.2).toFloat() }
    private val linearToSrgb = IntArray(4097) {
        (it / 4096.0).pow(1.0 / 2.2).let { value -> (value * 255.0 + 0.5).toInt().coerceIn(0, 255) }
    }

    /** Makin gelap scene, makin banyak frame (3..8) dan makin lama waktunya. */
    fun framesFor(meanLuma: Float): Int {
        val darkness = (1f - meanLuma / 120f).coerceIn(0f, 1f)
        // More independent samples improve shadow SNR; cap the burst for older devices.
        return 4 + Math.round(darkness * 6f)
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

    private fun lumaOf(jpeg: ByteArray, sample: Int, normalize: Boolean = false): Luma? {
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
        if (normalize && out.isNotEmpty()) {
            // Frame dengan eksposur berbeda: samakan rata-rata kecerahan agar bisa disejajarkan.
            var sum = 0L
            for (v in out) sum += v
            val mean = max(1f, sum.toFloat() / out.size)
            val scale = 110f / mean
            for (i in out.indices) out[i] = min(255, (out[i] * scale).toInt())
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
            var n = frames.size

            // 1) Penyejajaran frame (3 tahap: 1/8 -> 1/4 -> 1/2 resolusi).
            var dxs = IntArray(n)
            var dys = IntArray(n)
            val scores = FloatArray(n)
            if (n > 1) {
                val r8 = lumaOf(frames[0].jpeg, 8, hdr != null)
                val r4 = lumaOf(frames[0].jpeg, 4, hdr != null)
                val r2 = lumaOf(frames[0].jpeg, 2, hdr != null)
                if (r8 != null && r4 != null && r2 != null) {
                    for (i in 1 until n) {
                        try {
                            val c8 = lumaOf(frames[i].jpeg, 8, hdr != null) ?: continue
                            val c4 = lumaOf(frames[i].jpeg, 4, hdr != null) ?: continue
                            val c2 = lumaOf(frames[i].jpeg, 2, hdr != null) ?: continue
                            if (c8.w != r8.w || c8.h != r8.h || c4.w != r4.w || c2.w != r2.w || c2.h != r2.h) continue
                            val s1 = search(r8, c8, 0, 0, 8, 1)
                            val s2 = search(r4, c4, s1[0] * 2, s1[1] * 2, 3, 2)
                            val s3 = search(r2, c2, s2[0] * 2, s2[1] * 2, 2, 2)
                            dxs[i] = s3[0] * 2
                            dys[i] = s3[1] * 2
                            scores[i] = sad(r2, c2, s3[0], s3[1], 2)
                        } catch (t: Throwable) {
                            Log.w(TAG, "Alignment skipped for frame $i", t)
                        }
                    }
                }
            }
            // HDR+: batas geser lebih kecil agar tepi foto tidak banyak terpotong.
            val maxShift = min(width, height) / (if (hdr != null) 24 else 12)
            val atLimit = BooleanArray(n)
            for (i in 0 until n) {
                atLimit[i] = abs(dxs[i]) >= maxShift || abs(dys[i]) >= maxShift
                dxs[i] = dxs[i].coerceIn(-maxShift, maxShift)
                dys[i] = dys[i].coerceIn(-maxShift, maxShift)
            }
            if (hdr != null && n > 2) {
                // Buang frame yang jelas gagal disejajarkan (geser mentok atau selisih ekstrem). Frame ber-EV berbeda
                // wajar sedikit berbeda, jadi ambangnya sengaja longgar.
                val others = ArrayList<Float>()
                for (i in 1 until n) others.add(scores[i])
                others.sort()
                val median = others[others.size / 2]
                val keep = BooleanArray(n) { true }
                for (i in 1 until n) {
                    if (atLimit[i] || (scores[i] > 40f && scores[i] > 4f * median)) keep[i] = false
                }
                if (keep.any { !it }) {
                    val newX = ArrayList<Int>()
                    val newY = ArrayList<Int>()
                    for (i in n - 1 downTo 0) {
                        if (!keep[i]) {
                            runCatching { decoders[i].recycle() }
                            decoders.removeAt(i)
                            frames.removeAt(i)
                        }
                    }
                    for (i in 0 until n) if (keep[i]) {
                        newX.add(dxs[i])
                        newY.add(dys[i])
                    }
                    Log.i(TAG, "HDR+ frames dropped: " + (n - frames.size))
                    n = frames.size
                    dxs = newX.toIntArray()
                    dys = newY.toIntArray()
                }
            }
            var margin = 0
            for (i in 0 until n) margin = max(margin, max(abs(dxs[i]), abs(dys[i])))
            val outW = width - 2 * margin
            val outH = height - 2 * margin

            // 2) Night: tone mapping menyesuaikan gelapnya foto. HDR+: tanpa LUT, frame bracket
            //    digabung per piksel dengan bobot "eksposur yang pas" (exposure fusion).
            val toneGain: Float? = if (hdr != null) null else {
                val tone = analyseTone(frames, n)
                val gain = tone[0].coerceIn(1f, 3.2f)
                Log.i(TAG, "Night tone: frames=$n margin=$margin adaptiveGain=$gain")
                gain
            }

            // 3) Gabungkan frame per strip supaya hemat memori.
            val result = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val options = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            // Bobot exposure fusion: piksel dengan kecerahan sedang paling dipercaya.
            val wLut = FloatArray(256) { y ->
                val d = (y / 255f - 0.5f) / 0.22f
                exp(-0.5f * d * d) + 0.002f
            }
            // Penolak gerakan: frame ber-EV sama dengan acuan yang pikselnya jauh berbeda diberi bobot kecil.
            val ghostLut = FloatArray(256) { d ->
                max(0.03f, exp(-0.5f * (d / 28f) * (d / 28f)))
            }
            // Angkat bayangan lewat kecerahan: makin gelap makin naik, area terang tidak berubah.
            val shadowStrength = if (hdr != null && hdr.enhanced) 0.36 else 0.26
            val scaleLut = FloatArray(1024) { i ->
                val l = max(i, 1) / 1023.0
                val target = l.pow(1.0 - shadowStrength * (1.0 - l))
                val fade = min(1.0, l / 0.03)
                (1.0 + (min(4.0, target / l) - 1.0) * fade).toFloat()
            }
            val refEv = frames[0].ev
            val stripRows = 256
            var y0 = 0
            while (y0 < outH) {
                val y1 = min(outH, y0 + stripRows)
                val rows = y1 - y0
                val count = outW * rows
                val buffer = IntArray(count)
                if (toneGain != null) {
                    // Average in linear light, not gamma-encoded JPEG space.
                    val sumR = FloatArray(count)
                    val sumG = FloatArray(count)
                    val sumB = FloatArray(count)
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
                            sumR[k] += srgbToLinear[(p shr 16) and 0xFF]
                            sumG[k] += srgbToLinear[(p shr 8) and 0xFF]
                            sumB[k] += srgbToLinear[p and 0xFF]
                        }
                    }
                    for (k in 0 until count) {
                        var r = sumR[k] / n
                        var g = sumG[k] / n
                        var b = sumB[k] / n
                        val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)

                        // Lift shadows smoothly while compressing highlights. Apply one
                        // luminance gain to RGB so lamp colors and neutral tones are preserved.
                        val gain = toneGain
                        val mappedLuma = (luma * gain) / (1f + luma * (gain - 1f))
                        val scale = if (luma > 1e-5f) (mappedLuma / luma).coerceAtMost(4.0f) else 1f
                        r *= scale
                        g *= scale
                        b *= scale

                        // Mild chroma denoise in deep shadows, without spatially blurring edges.
                        val outLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        val chromaDenoise = 0.12f * (1f - (luma / 0.16f).coerceIn(0f, 1f))
                        r = outLuma + (r - outLuma) * (1f - chromaDenoise)
                        g = outLuma + (g - outLuma) * (1f - chromaDenoise)
                        b = outLuma + (b - outLuma) * (1f - chromaDenoise)

                        val rr = linearToSrgb[(r.coerceIn(0f, 1f) * 4096f).toInt()]
                        val gg = linearToSrgb[(g.coerceIn(0f, 1f) * 4096f).toInt()]
                        val bb = linearToSrgb[(b.coerceIn(0f, 1f) * 4096f).toInt()]
                        buffer[k] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                } else {
                    val fr = FloatArray(count)
                    val fg = FloatArray(count)
                    val fb = FloatArray(count)
                    val fw = FloatArray(count)
                    val refY = IntArray(count)
                    for (i in 0 until n) {
                        val left = cropRect.left + margin + dxs[i]
                        val top = cropRect.top + margin + y0 + dys[i]
                        val piece = decoders[i].decodeRegion(Rect(left, top, left + outW, top + rows), options)
                            ?: error("Gagal membaca area foto")
                        check(piece.width == outW && piece.height == rows) { "Ukuran area foto tidak cocok" }
                        piece.getPixels(buffer, 0, outW, 0, 0, outW, rows)
                        piece.recycle()
                        val sameAsRef = i > 0 && abs(frames[i].ev - refEv) < 0.01f
                        for (k in 0 until count) {
                            val p = buffer[k]
                            val r = (p shr 16) and 0xFF
                            val g = (p shr 8) and 0xFF
                            val b = p and 0xFF
                            val y = (r * 54 + g * 183 + b * 19) shr 8
                            if (i == 0) refY[k] = y
                            var w = wLut[y]
                            if (sameAsRef) w *= ghostLut[min(255, abs(y - refY[k]))]
                            fw[k] += w
                            fr[k] += w * r
                            fg[k] += w * g
                            fb[k] += w * b
                        }
                    }
                    for (k in 0 until count) {
                        var r = fr[k] / fw[k]
                        var g = fg[k] / fw[k]
                        var b = fb[k] / fw[k]
                        // Rasio warna dipertahankan, hanya kecerahan yang diangkat (tidak menguning).
                        val l = (r * 0.2126f + g * 0.7152f + b * 0.0722f) / 255f
                        val scale = scaleLut[(l * 1023f).toInt().coerceIn(0, 1023)]
                        r *= scale
                        g *= scale
                        b *= scale
                        buffer[k] = (0xFF shl 24) or
                            (Math.round(r).coerceIn(0, 255) shl 16) or
                            (Math.round(g).coerceIn(0, 255) shl 8) or
                            Math.round(b).coerceIn(0, 255)
                    }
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
