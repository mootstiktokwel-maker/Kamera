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

    /** Hasil analisis cepat satu frame uji (skala 0..255): dipakai CameraController untuk memilih EV capture malam. */
    class NightStats(val mean: Float, val clipFrac: Float, val p99: Int)

    /**
     * Semua angka penyetelan Night di satu tempat. Ubah di sini lalu bandingkan log "GwixNight".
     * MAX_GAIN sebaiknya <= 8 supaya kurva tone tetap monoton (tidak ada inversi kecerahan).
     */
    private object NightTune {
        const val MAX_GAIN = 5.0f          // pengangkatan maksimum di bayangan (dulu 3.2)
        const val TONE_C = 0.10f           // luma linear tempat pengangkatan tinggal separuh; kecil = highlight lebih aman
        const val MAX_PIXEL_SCALE = 8f     // batas gain per piksel (dulu 4)
        const val BLACK_PCT = 0.004f       // 0,4% piksel tergelap dianggap hitam (langit/dinding gelap tidak keabuan)
        const val BLACK_MAX = 0.01f        // batas atas black point (luma linear)
        const val SATURATION = 1.10f       // warna tidak pucat setelah diangkat
        const val CHROMA_DENOISE = 0.10f   // desaturasi ringan di bayangan (dulu 0.12)
        const val GHOST_SIGMA = 24f        // toleransi beda piksel antar frame, skala 0..255
        const val BLUR_KEEP_RATIO = 0.45   // frame dengan ketajaman < 45% frame terbaik dibuang
        const val DETAIL_CELL = 16         // ukuran sel blur besar untuk local contrast
        const val LOCAL_CONTRAST = 0.18f   // 0 = mati
        const val SHARP_AMOUNT = 0.50f     // 0 = mati
        const val NOISE_FLOOR = 0.012f     // detail di bawah ini dianggap noise (luma 0..1)
    }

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

    /** Rata-rata, porsi piksel hampir putih (clip) dan persentil 99 dari satu frame JPEG (skala 0..255). */
    fun sceneStats(jpeg: ByteArray): NightStats {
        val luma = lumaOf(jpeg, 4) ?: return NightStats(128f, 0f, 255)
        val hist = IntArray(256)
        var sum = 0L
        for (v in luma.v) {
            hist[v.coerceIn(0, 255)]++
            sum += v
        }
        val total = max(1, luma.v.size)
        var clip = 0
        for (i in 250..255) clip += hist[i]
        var acc = 0
        var p99 = 255
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= total * 0.99) {
                p99 = i
                break
            }
        }
        return NightStats(sum.toFloat() / total, clip.toFloat() / total, p99)
    }

    /** Ketajaman frame: varians Laplacian pada luma. Makin besar makin tajam. */
    private fun sharpness(l: Luma): Double {
        val w = l.w
        val h = l.h
        if (w < 3 || h < 3) return 0.0
        var sum = 0.0
        var sum2 = 0.0
        var c = 0
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val lap = (4 * l.v[i] - l.v[i - 1] - l.v[i + 1] - l.v[i - w] - l.v[i + w]).toDouble()
                sum += lap
                sum2 += lap * lap
                c++
            }
        }
        if (c == 0) return 0.0
        val mean = sum / c
        return sum2 / c - mean * mean
    }

    private fun smooth01(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    private fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int) {
        val tmp = FloatArray(a.size)
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                var c = 0
                for (k in -r..r) {
                    val xx = x + k
                    if (xx in 0 until w) {
                        s += a[y * w + xx]
                        c++
                    }
                }
                tmp[y * w + x] = s / c
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var s = 0f
                var c = 0
                for (k in -r..r) {
                    val yy = y + k
                    if (yy in 0 until h) {
                        s += tmp[yy * w + x]
                        c++
                    }
                }
                a[y * w + x] = s / c
            }
        }
    }

    /**
     * Tahap detail setelah tone mapping (hanya Night): local contrast di luma (selisih terhadap blur besar,
     * hanya midtone) + sharpen luma dengan gerbang noise (lemah di bayangan). Diproses per strip supaya hemat memori.
     * small/cnt = jumlah luma 0..1 per sel DETAIL_CELL yang dikumpulkan saat tone mapping.
     */
    private fun applyDetail(bm: Bitmap, w: Int, h: Int, small: FloatArray, cnt: IntArray, sw: Int, sh: Int) {
        val f = NightTune.DETAIL_CELL
        val useLc = NightTune.LOCAL_CONTRAST > 0f
        if (useLc) {
            for (k in small.indices) small[k] = if (cnt[k] > 0) small[k] / cnt[k] else 0f
            boxBlur(small, sw, sh, 2)
            boxBlur(small, sw, sh, 2)
        }
        val nf = NightTune.NOISE_FLOOR
        val stripH = 128
        var carry: IntArray? = null
        val below = IntArray(w)
        var y0 = 0
        while (y0 < h) {
            val y1 = min(h, y0 + stripH)
            val rows = y1 - y0
            val px = IntArray(rows * w)
            bm.getPixels(px, 0, w, 0, y0, w, rows)
            val hasBelow = y1 < h
            if (hasBelow) bm.getPixels(below, 0, w, 0, y1, w, 1)
            // Baris asli terakhir strip ini dipakai sebagai halo atas strip berikutnya (sebelum diubah).
            val nextCarry = IntArray(w)
            System.arraycopy(px, (rows - 1) * w, nextCarry, 0, w)

            val ly = FloatArray((rows + 2) * w)
            fun fill(src: IntArray, srcOff: Int, dstRow: Int) {
                var s = srcOff
                var d = dstRow * w
                for (x in 0 until w) {
                    val p = src[s++]
                    ly[d++] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) / 65280f
                }
            }
            val top = carry
            if (top != null) fill(top, 0, 0) else fill(px, 0, 0)
            for (r in 0 until rows) fill(px, r * w, r + 1)
            if (hasBelow) fill(below, 0, rows + 1) else fill(px, (rows - 1) * w, rows + 1)

            for (r in 0 until rows) {
                val a0 = r * w
                val c0 = (r + 1) * w
                val b0 = (r + 2) * w
                var cy0 = 0
                var cy1 = 0
                var fy = 0f
                if (useLc) {
                    val gy = (((y0 + r) + 0.5f) / f - 0.5f).coerceIn(0f, sh - 1f)
                    cy0 = gy.toInt()
                    cy1 = min(cy0 + 1, sh - 1)
                    fy = gy - cy0
                }
                for (x in 0 until w) {
                    val l = ly[c0 + x]
                    val xm = if (x > 0) x - 1 else 0
                    val xp = if (x < w - 1) x + 1 else w - 1
                    val fine = (ly[a0 + xm] + ly[a0 + x] + ly[a0 + xp] +
                        ly[c0 + xm] + l + ly[c0 + xp] +
                        ly[b0 + xm] + ly[b0 + x] + ly[b0 + xp]) / 9f
                    val d = l - fine
                    val ad = abs(d)
                    var dl = 0f
                    if (ad > nf) {
                        dl = d * NightTune.SHARP_AMOUNT * smooth01(nf, 3f * nf, ad) * smooth01(0.04f, 0.20f, l)
                    }
                    if (useLc) {
                        val gx = ((x + 0.5f) / f - 0.5f).coerceIn(0f, sw - 1f)
                        val cx0 = gx.toInt()
                        val cx1 = min(cx0 + 1, sw - 1)
                        val fx = gx - cx0
                        val top2 = small[cy0 * sw + cx0] * (1f - fx) + small[cy0 * sw + cx1] * fx
                        val bot2 = small[cy1 * sw + cx0] * (1f - fx) + small[cy1 * sw + cx1] * fx
                        val base = top2 * (1f - fy) + bot2 * fy
                        val midW = smooth01(0.05f, 0.30f, l) * (1f - smooth01(0.80f, 1.0f, l))
                        dl += (l - base) * NightTune.LOCAL_CONTRAST * midW
                    }
                    if (dl > 0.12f) dl = 0.12f
                    if (dl < -0.12f) dl = -0.12f
                    val shift = dl * 255f
                    if (shift >= 0.5f || shift <= -0.5f) {
                        val i = a0 + x
                        val p = px[i]
                        val rr = (((p shr 16) and 0xFF) + shift).toInt().coerceIn(0, 255)
                        val gg = (((p shr 8) and 0xFF) + shift).toInt().coerceIn(0, 255)
                        val bb = ((p and 0xFF) + shift).toInt().coerceIn(0, 255)
                        px[i] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                }
            }
            bm.setPixels(px, 0, w, 0, y0, w, rows)
            carry = nextCarry
            y0 = y1
        }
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

            // 0) Night: frame paling tajam jadi acuan penyejajaran, frame yang jauh lebih buram dibuang
            //    (min. 3 frame tersisa). Frame buram dari goyangan tangan ikut dirata-rata = hasil lembek.
            if (hdr == null && n > 1) {
                val sharp = DoubleArray(n)
                for (i in 0 until n) {
                    val l = lumaOf(frames[i].jpeg, 4)
                    sharp[i] = if (l != null) sharpness(l) else 0.0
                }
                var best = 0
                for (i in 1 until n) if (sharp[i] > sharp[best]) best = i
                if (best != 0) {
                    val tf = frames[0]
                    frames[0] = frames[best]
                    frames[best] = tf
                    val td = decoders[0]
                    decoders[0] = decoders[best]
                    decoders[best] = td
                    val ts = sharp[0]
                    sharp[0] = sharp[best]
                    sharp[best] = ts
                }
                var kept = n
                for (i in n - 1 downTo 1) {
                    if (kept > 3 && sharp[i] < sharp[0] * NightTune.BLUR_KEEP_RATIO) {
                        runCatching { decoders[i].recycle() }
                        decoders.removeAt(i)
                        frames.removeAt(i)
                        kept--
                    }
                }
                Log.i(
                    TAG,
                    "Night frames: total=$n kept=$kept refSharp=" + Math.round(sharp[0]) +
                        " lapVar=" + sharp.joinToString(",") { Math.round(it).toString() }
                )
                n = frames.size
            }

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
            val tone: FloatArray? = if (hdr != null) null else analyseTone(frames, n)
            val toneGain: Float? = tone?.get(0)?.coerceIn(1f, NightTune.MAX_GAIN)
            val blackPoint = if (tone != null) tone[2] else 0f
            if (tone != null) {
                Log.i(
                    TAG,
                    "Night tone: frames=$n margin=$margin adaptiveGain=$toneGain black=$blackPoint" +
                        " p50=" + tone[3] + " clipIn=" + tone[4] + " p99=" + tone[5]
                )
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
            // Night: bobot anti-ghost antar frame (selisih luma 0..255 -> bobot).
            val nightGhostLut = FloatArray(256) { d ->
                val z = d / NightTune.GHOST_SIGMA
                max(0.05f, exp(-0.5f * z * z))
            }
            // Night: rata-rata luma per sel besar, dikumpulkan saat tone mapping untuk local contrast.
            val cell = NightTune.DETAIL_CELL
            val smallW = (outW + cell - 1) / cell
            val smallH = (outH + cell - 1) / cell
            val smallSum = FloatArray(smallW * smallH)
            val smallCnt = IntArray(smallW * smallH)
            val stripRows = 256
            var y0 = 0
            while (y0 < outH) {
                val y1 = min(outH, y0 + stripRows)
                val rows = y1 - y0
                val count = outW * rows
                val buffer = IntArray(count)
                if (toneGain != null) {
                    // Rata-rata berbobot di cahaya linear (bukan di ruang gamma JPEG). Piksel yang jauh beda
                    // dari frame acuan (objek bergerak / frame goyang) dikecilkan bobotnya.
                    val sumR = FloatArray(count)
                    val sumG = FloatArray(count)
                    val sumB = FloatArray(count)
                    val sumW = FloatArray(count)
                    val refY = IntArray(count)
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
                            val r8 = (p shr 16) and 0xFF
                            val g8 = (p shr 8) and 0xFF
                            val b8 = p and 0xFF
                            val y8 = (r8 * 54 + g8 * 183 + b8 * 19) shr 8
                            val wt: Float
                            if (i == 0) {
                                refY[k] = y8
                                wt = 1f
                            } else {
                                wt = nightGhostLut[min(255, abs(y8 - refY[k]))]
                            }
                            sumW[k] += wt
                            sumR[k] += wt * srgbToLinear[r8]
                            sumG[k] += wt * srgbToLinear[g8]
                            sumB[k] += wt * srgbToLinear[b8]
                        }
                    }
                    for (k in 0 until count) {
                        val inv = 1f / sumW[k]
                        var r = sumR[k] * inv
                        var g = sumG[k] * inv
                        var b = sumB[k] * inv
                        val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b).coerceIn(0f, 1f)

                        // Kurva tone monoton: gain penuh (toneGain) di bayangan, memudar ke 1 di area terang,
                        // jadi lampu dan lingkaran cahayanya TIDAK ikut dinaikkan. Black point menjaga hitam sejati.
                        // Satu gain luma untuk RGB sekaligus supaya warna lampu dan netral terjaga.
                        val yn = if (luma > blackPoint) (luma - blackPoint) / (1f - blackPoint) else 0f
                        val u = yn / NightTune.TONE_C
                        val localGain = 1f + (toneGain - 1f) / (1f + u * u)
                        val mappedLuma = yn * localGain
                        val scale = if (luma > 1e-5f) (mappedLuma / luma).coerceAtMost(NightTune.MAX_PIXEL_SCALE) else 1f
                        r *= scale
                        g *= scale
                        b *= scale

                        // Denoise chroma ringan di bayangan + saturasi naik sedikit agar warna tidak pucat.
                        val outLuma = 0.2126f * r + 0.7152f * g + 0.0722f * b
                        val chroma = NightTune.SATURATION *
                            (1f - NightTune.CHROMA_DENOISE * (1f - (luma / 0.12f).coerceIn(0f, 1f)))
                        r = max(0f, outLuma + (r - outLuma) * chroma)
                        g = max(0f, outLuma + (g - outLuma) * chroma)
                        b = max(0f, outLuma + (b - outLuma) * chroma)
                        // Jika melewati putih, skala turun bersama (hue tidak bergeser).
                        val peak = max(r, max(g, b))
                        if (peak > 1f) {
                            val fit = 1f / peak
                            r *= fit
                            g *= fit
                            b *= fit
                        }

                        val rr = linearToSrgb[(r.coerceIn(0f, 1f) * 4096f).toInt()]
                        val gg = linearToSrgb[(g.coerceIn(0f, 1f) * 4096f).toInt()]
                        val bb = linearToSrgb[(b.coerceIn(0f, 1f) * 4096f).toInt()]
                        buffer[k] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                    }
                    // Kumpulkan luma per sel besar untuk local contrast.
                    for (yy in 0 until rows) {
                        val rowBase = yy * outW
                        val cellRow = ((y0 + yy) / cell) * smallW
                        for (xx in 0 until outW) {
                            val p = buffer[rowBase + xx]
                            val idx = cellRow + xx / cell
                            smallSum[idx] += (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) / 65280f
                            smallCnt[idx]++
                        }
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

            // 3b) Night: local contrast + sharpen luma (Night saja; HDR+ tidak disentuh).
            if (toneGain != null) {
                val tDetail = System.nanoTime()
                applyDetail(result, outW, outH, smallSum, smallCnt, smallW, smallH)
                Log.i(
                    TAG,
                    "Night detail: lc=" + NightTune.LOCAL_CONTRAST + " sharp=" + NightTune.SHARP_AMOUNT +
                        " noiseFloor=" + NightTune.NOISE_FLOOR + " took=" + ((System.nanoTime() - tDetail) / 1_000_000) + "ms"
                )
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
        if (sumR == null || sumG == null || sumB == null || used == 0) return floatArrayOf(2f, 2f, 0f, 0.1f, 0f, 1f)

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

        // Tambahan: black point, median, dan porsi piksel clip dari rata-rata frame (untuk tone Night + log).
        var accB = 0
        var blackIdx = -1
        var medIdx = -1
        var clip = 0
        for (i in 0..255) {
            accB += hist[i]
            if (blackIdx < 0 && accB >= total * NightTune.BLACK_PCT) blackIdx = i
            if (medIdx < 0 && accB >= total * 0.5) medIdx = i
            if (i >= 250) clip += hist[i]
        }
        val blackLin = min(srgbToLinear[max(blackIdx, 0)], NightTune.BLACK_MAX) * 0.8f
        val medLin = srgbToLinear[max(medIdx, 0)]
        val clipFrac = clip.toFloat() / total
        // Indeks: 0 gain, 1 white, 2 black point (linear), 3 median (linear), 4 porsi clip, 5 persentil 99 (linear).
        return floatArrayOf(gain, white, blackLin, medLin, clipFrac, lin99)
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
