package com.gwix.r30.camera

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.abs
import kotlin.math.min

/** Frame YUV planar (U dan V setengah resolusi). Lebar/tinggi diasumsikan genap. */
class YuvFrame(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
)

internal fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF

/**
 * 3) MULTI-FRAME / STABILISASI
 * Konsep umum burst-merge (ala HDR+): frame pertama = referensi, frame lain di-align per-tile
 * (translasi, coarse-to-fine) lalu digabung dengan bobot robust: piksel yang beda jauh dari
 * referensi (objek bergerak / salah align) bobotnya turun sehingga tidak muncul ghosting.
 * Penggabungan bersifat streaming agar memori tidak membengkak.
 *
 * Catatan performa: pakai resolusi output <= ~8 MP. Untuk kualitas lebih tinggi, ganti ke
 * piramida multi-level, tile overlap + blending (raised-cosine), dan merge di domain RAW.
 */
class NightMerger(noiseSigma: Float) {
    private val tile = 64
    private var w = 0
    private var h = 0
    private var cw = 0
    private var count = 0

    private lateinit var refY: ByteArray
    private lateinit var refSmall: ByteArray
    private lateinit var sumY: IntArray
    private lateinit var wY: ShortArray
    private lateinit var sumU: IntArray
    private lateinit var sumV: IntArray
    private lateinit var wC: ShortArray

    // Bobot (0..16) sebagai fungsi selisih absolut terhadap referensi.
    private val weightTable = IntArray(256) { d ->
        val r = d / (3f * noiseSigma)
        (16f * (1f - r * r)).coerceAtLeast(0f).toInt()
    }

    val frameCount get() = count

    suspend fun addFrame(f: YuvFrame) {
        if (count == 0) {
            init(f)
        } else {
            require(f.width == w && f.height == h) { "Ukuran frame harus sama" }
            accumulate(f, estimateShifts(f))
        }
        count++
    }

    private fun init(f: YuvFrame) {
        w = f.width; h = f.height; cw = w / 2
        val ch = h / 2
        refY = f.y
        refSmall = downsample4(f.y, w, h)
        sumY = IntArray(w * h) { f.y.u8(it) * 16 }
        wY = ShortArray(w * h) { 16 }
        sumU = IntArray(cw * ch) { f.u.u8(it) * 16 }
        sumV = IntArray(cw * ch) { f.v.u8(it) * 16 }
        wC = ShortArray(cw * ch) { 16 }
    }

    private fun downsample4(src: ByteArray, w: Int, h: Int): ByteArray {
        val sw = w / 4
        val sh = h / 4
        val out = ByteArray(sw * sh)
        for (y in 0 until sh) for (x in 0 until sw) {
            var s = 0
            for (j in 0..3) {
                val row = (y * 4 + j) * w + x * 4
                for (i in 0..3) s += src.u8(row + i)
            }
            out[y * sw + x] = (s shr 4).toByte()
        }
        return out
    }

    private fun sad(
        a: ByteArray, b: ByteArray, aw: Int, ah: Int,
        x0: Int, y0: Int, x1: Int, y1: Int, dx: Int, dy: Int, step: Int,
    ): Float {
        var sum = 0L
        var n = 0
        var y = y0
        while (y < y1) {
            val by = y + dy
            if (by in 0 until ah) {
                var x = x0
                while (x < x1) {
                    val bx = x + dx
                    if (bx in 0 until aw) {
                        sum += abs(a.u8(y * aw + x) - b.u8(by * aw + bx))
                        n++
                    }
                    x += step
                }
            }
            y += step
        }
        return if (n < 16) Float.MAX_VALUE else sum.toFloat() / n
    }

    /** Hasil: IntArray [dx0, dy0, dx1, dy1, ...] per tile (frame(x+dx, y+dy) ~ ref(x, y)). */
    private suspend fun estimateShifts(f: YuvFrame): IntArray = coroutineScope {
        val sw = w / 4
        val sh = h / 4
        val fSmall = downsample4(f.y, w, h)
        val tx = (w + tile - 1) / tile
        val ty = (h + tile - 1) / tile
        val out = IntArray(tx * ty * 2)

        (0 until ty).map { r ->
            async(Dispatchers.Default) {
                for (c in 0 until tx) {
                    val x0 = c * tile; val y0 = r * tile
                    val x1 = min(x0 + tile, w); val y1 = min(y0 + tile, h)

                    // Coarse: 1/4 resolusi, +-4 px (= +-16 px asli); penalti kecil memihak shift 0.
                    var best = Float.MAX_VALUE
                    var bdx = 0; var bdy = 0
                    for (dy in -4..4) for (dx in -4..4) {
                        val s = sad(refSmall, fSmall, sw, sh, x0 / 4, y0 / 4, x1 / 4, y1 / 4, dx, dy, 1)
                        val cost = s + 0.3f * (abs(dx) + abs(dy))
                        if (cost < best) { best = cost; bdx = dx; bdy = dy }
                    }

                    // Fine: resolusi penuh, +-3 px di sekitar hasil coarse.
                    val bx = bdx * 4; val by = bdy * 4
                    var fbest = Float.MAX_VALUE
                    var fdx = bx; var fdy = by
                    for (dy in by - 3..by + 3) for (dx in bx - 3..bx + 3) {
                        val s = sad(refY, f.y, w, h, x0, y0, x1, y1, dx, dy, 2)
                        val cost = s + 0.1f * (abs(dx - bx) + abs(dy - by))
                        if (cost < fbest) { fbest = cost; fdx = dx; fdy = dy }
                    }
                    out[2 * (r * tx + c)] = fdx
                    out[2 * (r * tx + c) + 1] = fdy
                }
            }
        }.awaitAll()
        out
    }

    private suspend fun accumulate(f: YuvFrame, shifts: IntArray) = coroutineScope {
        val tx = (w + tile - 1) / tile
        val ty = (h + tile - 1) / tile
        (0 until ty).map { r ->
            async(Dispatchers.Default) {
                for (c in 0 until tx) {
                    val dx = shifts[2 * (r * tx + c)]
                    val dy = shifts[2 * (r * tx + c) + 1]
                    val xs = c * tile; val xe = min(xs + tile, w)
                    val ys = r * tile; val ye = min(ys + tile, h)
                    for (y in ys until ye) {
                        val fy = y + dy
                        if (fy !in 0 until h) continue
                        for (x in xs until xe) {
                            val fx = x + dx
                            if (fx !in 0 until w) continue
                            val i = y * w + x
                            val fv = f.y.u8(fy * w + fx)
                            val wt = weightTable[abs(refY.u8(i) - fv)]
                            if (wt == 0) continue
                            sumY[i] += fv * wt
                            wY[i] = (wY[i] + wt).toShort()
                            if ((x or y) and 1 == 0) {
                                val ci = (y shr 1) * cw + (x shr 1)
                                val cfi = (fy shr 1) * cw + (fx shr 1)
                                sumU[ci] += f.u.u8(cfi) * wt
                                sumV[ci] += f.v.u8(cfi) * wt
                                wC[ci] = (wC[ci] + wt).toShort()
                            }
                        }
                    }
                }
            }
        }.awaitAll()
    }

    fun result(): YuvFrame {
        val y = ByteArray(w * h) { i ->
            val wt = wY[i].toInt()
            ((sumY[i] + wt / 2) / wt).toByte()
        }
        val u = ByteArray(sumU.size) { i ->
            val wt = wC[i].toInt()
            ((sumU[i] + wt / 2) / wt).toByte()
        }
        val v = ByteArray(sumV.size) { i ->
            val wt = wC[i].toInt()
            ((sumV[i] + wt / 2) / wt).toByte()
        }
        return YuvFrame(w, h, y, u, v)
    }
}