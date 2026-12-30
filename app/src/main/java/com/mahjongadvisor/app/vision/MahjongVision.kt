package com.mahjongadvisor.app.vision

import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import com.mahjongadvisor.app.engine.Tile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

data class RecognizedTile(
    val index: Int,
    val tileIdx: Int,
    val code: String,
    val name: String,
    val score: Float,
    val source: String,
    val box: Rect,
    val crop: Bitmap
)

data class FrameMeta(
    val status: String,
    val gameX1: Int = 0,
    val gameX2: Int = 0,
    val ty1: Int = 0,
    val ty2: Int = 0,
    val th: Int = 0,
    val hasDrawnGap: Boolean = false
)

data class TableScanResult(
    val seenCounts: IntArray,
    val totalSeen: Int,
    val myMelds: IntArray
)

data class ActionPromptResult(
    val active: Boolean,
    val buttonCount: Int = 0,
    val targetIdx: Int = -1,
    val score: Float = 0f
)

/**
 * Zero-native-dependency pure Kotlin Mahjong computer-vision recognizer.
 * Runs directly on Android RGBA_8888 Bitmaps in ~15-40ms (no OpenCV .so bloat, no PNG disk I/O).
 */
class MahjongVision(private val store: TileTemplateStore) {

    // Fast inline RGB -> OpenCV-compatible HSV (H: 0..180, S: 0..255, V: 0..255)
    private fun rgbToHsv(c: Int, out: IntArray) {
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC
        val v = maxC
        val s = if (maxC == 0) 0 else (delta * 255) / maxC
        var h = 0
        if (delta != 0) {
            h = when (maxC) {
                r -> 30 * (g - b) / delta
                g -> 60 + 30 * (b - r) / delta
                else -> 120 + 30 * (r - g) / delta
            }
            if (h < 0) h += 180
        }
        out[0] = h
        out[1] = s
        out[2] = v
    }

    private fun isFelt(h: Int, s: Int, v: Int): Boolean =
        h in 68..112 && s > 38 && v in 28..195

    fun quickFrameSignature(bmp: Bitmap): Long {
        val w = bmp.width
        val h = bmp.height
        val y1 = (h * 0.75f).toInt()
        val y2 = (h * 0.88f).toInt()
        var hash = -3750763034362895579L
        val stepX = max(1, w / 48)
        for (y in intArrayOf(y1, (y1 + y2) / 2, y2, (h * 0.62f).toInt())) {
            if (y !in 0 until h) continue
            var x = 0
            while (x < w) {
                val c = bmp.getPixel(x, y) and 0xF0F0F0 // quantize to ignore minor compression/dither noise
                hash = (hash xor c.toLong()) * 1099511628211L
                x += stepX
            }
        }
        return hash
    }

    /**
     * Locate and segment bottom hand tiles in both full-screen and split-screen layouts.
     */
    fun segmentHandTiles(bmp: Bitmap): Pair<List<Rect>, FrameMeta> {
        val W = bmp.width
        val H = bmp.height
        val hsv = IntArray(3)

        // 1. Locate horizontal table region [gx1, gx2] via green/teal table felt (step 4px)
        val midY1 = (H * 0.22f).toInt()
        val midY2 = (H * 0.66f).toInt()
        val sw = W / 4
        val sh = max(1, (midY2 - midY1) / 4)
        val feltCol = IntArray(sw)
        val rowBuf = IntArray(W)

        var y = midY1
        while (y < midY2) {
            bmp.getPixels(rowBuf, 0, W, 0, y, W, 1)
            for (xi in 0 until sw) {
                rgbToHsv(rowBuf[xi * 4], hsv)
                if (isFelt(hsv[0], hsv[1], hsv[2])) feltCol[xi]++
            }
            y += 4
        }

        val feltThresh = (sh * 0.14f).toInt()
        var gx1 = -1
        var gx2 = -1
        var feltCount = 0
        for (xi in 0 until sw) {
            if (feltCol[xi] > feltThresh) {
                if (gx1 == -1) gx1 = xi * 4
                gx2 = min(W, xi * 4 + 4)
                feltCount++
            }
        }
        if (feltCount < sw * 0.26f || gx1 < 0 || gx2 - gx1 < W * 0.28f) {
            return emptyList<Rect>() to FrameMeta("no_table")
        }

        // 2. Locate hand-tile vertical band [ty1, ty2] in bottom 30% (step 2px)
        val by0 = (H * 0.70f).toInt()
        val by1 = (H * 0.96f).toInt()
        val gw = gx2 - gx1
        val rRows = (by1 - by0) / 2
        val rowWhite = FloatArray(rRows)
        val gw2 = max(1, gw / 2)
        for (ri in 0 until rRows) {
            val py = by0 + ri * 2
            bmp.getPixels(rowBuf, 0, gw, gx1, py, gw, 1)
            var wc = 0
            for (xi in 0 until gw2) {
                rgbToHsv(rowBuf[xi * 2], hsv)
                if (hsv[2] > 180 && hsv[1] < 48) wc++
            }
            rowWhite[ri] = wc.toFloat() / gw2
        }

        // Find tallest contiguous white band matching hand-tile height
        var bestStart = -1
        var bestLen = 0
        var curStart = -1
        var gap = 0
        for (ri in 0 until rRows) {
            if (rowWhite[ri] > 0.08f) {
                if (curStart == -1) curStart = ri
                gap = 0
            } else if (curStart != -1) {
                gap++
                if (gap > 4) {
                    val len = (ri - gap) - curStart + 1
                    val hPx = len * 2
                    if (hPx in (H * 0.06f).toInt()..(H * 0.22f).toInt() && len > bestLen) {
                        bestLen = len
                        bestStart = curStart
                    }
                    curStart = -1
                    gap = 0
                }
            }
        }
        if (curStart != -1) {
            val len = rRows - curStart
            val hPx = len * 2
            if (hPx in (H * 0.06f).toInt()..(H * 0.22f).toInt() && len > bestLen) {
                bestLen = len
                bestStart = curStart
            }
        }
        if (bestStart == -1 || bestLen < 30) {
            return emptyList<Rect>() to FrameMeta("no_hand_row", gx1, gx2)
        }

        val ty1 = by0 + bestStart * 2
        val ty2 = min(H, ty1 + bestLen * 2)
        val th = ty2 - ty1

        // 3. Mask hand-tile columns (excludes shorter melds and table felt; tolerates raised/selected tile)
        val stripH = max(1, th / 2)
        val stripPixels = IntArray(gw * th)
        bmp.getPixels(stripPixels, 0, gw, gx1, ty1, gw, th)

        val aboveY1 = max(0, ty1 - (th * 0.12f).toInt())
        val aboveY2 = max(aboveY1 + 1, ty1 - 3)
        val aboveH = aboveY2 - aboveY1
        val abovePixels = IntArray(gw * aboveH)
        bmp.getPixels(abovePixels, 0, gw, gx1, aboveY1, gw, aboveH)

        val isTileCol = BooleanArray(gw2)
        val aboveWhite = FloatArray(gw2)
        val topRows = max(4, (stripH * 0.08f).toInt())
        val botStart = (stripH * 0.92f).toInt()
        val lowerStart = (stripH * 0.26f).toInt()

        for (xi in 0 until gw2) {
            val px = xi * 2
            var topBright = 0
            var botBright = 0
            var lowerNotFelt = 0
            var lowerWhite = 0
            val lowerTotal = max(1, stripH - lowerStart)

            for (ri in 0 until stripH) {
                val c = stripPixels[(ri * 2) * gw + px]
                rgbToHsv(c, hsv)
                if (ri < topRows && hsv[2] > 142) topBright++
                if (ri >= botStart && hsv[2] > 140) botBright++
                if (ri >= lowerStart) {
                    if (!isFelt(hsv[0], hsv[1], hsv[2])) lowerNotFelt++
                    if (hsv[2] > 175 && hsv[1] < 50) lowerWhite++
                }
            }
            var abW = 0
            for (ay in 0 until aboveH step 2) {
                rgbToHsv(abovePixels[ay * gw + px], hsv)
                if (hsv[2] > 165 && hsv[1] < 55) abW++
            }
            val abDenom = max(1, (aboveH + 1) / 2)
            aboveWhite[xi] = abW.toFloat() / abDenom

            val okNotFelt = lowerNotFelt.toFloat() / lowerTotal > 0.85f
            val okTop = topBright.toFloat() / topRows > 0.45f
            val okBot = botBright.toFloat() / max(1, stripH - botStart) > 0.45f
            val okWhite = lowerWhite.toFloat() / lowerTotal > 0.14f
            isTileCol[xi] = okNotFelt && okTop && (okBot || aboveWhite[xi] > 0.45f) && okWhite
        }

        // Group contiguous columns (gaps > 12px separate hand block from newly drawn tile)
        val blocks = mutableListOf<Pair<Int, Int>>()
        var bs = -1
        var bgap = 0
        for (xi in 0 until gw2) {
            if (isTileCol[xi]) {
                if (bs == -1) bs = xi
                bgap = 0
            } else if (bs != -1) {
                bgap++
                if (bgap > 6) {
                    blocks.add(bs to (xi - bgap))
                    bs = -1
                    bgap = 0
                }
            }
        }
        if (bs != -1) blocks.add(bs to (gw2 - 1))

        val estW = (th / 2.0) * 0.725
        val tiles = mutableListOf<Rect>()
        val gaps = mutableListOf<Int>()
        var prevEnd = -1
        for ((bx1, bx2) in blocks) {
            val bw = bx2 - bx1 + 1
            if (bw < estW * 0.58) continue
            val n = max(1, (bw / estW).roundToInt())
            val actualW = bw.toDouble() / n
            val ar = actualW / (th / 2.0)
            if (ar !in 0.56..0.88) continue
            if (prevEnd != -1) gaps.add((bx1 - prevEnd) * 2)
            prevEnd = bx2
            for (k in 0 until n) {
                val tx1 = gx1 + ((bx1 + k * actualW) * 2).roundToInt()
                val tx2 = gx1 + ((bx1 + (k + 1) * actualW) * 2).roundToInt()
                val c1 = (bx1 + k * actualW + actualW * 0.2).toInt().coerceIn(0, gw2 - 1)
                val c2 = (bx1 + (k + 1) * actualW - actualW * 0.2).toInt().coerceIn(c1 + 1, gw2)
                var abSum = 0f
                for (ci in c1 until c2) abSum += aboveWhite[ci]
                val dy = if (abSum / max(1, c2 - c1) > 0.50f) -(th * 0.11f).toInt() else 0
                tiles.add(Rect(tx1.coerceIn(0, W - 2), max(0, ty1 + dy), tx2.coerceIn(tx1 + 2, W), (ty2 + dy).coerceIn(ty1 + 10, H)))
            }
        }

        if (tiles.isEmpty() || tiles.size > 14) {
            return emptyList<Rect>() to FrameMeta("bad_count_${tiles.size}", gx1, gx2, ty1, ty2, th)
        }
        val hasGap = gaps.isNotEmpty() && gaps.last() > 14
        return tiles to FrameMeta("ok", gx1, gx2, ty1, ty2, th, hasGap)
    }

    private fun cropNormalizedTile(bmp: Bitmap, box: Rect): Bitmap {
        val w = box.width()
        val h = box.height()
        val ix1 = (box.left + w * 0.06f).toInt().coerceIn(0, bmp.width - 2)
        val iy1 = (box.top + h * 0.05f).toInt().coerceIn(0, bmp.height - 2)
        val cw = (w * 0.88f).toInt().coerceIn(2, bmp.width - ix1)
        val ch = (h * 0.89f).toInt().coerceIn(2, bmp.height - iy1)
        val sub = Bitmap.createBitmap(bmp, ix1, iy1, cw, ch)
        val scaled = Bitmap.createScaledBitmap(sub, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H, true)
        if (scaled !== sub) sub.recycle()
        return scaled
    }

    private fun dot(a: FloatArray, b: FloatArray): Float {
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    /** Multi-channel shifted NCC over a region [y0..y1, x0..x1] with +-maxShift pixel alignment. */
    private fun shiftedRgbNcc(
        crop: IntArray,
        tmpl: IntArray,
        y0: Int,
        y1: Int,
        x0: Int,
        x1: Int,
        maxShift: Int = 3
    ): Float {
        val W = TileTemplateStore.TMPL_W
        val H = TileTemplateStore.TMPL_H
        var best = -1f
        for (dy in -maxShift..maxShift step 1) {
            for (dx in -maxShift..maxShift step 1) {
                var sumCr = 0.0; var sumCg = 0.0; var sumCb = 0.0
                var sumTr = 0.0; var sumTg = 0.0; var sumTb = 0.0
                var n = 0
                var y = y0
                while (y < y1) {
                    val cy = y + dy
                    if (cy in 0 until H) {
                        val cRow = cy * W
                        val tRow = y * W
                        var x = x0
                        while (x < x1) {
                            val cx = x + dx
                            if (cx in 0 until W) {
                                val cp = crop[cRow + cx]
                                val tp = tmpl[tRow + x]
                                sumCr += (cp shr 16) and 0xFF
                                sumCg += (cp shr 8) and 0xFF
                                sumCb += cp and 0xFF
                                sumTr += (tp shr 16) and 0xFF
                                sumTg += (tp shr 8) and 0xFF
                                sumTb += tp and 0xFF
                                n++
                            }
                            x += 2
                        }
                    }
                    y += 2
                }
                if (n < 20) continue
                val mCr = sumCr / n; val mCg = sumCg / n; val mCb = sumCb / n
                val mTr = sumTr / n; val mTg = sumTg / n; val mTb = sumTb / n
                var numR = 0.0; var denCr = 0.0; var denTr = 0.0
                var numG = 0.0; var denCg = 0.0; var denTg = 0.0
                var numB = 0.0; var denCb = 0.0; var denTb = 0.0
                y = y0
                while (y < y1) {
                    val cy = y + dy
                    if (cy in 0 until H) {
                        val cRow = cy * W
                        val tRow = y * W
                        var x = x0
                        while (x < x1) {
                            val cx = x + dx
                            if (cx in 0 until W) {
                                val cp = crop[cRow + cx]
                                val tp = tmpl[tRow + x]
                                val drC = ((cp shr 16) and 0xFF) - mCr
                                val dgC = ((cp shr 8) and 0xFF) - mCg
                                val dbC = (cp and 0xFF) - mCb
                                val drT = ((tp shr 16) and 0xFF) - mTr
                                val dgT = ((tp shr 8) and 0xFF) - mTg
                                val dbT = (tp and 0xFF) - mTb
                                numR += drC * drT; denCr += drC * drC; denTr += drT * drT
                                numG += dgC * dgT; denCg += dgC * dgC; denTg += dgT * dgT
                                numB += dbC * dbT; denCb += dbC * dbC; denTb += dbT * dbT
                            }
                            x += 2
                        }
                    }
                    y += 2
                }
                val rN = numR / (sqrt(denCr * denTr) + 1e-6)
                val gN = numG / (sqrt(denCg * denTg) + 1e-6)
                val bN = numB / (sqrt(denCb * denTb) + 1e-6)
                val avg = ((rN + gN + bN) / 3.0).toFloat()
                if (avg > best) best = avg
            }
        }
        return best
    }

    private fun balancedNcc(crop: IntArray, tmpl: IntArray): Float {
        val full = shiftedRgbNcc(crop, tmpl, 4, 84, 4, 60, maxShift = 3)
        val top = shiftedRgbNcc(crop, tmpl, 4, 42, 4, 60, maxShift = 3)
        val bot = shiftedRgbNcc(crop, tmpl, 44, 84, 4, 60, maxShift = 3)
        return 0.50f * full + 0.50f * min(top, bot)
    }

    /** Fallback color + tight-ink classifier for unseen tiles or river-vs-hand scale differences. */
    private fun classifyFallback(pixels: IntArray): Triple<Int, Float, String> {
        val W = TileTemplateStore.TMPL_W
        val H = TileTemplateStore.TMPL_H
        val hsv = IntArray(3)
        var redCnt = 0; var greenCnt = 0; var darkCnt = 0; var cyanTr = 0
        var total = 0
        for (y in 4 until H - 4) {
            val row = y * W
            for (x in 4 until W - 4) {
                rgbToHsv(pixels[row + x], hsv)
                val h = hsv[0]; val s = hsv[1]; val v = hsv[2]
                val isRed = (h <= 12 || h >= 165) && s > 75 && v > 50
                val isGreen = h in 35..80 && s > 60 && v > 35
                val isCyan = h in 80..108 && s > 65 && v > 110
                val isDark = v < 120 && !isRed && !isGreen && !isCyan
                if (isRed) redCnt++
                if (isGreen) greenCnt++
                if (isDark) darkCnt++
                if (y < 28 && x >= W - 26 && isCyan) cyanTr++
                total++
            }
        }
        val redR = redCnt.toFloat() / total
        val greenR = greenCnt.toFloat() / total
        val darkR = darkCnt.toFloat() / total

        // 1. 红中 (赖子 badge or pure centered red)
        if (cyanTr > 48 || (redR > 0.08f && greenR < 0.01f && darkR < 0.02f)) {
            return Triple(Tile.ZHONG, 0.90f, "cv_zhong")
        }

        // 2. Padding-invariant tight-ink real-template matching (fixes river-vs-hand honors & 1s/8s!)
        val qInk = computeTightInk(pixels, W, H)
        val map = store.entries
        if (qInk != null && map.isNotEmpty()) {
            val cands = when {
                redR < 0.012f && greenR < 0.012f && darkR > 0.03f -> intArrayOf(Tile.EAST, Tile.SOUTH, Tile.WEST, Tile.NORTH, Tile.BAI, 25)
                greenR > 0.07f && redR < 0.02f -> intArrayOf(Tile.FA, 9, 16, 11, 12, 14)
                else -> intArrayOf()
            }
            if (cands.isNotEmpty()) {
                var bestIdx = -1; var bestS = -1f; var secS = -1f
                for (ci in cands) {
                    val tInk = map[ci]?.tightInk ?: continue
                    val s = dot(qInk, tInk)
                    if (s > bestS) { secS = bestS; bestS = s; bestIdx = ci }
                    else if (s > secS) secS = s
                }
                if (bestIdx >= 0 && bestS >= 0.62f && (secS < 0f || bestS - secS >= 0.12f)) {
                    return Triple(bestIdx, min(0.92f, bestS), "ink_real")
                }
            }
        }

        // 3. 1s vs 发 by red-dot signature
        if (greenR > 0.06f && redR > 0.002f && redR < 0.03f) {
            return Triple(9, 0.78f, "cv_1s")
        }
        if (greenR > 0.08f && redR < 0.0015f) {
            return Triple(Tile.FA, 0.74f, "cv_fa")
        }

        // 4. Default to best tight-ink across all templates
        if (qInk != null && map.isNotEmpty()) {
            var bestIdx = 0; var bestS = -1f
            for (e in store.entryList) {
                val ti = e.tightInk ?: continue
                val s = dot(qInk, ti)
                if (s > bestS) { bestS = s; bestIdx = e.idx }
            }
            if (bestS >= 0.50f) return Triple(bestIdx, bestS, "ink_any")
        }
        return Triple(0, 0.2f, "unknown")
    }

    fun recognizeTileBitmap(norm64x88: Bitmap): Triple<Int, Float, String> {
        val W = TileTemplateStore.TMPL_W
        val H = TileTemplateStore.TMPL_H
        val pixels = IntArray(W * H)
        norm64x88.getPixels(pixels, 0, W, 0, 0, W, H)
        return recognizeTilePixels(pixels)
    }

    private fun recognizeTilePixels(pixels: IntArray): Triple<Int, Float, String> {
        val list = store.entryList
        var bestIdx = -1
        var bestScore = -1f
        var secondScore = -1f

        if (list.isNotEmpty()) {
            val qVec = computeFastVec(pixels, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H)
            // Shortlist top-4 by fast cosine dot product
            val top = list.map { it to dot(qVec, it.fastVec) }.sortedByDescending { it.second }.take(4)
            val scored = top.map { (e, _) -> e.idx to balancedNcc(pixels, e.rgb64x88) }.sortedByDescending { it.second }
            if (scored.isNotEmpty()) {
                bestIdx = scored[0].first
                bestScore = scored[0].second
            }
            if (scored.size >= 2) secondScore = scored[1].second
        }

        if (bestIdx >= 0 && bestScore >= 0.80f) {
            return Triple(bestIdx, bestScore, "template")
        }
        if (bestIdx >= 0 && bestScore >= 0.64f && (bestScore - secondScore) >= 0.14f) {
            return Triple(bestIdx, bestScore, "template_margin")
        }

        val (fbIdx, fbScore, fbSrc) = classifyFallback(pixels)
        if (fbIdx == bestIdx && bestScore >= 0.58f) {
            return Triple(fbIdx, max(bestScore, fbScore), "tmpl+cv")
        }
        if (bestIdx >= 0 && bestScore >= 0.74f && fbScore < 0.78f) {
            return Triple(bestIdx, bestScore, "template_med")
        }
        return Triple(fbIdx, fbScore, fbSrc)
    }

    fun recognizeFrame(bmp: Bitmap, wildTile: Int = Tile.ZHONG): Pair<List<RecognizedTile>, FrameMeta> {
        val (boxes, meta) = segmentHandTiles(bmp)
        if (boxes.isEmpty()) return emptyList<RecognizedTile>() to meta

        val results = mutableListOf<RecognizedTile>()
        for ((i, box) in boxes.withIndex()) {
            val crop = cropNormalizedTile(bmp, box)
            val (tIdx, score, src) = recognizeTileBitmap(crop)
            results.add(
                RecognizedTile(
                    index = i,
                    tileIdx = tIdx,
                    code = Tile.CODES[tIdx],
                    name = Tile.NAMES[tIdx],
                    score = (score * 1000).roundToInt() / 1000f,
                    source = src,
                    box = box,
                    crop = crop
                )
            )
        }

        // Hand sort-order sanity guard (prevents 1s misread as 发 when sitting left of 条/筒/风)
        val n = results.size
        val sortedEnd = if (n % 3 == 2 && meta.hasDrawnGap) n - 1 else n
        for (i in 0 until sortedEnd) {
            val r = results[i]
            if (r.tileIdx == Tile.FA && i + 1 < sortedEnd) {
                val nextRank = Tile.sortRank(results[i + 1].tileIdx, wildTile)
                if (nextRank in 10..31) {
                    results[i] = r.copy(tileIdx = 9, code = Tile.CODES[9], name = Tile.NAMES[9], source = "order_fix_1s")
                }
            }
        }
        return results to meta
    }

    /**
     * Scan 4 rivers + bottom-right own melds for visible discarded/melded tiles.
     * Called ONLY during waiting turns so discard-turn latency stays ~20ms.
     */
    fun detectTableTiles(bmp: Bitmap, meta: FrameMeta, handBoxes: List<Rect>, wildTile: Int): TableScanResult {
        val counts = IntArray(Tile.COUNT)
        val myMelds = mutableListOf<Int>()
        if (meta.status != "ok" || meta.th <= 0) return TableScanResult(counts, 0, intArrayOf())

        val W = bmp.width
        val H = bmp.height
        val gx1 = meta.gameX1
        val gx2 = meta.gameX2
        val gw = gx2 - gx1
        val th = meta.th
        val tcx = gx1 + gw / 2f

        // 1. Scan 4 river zones around center table
        data class RiverZone(val x1: Int, val y1: Int, val x2: Int, val y2: Int, val tw: Float, val thE: Float, val rotDeg: Float)
        val zones = listOf(
            // Bottom river (upright 0 deg)
            RiverZone(gx1 + (gw * 0.28f).toInt(), (H * 0.51f).toInt(), gx1 + (gw * 0.72f).toInt(), max((H * 0.53f).toInt(), meta.ty1 - 40), th * 0.402f, th * 0.46f, 0f),
            // Top river (upside down 180 deg)
            RiverZone(gx1 + (gw * 0.28f).toInt(), (H * 0.24f).toInt(), gx1 + (gw * 0.72f).toInt(), (H * 0.41f).toInt(), th * 0.368f, th * 0.42f, 180f),
            // Left river (90 CW on screen -> rotate -90)
            RiverZone(gx1 + (gw * 0.20f).toInt(), (H * 0.32f).toInt(), (tcx - gw * 0.08f).toInt(), (H * 0.56f).toInt(), th * 0.52f, th * 0.295f, -90f),
            // Right river (90 CCW on screen -> rotate +90)
            RiverZone((tcx + gw * 0.08f).toInt(), (H * 0.32f).toInt(), gx1 + (gw * 0.80f).toInt(), (H * 0.56f).toInt(), th * 0.55f, th * 0.30f, 90f)
        )

        val hsv = IntArray(3)
        for (z in zones) {
            val zx1 = z.x1.coerceIn(0, W - 10)
            val zy1 = z.y1.coerceIn(0, H - 10)
            val zx2 = z.x2.coerceIn(zx1 + 10, W)
            val zy2 = z.y2.coerceIn(zy1 + 10, H)
            val zw = zx2 - zx1
            val zh = zy2 - zy1
            if (zw < 60 || zh < 50) continue

            // Find tight white bounding box of discarded tiles in this zone (step 3px)
            var bx1 = zw; var bx2 = -1; var by1 = zh; var by2 = -1
            var whiteHits = 0
            val px = IntArray(zw * zh)
            bmp.getPixels(px, 0, zw, zx1, zy1, zw, zh)
            var yy = 0
            while (yy < zh) {
                val r = yy * zw
                var xx = 0
                while (xx < zw) {
                    rgbToHsv(px[r + xx], hsv)
                    if (hsv[2] > 178 && hsv[1] < 40) {
                        if (xx < bx1) bx1 = xx
                        if (xx > bx2) bx2 = xx
                        if (yy < by1) by1 = yy
                        if (yy > by2) by2 = yy
                        whiteHits++
                    }
                    xx += 3
                }
                yy += 3
            }
            if (whiteHits < 120 || bx2 - bx1 < z.tw * 0.65f || by2 - by1 < z.thE * 0.65f) continue

            val bw = bx2 - bx1 + 1
            val bh = by2 - by1 + 1
            val nx = max(1, (bw / z.tw).roundToInt()).coerceAtMost(8)
            val ny = max(1, (bh / z.thE).roundToInt()).coerceAtMost(6)
            val cw = bw.toFloat() / nx
            val ch = bh.toFloat() / ny
            if (cw !in (z.tw * 0.68f)..(z.tw * 1.42f) || ch !in (z.thE * 0.68f)..(z.thE * 1.42f)) continue

            for (r in 0 until ny) {
                for (c in 0 until nx) {
                    val cx1 = zx1 + bx1 + (c * cw).roundToInt()
                    val cy1 = zy1 + by1 + (r * ch).roundToInt()
                    val ccw = cw.roundToInt().coerceIn(20, W - cx1)
                    val cch = ch.roundToInt().coerceIn(20, H - cy1)
                    val norm = cropRiverFace(bmp, cx1, cy1, ccw, cch, z.rotDeg) ?: continue
                    val idx = recognizeRiverBitmap(norm, wildTile)
                    norm.recycle()
                    if (idx in 0 until Tile.COUNT && counts[idx] < 4) counts[idx]++
                }
            }
        }

        // 2. Scan bottom-right own open melds (right of hand tiles)
        if (handBoxes.isNotEmpty()) {
            val mx1 = (handBoxes.last().right + 28).coerceAtMost(W - 10)
            val mx2 = (gx2 - (gw * 0.03f).toInt()).coerceAtLeast(mx1 + 1)
            val my1 = meta.ty1.coerceIn(0, H - 10)
            val my2 = meta.ty2.coerceIn(my1 + 10, H)
            val mw = mx2 - mx1
            val mh = my2 - my1
            if (mw > th * 0.85f && mh > th * 0.45f) {
                val mpx = IntArray(mw * mh)
                bmp.getPixels(mpx, 0, mw, mx1, my1, mw, mh)
                // Column white profile to separate multiple melds (1..4 melds)
                val colW = BooleanArray(mw / 2)
                for (xi in colW.indices) {
                    var wc = 0
                    var yy = 0
                    while (yy < mh) {
                        rgbToHsv(mpx[yy * mw + xi * 2], hsv)
                        if (hsv[2] > 175 && hsv[1] < 42) wc++
                        yy += 3
                    }
                    colW[xi] = wc > mh / 12
                }
                var ms = -1; var mgap = 0
                val mBlocks = mutableListOf<Pair<Int, Int>>()
                for (xi in colW.indices) {
                    if (colW[xi]) { if (ms == -1) ms = xi; mgap = 0 }
                    else if (ms != -1) {
                        mgap++
                        if (mgap > 8) { mBlocks.add(ms * 2 to (xi - mgap) * 2); ms = -1; mgap = 0 }
                    }
                }
                if (ms != -1) mBlocks.add(ms * 2 to (mw - 1))

                for ((mb1, mb2) in mBlocks) {
                    val mbw = mb2 - mb1
                    if (mbw < th * 0.85f) continue
                    val nTiles = (mbw / (th * 0.44f)).roundToInt().coerceIn(3, 4)
                    val cw = mbw / nTiles
                    var bestIdx = -1; var bestS = -1f
                    for (ti in intArrayOf(0, nTiles - 1)) {
                        val norm = cropRiverFace(bmp, mx1 + mb1 + ti * cw, my1, cw, mh, 0f) ?: continue
                        val (idx, s) = recognizeRiverBitmapWithScore(norm, wildTile)
                        norm.recycle()
                        if (idx >= 0 && s > bestS) { bestS = s; bestIdx = idx }
                    }
                    if (bestIdx in 0 until Tile.COUNT) {
                        counts[bestIdx] = min(4, counts[bestIdx] + nTiles)
                        myMelds.add(bestIdx)
                    }
                }
            }
        }

        return TableScanResult(counts, counts.sum(), myMelds.toIntArray())
    }

    private fun cropRiverFace(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int, rotDeg: Float): Bitmap? {
        val isHoriz = abs(rotDeg) == 90f
        val tx1 = (x + w * (if (isHoriz) 0.06f else 0.04f)).toInt().coerceIn(0, bmp.width - 4)
        val ty1 = (y + h * 0.03f).toInt().coerceIn(0, bmp.height - 4)
        val tw = (w * (if (isHoriz) 0.88f else 0.92f)).toInt().coerceIn(4, bmp.width - tx1)
        val th = (h * (if (isHoriz) 0.85f else 0.83f)).toInt().coerceIn(4, bmp.height - ty1)
        val sub = Bitmap.createBitmap(bmp, tx1, ty1, tw, th)

        // Check tile face has enough white ivory (rejects empty corner cells in L-shaped rivers)
        val px = IntArray(tw * th)
        sub.getPixels(px, 0, tw, 0, 0, tw, th)
        val hsv = IntArray(3)
        var wc = 0
        for (i in px.indices step 2) {
            rgbToHsv(px[i], hsv)
            if (hsv[2] > 170 && hsv[1] < 48) wc++
        }
        if (wc.toFloat() / max(1, px.size / 2) < 0.25f) {
            sub.recycle()
            return null
        }

        val oriented = if (rotDeg != 0f) {
            val m = Matrix().apply { postRotate(rotDeg) }
            val r = Bitmap.createBitmap(sub, 0, 0, sub.width, sub.height, m, true)
            sub.recycle()
            r
        } else sub

        val scaled = Bitmap.createScaledBitmap(oriented, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H, true)
        if (scaled !== oriented) oriented.recycle()
        return scaled
    }

    private fun recognizeRiverBitmap(norm: Bitmap, wildTile: Int): Int =
        recognizeRiverBitmapWithScore(norm, wildTile).first

    private fun recognizeRiverBitmapWithScore(norm: Bitmap, wildTile: Int): Pair<Int, Float> {
        val list = store.entryList
        if (list.isEmpty()) return -1 to 0f
        val W = TileTemplateStore.TMPL_W
        val H = TileTemplateStore.TMPL_H
        val pixels = IntArray(W * H)
        norm.getPixels(pixels, 0, W, 0, 0, W, H)

        val qVec = computeFastVec(pixels, W, H)
        val top = list.filter { it.idx != wildTile }.map { it to dot(qVec, it.fastVec) }
            .sortedByDescending { it.second }.take(6)

        var bestIdx = -1; var bestS = -1f
        for ((e, _) in top) {
            val s = shiftedRgbNcc(pixels, e.rgb64x88, 6, 82, 6, 58, maxShift = 4)
            if (s > bestS) { bestS = s; bestIdx = e.idx }
        }
        if (bestIdx >= 0 && bestS >= 0.56f) return bestIdx to bestS

        // Try tight-ink fallback for honors on tilted river tiles
        val qInk = computeTightInk(pixels, W, H)
        if (qInk != null) {
            var iBest = -1; var iS = -1f
            for ((e, _) in top) {
                val ti = e.tightInk ?: continue
                val s = dot(qInk, ti)
                if (s > iS) { iS = s; iBest = e.idx }
            }
            if (iBest >= 0 && iS >= 0.68f) return iBest to iS
        }
        return -1 to bestS
    }

    /**
     * Detect on-screen glowing golden 碰/杠/胡 action buttons & identify which pair/triplet was discarded.
     */
    fun detectActionPrompt(bmp: Bitmap, meta: FrameMeta, pairTileIndices: List<Int>, wildTile: Int): ActionPromptResult {
        if (meta.status != "ok" || meta.th <= 0) return ActionPromptResult(false)
        val W = bmp.width
        val H = bmp.height
        val gw = meta.gameX2 - meta.gameX1
        val by1 = max(0, meta.ty1 - (H * 0.22f).toInt())
        val by2 = max(by1 + 20, meta.ty1 - 12)
        val bx1 = meta.gameX1 + (gw * 0.30f).toInt()
        val bx2 = (meta.gameX2 - (gw * 0.04f).toInt()).coerceAtLeast(bx1 + 20)
        val rw = bx2 - bx1
        val rh = by2 - by1

        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, bx1, by1, rw, rh)
        val hsv = IntArray(3)
        var goldCount = 0
        var y = 0
        while (y < rh) {
            val row = y * rw
            var x = 0
            while (x < rw) {
                rgbToHsv(px[row + x], hsv)
                if (hsv[0] in 10..34 && hsv[1] > 105 && hsv[2] > 175) goldCount++
                x += 3
            }
            y += 3
        }
        // A 220x220 golden button at 3x3 step has ~3500+ golden pixels
        val minGold = max(600, ((meta.th * 0.6f) * (meta.th * 0.6f) / 14f).toInt())
        if (goldCount < minGold) return ActionPromptResult(false)

        val cands = pairTileIndices.filter { it != wildTile }
        if (cands.isEmpty()) return ActionPromptResult(true, 1, -1, 0f)
        if (cands.size == 1) return ActionPromptResult(true, 1, cands[0], 1f)

        // Multiple pairs/triplets: find orange discard pointer on center table & match tile directly below it
        val mx1 = meta.gameX1 + (gw * 0.16f).toInt()
        val mx2 = meta.gameX1 + (gw * 0.84f).toInt()
        val my1 = (H * 0.18f).toInt()
        val my2 = max(my1 + 20, by1 + 20)
        val mw = mx2 - mx1; val mh = my2 - my1
        val mpx = IntArray(mw * mh)
        bmp.getPixels(mpx, 0, mw, mx1, my1, mw, mh)

        var sumX = 0L; var sumY = 0L; var maxY = -1; var oCnt = 0
        y = 0
        while (y < mh) {
            val row = y * mw
            var x = 0
            while (x < mw) {
                rgbToHsv(mpx[row + x], hsv)
                if (hsv[0] in 7..23 && hsv[1] > 185 && hsv[2] > 215) {
                    sumX += x; sumY += y; oCnt++
                    if (y > maxY) maxY = y
                }
                x += 2
            }
            y += 2
        }
        if (oCnt < 45) return ActionPromptResult(true, 1, -1, 0f)

        val pcx = mx1 + (sumX / oCnt).toInt()
        val tipY = my1 + maxY
        val patchX = (pcx - (meta.th * 0.34f).toInt()).coerceIn(0, W - 40)
        val patchY = (tipY + 4).coerceIn(0, H - 40)
        val patchW = (meta.th * 0.68f).toInt().coerceIn(40, W - patchX)
        val patchH = (meta.th * 0.56f).toInt().coerceIn(40, H - patchY)

        var bestIdx = -1; var bestS = -1f
        for (rot in floatArrayOf(0f, 90f, 180f, -90f)) {
            val norm = cropRiverFace(bmp, patchX, patchY, patchW, patchH, rot) ?: continue
            val pPixels = IntArray(TileTemplateStore.TMPL_W * TileTemplateStore.TMPL_H)
            norm.getPixels(pPixels, 0, TileTemplateStore.TMPL_W, 0, 0, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H)
            norm.recycle()
            for (ci in cands) {
                val tmpl = store.entries[ci] ?: continue
                val s = shiftedRgbNcc(pPixels, tmpl.rgb64x88, 6, 82, 6, 58, maxShift = 4)
                if (s > bestS) { bestS = s; bestIdx = ci }
            }
        }
        return ActionPromptResult(true, 1, if (bestS >= 0.40f) bestIdx else -1, bestS)
    }
}
