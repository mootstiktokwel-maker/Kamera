package com.gwix.r30.camera

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * 4) PEMROSESAN HASIL DI CAHAYA MINIM
 * Urutan penting: denoise DULU (sebelum tone mapping mengangkat bayangan), baru tone mapping,
 * lalu chroma denoise + saturasi, terakhir sharpen tipis dengan threshold agar noise tidak ikut tajam.
 */
object NightPostProcessor {

    private data class Tuning(val lumaThr: Float, val chromaRadius: Int, val sat: Float, val sharp: Float, val lift: Double)

    private fun tuningFor(level: DarknessLevel) = when (level) {
        DarknessLevel.NORMAL -> Tuning(6f, 1, 1.00f, 0.35f, 0.00)
        DarknessLevel.LOW -> Tuning(8f, 2, 1.10f, 0.30f, 0.08)
        DarknessLevel.DARK -> Tuning(12f, 2, 1.20f, 0.25f, 0.15)
        DarknessLevel.VERY_DARK -> Tuning(16f, 3, 1.25f, 0.20f, 0.22)
    }

    fun toJpeg(merged: YuvFrame, plan: NightPlan, quality: Int = 95): ByteArray {
        val w = merged.width
        val h = merged.height
        val cw = w / 2
        val ch = h / 2
        val t = tuningFor(plan.level)

        // 1. Denoise luma (bilateral 3x3 ringan).
        var y = denoiseLuma(merged.y, w, h, t.lumaThr)

        // 2. Tone mapping via LUT (gain sisa + soft-knee highlight + shadow lift + kontras halus).
        val lut = buildToneLut(plan.residualGain, t.lift)
        for (i in y.indices) y[i] = lut[y.u8(i)]

        // 3. Chroma: blur kuat + saturasi; kurangi warna di area sangat gelap (noise warna).
        val u = boxBlur(merged.u, cw, ch, t.chromaRadius)
        val v = boxBlur(merged.v, cw, ch, t.chromaRadius)
        for (cy in 0 until ch) for (cx in 0 until cw) {
            val ci = cy * cw + cx
            val yy = y.u8(cy * 2 * w + cx * 2)
            val f = (0.6f + 0.4f * min(1f, yy / 48f)) * t.sat
            u[ci] = (128 + (u.u8(ci) - 128) * f).roundToInt().coerceIn(0, 255).toByte()
            v[ci] = (128 + (v.u8(ci) - 128) * f).roundToInt().coerceIn(0, 255).toByte()
        }

        // 4. Sharpen tipis (unsharp mask dengan threshold).
        val blur = boxBlur(y, w, h, 1)
        for (i in y.indices) {
            val d = y.u8(i) - blur.u8(i)
            if (abs(d) > 2) y[i] = (y.u8(i) + t.sharp * d).roundToInt().coerceIn(0, 255).toByte()
        }

        // 5. Susun NV21 -> JPEG.
        val nv21 = ByteArray(w * h * 3 / 2)
        System.arraycopy(y, 0, nv21, 0, w * h)
        for (i in 0 until cw * ch) {
            nv21[w * h + 2 * i] = v[i]
            nv21[w * h + 2 * i + 1] = u[i]
        }
        val out = ByteArrayOutputStream()
        YuvImage(nv21, ImageFormat.NV21, w, h, null).compressToJpeg(Rect(0, 0, w, h), quality, out)
        return out.toByteArray()
    }

    private fun denoiseLuma(src: ByteArray, w: Int, h: Int, thr: Float): ByteArray {
        val out = src.copyOf()
        val inv = 1f / thr
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val i = y * w + x
            val c = src.u8(i)
            var sum = c.toFloat()
            var ws = 1f
            for (dy in -1..1) for (dx in -1..1) {
                if (dx == 0 && dy == 0) continue
                val v = src.u8(i + dy * w + dx)
                val d = abs(v - c) * inv
                if (d < 1f) { val wt = 1f - d; sum += v * wt; ws += wt }
            }
            out[i] = (sum / ws + 0.5f).toInt().toByte()
        }
        return out
    }

    private fun buildToneLut(gain: Float, lift: Double): ByteArray {
        val lut = ByteArray(256)
        val knee = 0.6
        for (i in 0..255) {
            var lin = (i / 255.0).pow(2.2) * gain
            if (lin > knee) lin = knee + (1 - knee) * tanh((lin - knee) / (1 - knee))
            var v = lin.coerceIn(0.0, 1.0).pow(1 / 2.2)
            v += lift * 4.0 * v * (1 - v) * (1 - v)          // angkat bayangan, hitam & putih tetap
            val s = v * v * (3 - 2 * v)
            v += 0.3 * (s - v)                                // kontras S-curve halus
            v = ((v - 0.015) / 0.985).coerceIn(0.0, 1.0)      // black point kecil
            lut[i] = (v * 255.0 + 0.5).toInt().toByte()
        }
        return lut
    }

    /** Box blur separable dengan prefix sum. */
    private fun boxBlur(src: ByteArray, w: Int, h: Int, r: Int): ByteArray {
        val tmp = ByteArray(w * h)
        val out = ByteArray(w * h)
        val pre = IntArray(max(w, h) + 1)
        for (y in 0 until h) {
            for (x in 0 until w) pre[x + 1] = pre[x] + src.u8(y * w + x)
            for (x in 0 until w) {
                val lo = max(0, x - r); val hi = min(w - 1, x + r)
                tmp[y * w + x] = ((pre[hi + 1] - pre[lo]) / (hi - lo + 1)).toByte()
            }
        }
        for (x in 0 until w) {
            for (y in 0 until h) pre[y + 1] = pre[y] + tmp.u8(y * w + x)
            for (y in 0 until h) {
                val lo = max(0, y - r); val hi = min(h - 1, y + r)
                out[y * w + x] = ((pre[hi + 1] - pre[lo]) / (hi - lo + 1)).toByte()
            }
        }
        return out
    }
}