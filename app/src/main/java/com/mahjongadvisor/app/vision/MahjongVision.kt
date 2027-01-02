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
    val hasDrawnGap: Boolean = false,
    val occluded: Boolean = false,
    val occludedReason: String = "",
    val avgScore: Float = 1f,
    val detectedOwnMelds: Int = 0
)

data class TableScanResult(
    val seenCounts: IntArray,
    val totalSeen: Int,
    val myMelds: IntArray
)

enum class ActionButtonType { PASS, PONG, KONG, HU }

data class DetectedActionButton(
    val type: ActionButtonType,
    val rect: Rect
)

data class ActionPromptResult(
    val active: Boolean,
    val buttonCount: Int = 0,
    val hasPass: Boolean = false,
    val hasPong: Boolean = false,
    val hasKong: Boolean = false,
    val hasHu: Boolean = false,
    val buttons: List<DetectedActionButton> = emptyList(),
    val targetIdx: Int = -1,
    val score: Float = 0f
) {
    fun rectOf(type: ActionButtonType): Rect? = buttons.firstOrNull { it.type == type }?.rect
}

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
                val c = bmp.getPixel(x, y) and 0xF0F0F0
                hash = (hash xor c.toLong()) * 1099511628211L
                x += stepX
            }
        }
        return hash
    }

    /**
     * Quick-count visible own open melds on bottom-right of hand row (~1.5ms).
     * Used to cross-check handCount + 3 * visibleMelds == 13 or 14 (occlusion detection!).
     */
    private fun countVisibleOwnMelds(bmp: Bitmap, gx2: Int, gw: Int, ty1: Int, ty2: Int, th: Int, handRight: Int): Int {
        val W = bmp.width
        val H = bmp.height
        val mx1 = (handRight + (th * 0.10f).toInt()).coerceAtMost(W - 10)
        val mx2 = (gx2 - (gw * 0.02f).toInt()).coerceAtLeast(mx1 + 1)
        val my1 = ty1.coerceIn(0, H - 10)
        val my2 = ty2.coerceIn(my1 + 10, H)
        val mw = mx2 - mx1
        val mh = my2 - my1
        if (mw < th * 0.75f || mh < th * 0.40f) return 0

        val mpx = IntArray(mw * mh)
        bmp.getPixels(mpx, 0, mw, mx1, my1, mw, mh)
        val hsv = IntArray(3)
        val colW = BooleanArray(mw / 2)
        val minWhiteSamples = max(4, mh / 22)
        for (xi in colW.indices) {
            var wc = 0
            var yy = 0
            while (yy < mh) {
                rgbToHsv(mpx[yy * mw + xi * 2], hsv)
                if (hsv[2] > 165 && hsv[1] < 52) wc++
                yy += 3
            }
            colW[xi] = wc >= minWhiteSamples
        }
        var ms = -1
        var mgap = 0
        var count = 0
        for (xi in colW.indices) {
            if (colW[xi]) {
                if (ms == -1) ms = xi
                mgap = 0
            } else if (ms != -1) {
                mgap++
                if (mgap > 12) {
                    val bw = (xi - mgap - ms) * 2
                    if (bw >= th * 0.65f) {
                        count += max(1, (bw / (th * 1.28f)).roundToInt()).coerceAtMost(4)
                    }
                    ms = -1
                    mgap = 0
                }
            }
        }
        if (ms != -1) {
            val bw = (colW.size - ms) * 2
            if (bw >= th * 0.65f) {
                count += max(1, (bw / (th * 1.28f)).roundToInt()).coerceAtMost(4)
            }
        }
        return count.coerceAtMost(4)
    }

    /**
     * Locate and segment bottom hand tiles in both full-screen and split-screen layouts,
     * with built-in occlusion & modal-popup detection.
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
        var darkPixels = 0
        var totalMidPixels = 0

        var y = midY1
        while (y < midY2) {
            bmp.getPixels(rowBuf, 0, W, 0, y, W, 1)
            for (xi in 0 until sw) {
                rgbToHsv(rowBuf[xi * 4], hsv)
                if (isFelt(hsv[0], hsv[1], hsv[2])) feltCol[xi]++
                if (hsv[2] < 48) darkPixels++
                totalMidPixels++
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
        if (feltCount < sw * 0.24f || gx1 < 0 || gx2 - gx1 < W * 0.28f) {
            // Check if a dimmed modal/settlement dialog is covering a mahjong screen vs totally outside game
            val darkRatio = darkPixels.toFloat() / max(1, totalMidPixels)
            if (feltCount >= sw * 0.08f && darkRatio > 0.35f) {
                return emptyList<Rect>() to FrameMeta("occluded", occluded = true, occludedReason = "检测到弹窗或界面遮挡")
            }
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
            return emptyList<Rect>() to FrameMeta(
                status = if (tiles.isNotEmpty()) "occluded" else "bad_count_0",
                gameX1 = gx1, gameX2 = gx2, ty1 = ty1, ty2 = ty2, th = th,
                occluded = tiles.size > 14,
                occludedReason = if (tiles.size > 14) "手牌区存在弹窗/杂物干扰" else ""
            )
        }

        // Occlusion Guard A: Huge internal gap inside hand row (popup/floating window covering middle of hand!)
        val maxNormalGap = (th * 0.90f).toInt()
        val hasHugeInternalGap = gaps.any { it > maxNormalGap }
        val hasMultipleGaps = gaps.count { it > 18 } >= 2
        if (hasHugeInternalGap || hasMultipleGaps) {
            return emptyList<Rect>() to FrameMeta(
                status = "occluded",
                gameX1 = gx1, gameX2 = gx2, ty1 = ty1, ty2 = ty2, th = th,
                occluded = true,
                occludedReason = "手牌中间被弹窗/悬浮窗遮挡"
            )
        }

        // Occlusion Guard B: Cross-check hand tile count vs visible own open melds!
        // In Mahjong: handCount + 3 * ownMelds MUST equal 13 or 14.
        // If only 1..11 tiles are seen because an overlay covers part of the hand, ownMelds will be 0 -> OCCLUDED!
        val n = tiles.size
        val visibleOwnMelds = countVisibleOwnMelds(bmp, gx2, gw, ty1, ty2, th, tiles.last().right)
        if (n % 3 == 0) {
            return emptyList<Rect>() to FrameMeta(
                status = "occluded",
                gameX1 = gx1, gameX2 = gx2, ty1 = ty1, ty2 = ty2, th = th,
                occluded = true,
                occludedReason = "手牌疑似被遮挡（仅识别到${n}张）",
                detectedOwnMelds = visibleOwnMelds
            )
        }
        val expectedMelds = (14 - n) / 3
        // Only treat missing melds as occlusion when heavily truncated (n <= 5, e.g. popup covering most of hand)
        // so valid 7/8/10/11-tile hands with a dimmer/narrower meld never get stuck in "occluded"!
        if (n <= 5 && expectedMelds >= 1 && visibleOwnMelds < expectedMelds) {
            return emptyList<Rect>() to FrameMeta(
                status = "occluded",
                gameX1 = gx1, gameX2 = gx2, ty1 = ty1, ty2 = ty2, th = th,
                occluded = true,
                occludedReason = "手牌被遮挡（仅见${n}张，明牌${visibleOwnMelds}组）",
                detectedOwnMelds = visibleOwnMelds
            )
        }

        val hasGap = gaps.isNotEmpty() && gaps.last() > 14
        return tiles to FrameMeta(
            status = "ok",
            gameX1 = gx1, gameX2 = gx2, ty1 = ty1, ty2 = ty2, th = th,
            hasDrawnGap = hasGap,
            detectedOwnMelds = visibleOwnMelds
        )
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

        if (cyanTr > 48 || (redR > 0.08f && greenR < 0.01f && darkR < 0.02f)) {
            return Triple(Tile.ZHONG, 0.90f, "cv_zhong")
        }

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

        if (greenR > 0.06f && redR > 0.002f && redR < 0.03f) {
            return Triple(9, 0.78f, "cv_1s")
        }
        if (greenR > 0.08f && redR < 0.0015f) {
            return Triple(Tile.FA, 0.74f, "cv_fa")
        }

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
        if (boxes.isEmpty() || meta.occluded) return emptyList<RecognizedTile>() to meta

        val results = mutableListOf<RecognizedTile>()
        var scoreSum = 0f
        var lowConfCount = 0
        for ((i, box) in boxes.withIndex()) {
            val crop = cropNormalizedTile(bmp, box)
            val (tIdx, score, src) = recognizeTileBitmap(crop)
            scoreSum += score
            if (score < 0.48f || src == "unknown") lowConfCount++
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

        val avgScore = scoreSum / max(1, results.size)
        // Occlusion Guard C: Multiple tiles have low confidence (translucent overlay / animation / finger)
        if (avgScore < 0.56f || lowConfCount >= 2) {
            for (r in results) if (!r.crop.isRecycled) r.crop.recycle()
            return emptyList<RecognizedTile>() to meta.copy(
                status = "occluded",
                occluded = true,
                occludedReason = "牌面被遮挡或动画过渡中",
                avgScore = avgScore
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
        return results to meta.copy(avgScore = avgScore)
    }

    /**
     * Perspective-calibrated 4-river + 4-player-meld table scanner.
     * Accurately deducts every visible discarded and melded tile from live remaining counts!
     * Rejects white modal popups (such as the in-game 听牌 hint box) so dead-tile counts stay clean.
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
        val th = meta.th.toFloat()
        val tcx = (gx1 + gx2) / 2f
        val hsv = IntArray(3)

        fun scanSlot(x1f: Float, y1f: Float, x2f: Float, y2f: Float, rotDeg: Float, minNcc: Float) {
            val x1 = x1f.roundToInt().coerceIn(0, W - 20)
            val y1 = y1f.roundToInt().coerceIn(0, H - 20)
            val x2 = x2f.roundToInt().coerceIn(x1 + 16, W)
            val y2 = y2f.roundToInt().coerceIn(y1 + 16, H)
            val sw = x2 - x1
            val sh = y2 - y1
            if (sw < 18 || sh < 18) return

            // Fast check for white tile face + ink (rejects felt & giant featureless white popups!)
            val px = IntArray(sw * sh)
            bmp.getPixels(px, 0, sw, x1, y1, sw, sh)
            var whiteCnt = 0
            var feltCnt = 0
            var inkCnt = 0
            var samples = 0
            var yy = 0
            while (yy < sh) {
                val r = yy * sw
                var xx = 0
                while (xx < sw) {
                    rgbToHsv(px[r + xx], hsv)
                    val isF = isFelt(hsv[0], hsv[1], hsv[2])
                    if (isF) feltCnt++
                    if (hsv[2] > 168 && hsv[1] < 46) whiteCnt++
                    if (!isF && (hsv[1] > 55 || hsv[2] < 120)) inkCnt++
                    samples++
                    xx += 3
                }
                yy += 3
            }
            if (samples < 20) return
            val whiteR = whiteCnt.toFloat() / samples
            val feltR = feltCnt.toFloat() / samples
            val inkR = inkCnt.toFloat() / samples
            if (whiteR < 0.24f || feltR > 0.36f || inkR < 0.022f) return

            val sub = Bitmap.createBitmap(bmp, x1, y1, sw, sh)
            val oriented = if (rotDeg != 0f) {
                val m = Matrix().apply { postRotate(rotDeg) }
                val r = Bitmap.createBitmap(sub, 0, 0, sub.width, sub.height, m, true)
                sub.recycle()
                r
            } else sub
            val norm = Bitmap.createScaledBitmap(oriented, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H, true)
            if (norm !== oriented) oriented.recycle()

            val (idx, sc) = recognizeRiverBitmapWithScore(norm, wildTile)
            norm.recycle()
            if (idx in 0 until Tile.COUNT && sc >= minNcc && counts[idx] < 4) {
                counts[idx]++
            }
        }

        // 1A. Bottom river (3 rows x 6 cols, upright 0 deg)
        val bRows = arrayOf(
            floatArrayOf(0.541f, 0.590f, 0.376f),
            floatArrayOf(0.591f, 0.642f, 0.402f),
            floatArrayOf(0.644f, 0.699f, 0.428f)
        )
        for (row in bRows) {
            val pitch = th * row[2]
            val tw = pitch * 0.89f
            val ry1 = row[0] * H
            val ry2 = row[1] * H
            for (c in 0 until 6) {
                val cx = tcx + (c - 2.5f) * pitch
                scanSlot(cx - tw / 2f, ry1, cx + tw / 2f, ry2, 0f, 0.54f)
            }
        }

        // 1B. Top river (3 rows x 6 cols, rotated 180 deg)
        val tRows = arrayOf(
            floatArrayOf(0.324f, 0.367f, 0.354f),
            floatArrayOf(0.283f, 0.323f, 0.340f),
            floatArrayOf(0.242f, 0.282f, 0.340f)
        )
        for (row in tRows) {
            val pitch = th * row[2]
            val tw = pitch * 0.90f
            val ry1 = row[0] * H
            val ry2 = row[1] * H
            for (c in 0 until 6) {
                val cx = tcx + (c - 2.5f) * pitch
                scanSlot(cx - tw / 2f, ry1, cx + tw / 2f, ry2, 180f, 0.54f)
            }
        }

        // 1C. Left & Right rivers (6 rows x 3 cols, mirror-symmetric around tcx, distances in th units!)
        val lrRows = arrayOf(
            floatArrayOf(0.342f, 0.378f, 1.32f, 0.500f),
            floatArrayOf(0.376f, 0.415f, 1.35f, 0.515f),
            floatArrayOf(0.412f, 0.451f, 1.38f, 0.530f),
            floatArrayOf(0.448f, 0.488f, 1.41f, 0.545f),
            floatArrayOf(0.484f, 0.525f, 1.44f, 0.560f),
            floatArrayOf(0.521f, 0.564f, 1.47f, 0.575f)
        )
        for (row in lrRows) {
            val ry1 = row[0] * H
            val ry2 = row[1] * H
            val innerTh = row[2]
            val stepTh = row[3]
            val tw = stepTh * th * 0.84f
            for (col in 0 until 3) {
                val dist = (innerTh + col * stepTh) * th
                // Left river (-90 deg)
                scanSlot(tcx - dist - tw / 2f, ry1, tcx - dist + tw / 2f, ry2, -90f, 0.49f)
                // Right river (+90 deg)
                scanSlot(tcx + dist - tw / 2f, ry1, tcx + dist + tw / 2f, ry2, 90f, 0.49f)
            }
        }

        // 2. Scan bottom-right own open melds (right of hand tiles)
        if (handBoxes.isNotEmpty()) {
            val mx1 = (handBoxes.last().right + (th * 0.10f).toInt()).coerceAtMost(W - 10)
            val mx2 = (gx2 - (gw * 0.02f).toInt()).coerceAtLeast(mx1 + 1)
            val my1 = meta.ty1.coerceIn(0, H - 10)
            val my2 = meta.ty2.coerceIn(my1 + 10, H)
            val mw = mx2 - mx1
            val mh = my2 - my1
            if (mw > th * 0.80f && mh > th * 0.42f) {
                val mpx = IntArray(mw * mh)
                bmp.getPixels(mpx, 0, mw, mx1, my1, mw, mh)
                val colW = BooleanArray(mw / 2)
                for (xi in colW.indices) {
                    var wc = 0
                    var yy = 0
                    while (yy < mh) {
                        rgbToHsv(mpx[yy * mw + xi * 2], hsv)
                        if (hsv[2] > 175 && hsv[1] < 44) wc++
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
                        if (mgap > 7) { mBlocks.add(ms * 2 to (xi - mgap) * 2); ms = -1; mgap = 0 }
                    }
                }
                if (ms != -1) mBlocks.add(ms * 2 to (mw - 1))

                for ((mb1, mb2) in mBlocks) {
                    val mbw = mb2 - mb1
                    if (mbw < th * 0.80f) continue
                    val nTiles = (mbw / (th * 0.44f)).roundToInt().coerceIn(3, 4)
                    val cw = mbw / nTiles
                    var bestIdx = -1; var bestS = -1f
                    // Avoid middle tile (index 1) which often has golden Pong arrow overlay!
                    for (ti in intArrayOf(0, nTiles - 1)) {
                        val norm = cropRiverFace(bmp, mx1 + mb1 + ti * cw, my1, cw, mh, 0f) ?: continue
                        val (idx, s) = recognizeRiverBitmapWithScore(norm, wildTile)
                        norm.recycle()
                        if (idx >= 0 && s > bestS) { bestS = s; bestIdx = idx }
                    }
                    if (bestIdx in 0 until Tile.COUNT && bestS >= 0.48f) {
                        counts[bestIdx] = min(4, counts[bestIdx] + nTiles)
                        myMelds.add(bestIdx)
                    }
                }
            }
        }

        // 3. Scan top opponent's open melds [y: 0.095..0.170*H, x: tcx-3.6*th .. tcx+0.1*th]
        scanHorizontalOpponentMelds(bmp, (tcx - th * 3.6f).toInt().coerceAtLeast(gx1), (H * 0.095f).toInt(), (tcx + th * 0.1f).toInt().coerceAtMost(gx2), (H * 0.175f).toInt(), th, wildTile, counts)

        return TableScanResult(counts, counts.sum(), myMelds.toIntArray())
    }

    private fun scanHorizontalOpponentMelds(
        bmp: Bitmap,
        rx1: Int,
        ry1: Int,
        rx2: Int,
        ry2: Int,
        th: Float,
        wildTile: Int,
        counts: IntArray
    ) {
        val rw = rx2 - rx1
        val rh = ry2 - ry1
        if (rw < th * 0.8f || rh < th * 0.25f) return
        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, rx1, ry1, rw, rh)
        val hsv = IntArray(3)
        val colW = BooleanArray(rw / 2)
        for (xi in colW.indices) {
            var wc = 0
            var yy = 0
            while (yy < rh) {
                rgbToHsv(px[yy * rw + xi * 2], hsv)
                if (hsv[2] > 178 && hsv[1] < 40) wc++
                yy += 2
            }
            colW[xi] = wc > rh / 8
        }
        var ms = -1; var mgap = 0
        val blocks = mutableListOf<Pair<Int, Int>>()
        for (xi in colW.indices) {
            if (colW[xi]) { if (ms == -1) ms = xi; mgap = 0 }
            else if (ms != -1) {
                mgap++
                if (mgap > 7) {
                    if ((xi - mgap - ms) * 2 >= th * 0.65f) blocks.add(ms * 2 to (xi - mgap) * 2)
                    ms = -1; mgap = 0
                }
            }
        }
        if (ms != -1 && (colW.size - ms) * 2 >= th * 0.65f) blocks.add(ms * 2 to (rw - 1))

        for ((b1, b2) in blocks) {
            val bw = b2 - b1
            // Find vertical white span inside this block (Kong has a 4th tile stacked on top -> taller!)
            var minY = rh; var maxY = -1
            var yy = 0
            while (yy < rh) {
                var wc = 0
                var xx = b1
                while (xx < b2) {
                    rgbToHsv(px[yy * rw + xx], hsv)
                    if (hsv[2] > 178 && hsv[1] < 40) wc++
                    xx += 3
                }
                if (wc > bw / 14) {
                    if (yy < minY) minY = yy
                    if (yy > maxY) maxY = yy
                }
                yy += 2
            }
            if (maxY - minY < th * 0.20f) continue
            val isKong = (maxY - minY) > th * 0.40f
            val tileW = bw / 3
            val tileY1 = max(minY, maxY - (th * 0.34f).toInt())
            var bestIdx = -1; var bestS = -1f
            // Sample left and right tiles (skip middle tile with golden Pong arrow!)
            for (ti in intArrayOf(0, 2)) {
                val norm = cropRiverFace(bmp, rx1 + b1 + ti * tileW, ry1 + tileY1, tileW, maxY - tileY1, 0f) ?: continue
                val (idx, s) = recognizeRiverBitmapWithScore(norm, wildTile)
                norm.recycle()
                if (idx >= 0 && s > bestS) { bestS = s; bestIdx = idx }
            }
            if (bestIdx in 0 until Tile.COUNT && bestS >= 0.52f) {
                counts[bestIdx] = min(4, counts[bestIdx] + if (isKong) 4 else 3)
            }
        }
    }

    private fun cropRiverFace(bmp: Bitmap, x: Int, y: Int, w: Int, h: Int, rotDeg: Float): Bitmap? {
        val isHoriz = abs(rotDeg) == 90f
        val tx1 = (x + w * (if (isHoriz) 0.06f else 0.04f)).toInt().coerceIn(0, bmp.width - 4)
        val ty1 = (y + h * 0.03f).toInt().coerceIn(0, bmp.height - 4)
        val tw = (w * (if (isHoriz) 0.88f else 0.92f)).toInt().coerceIn(4, bmp.width - tx1)
        val th = (h * (if (isHoriz) 0.85f else 0.83f)).toInt().coerceIn(4, bmp.height - ty1)
        val sub = Bitmap.createBitmap(bmp, tx1, ty1, tw, th)

        val px = IntArray(tw * th)
        sub.getPixels(px, 0, tw, 0, 0, tw, th)
        val hsv = IntArray(3)
        var wc = 0
        for (i in px.indices step 2) {
            rgbToHsv(px[i], hsv)
            if (hsv[2] > 170 && hsv[1] < 48) wc++
        }
        if (wc.toFloat() / max(1, px.size / 2) < 0.24f) {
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
            val s = shiftedRgbNcc(pixels, e.rgb64x88, 6, 82, 4, 60, maxShift = 4)
            if (s > bestS) { bestS = s; bestIdx = e.idx }
        }
        if (bestIdx >= 0 && bestS >= 0.48f) return bestIdx to bestS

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
     * Accurately detect OWN on-screen action buttons ([胡] [杠] [碰] [过]):
     * 1. Requires the teal/cyan "过" button on the right -> 100% eliminates opponent Pong/Kong bursts,
     *    banners, and center turn indicators!
     * 2. Segments each golden/red action button on the exact same row to the left of "过" with Rects.
     * 3. Locates the orange discard pointer strictly ABOVE the action buttons (never polluted by gold buttons!)
     *    and matches the exact river tile beneath it with side-calibrated orientation.
     */
    fun detectActionPrompt(
        bmp: Bitmap,
        meta: FrameMeta,
        handCounts: IntArray,
        candidateIndices: List<Int>,
        wildTile: Int,
        isOwnTurn: Boolean = false
    ): ActionPromptResult {
        if (meta.status != "ok" || meta.th <= 0) return ActionPromptResult(false)
        val W = bmp.width
        val H = bmp.height
        val gw = meta.gameX2 - meta.gameX1
        val hsv = IntArray(3)

        // 1. Detect cyan/teal "过" button strictly in [x: gx1+0.70*gw .. gx1+0.92*gw, y: 0.54*H .. ty1-8]
        val cx1 = (meta.gameX1 + (gw * 0.70f).toInt()).coerceIn(0, W - 20)
        val cx2 = (meta.gameX1 + (gw * 0.92f).toInt()).coerceIn(cx1 + 20, W)
        val cy1 = (H * 0.54f).toInt().coerceIn(0, H - 20)
        val cy2 = min((H * 0.76f).toInt(), meta.ty1 - 8).coerceIn(cy1 + 20, H)
        val cw = cx2 - cx1
        val ch = cy2 - cy1
        val cpx = IntArray(cw * ch)
        bmp.getPixels(cpx, 0, cw, cx1, cy1, cw, ch)

        var cMinX = cw; var cMaxX = -1; var cMinY = ch; var cMaxY = -1
        var cyanCnt = 0
        var y = 0
        while (y < ch) {
            val row = y * cw
            var x = 0
            while (x < cw) {
                rgbToHsv(cpx[row + x], hsv)
                if (hsv[0] in 84..104 && hsv[1] >= 115 && hsv[2] >= 140) {
                    if (x < cMinX) cMinX = x
                    if (x > cMaxX) cMaxX = x
                    if (y < cMinY) cMinY = y
                    if (y > cMaxY) cMaxY = y
                    cyanCnt++
                }
                x += 3
            }
            y += 3
        }
        val minCyan = max(180, ((meta.th * 0.35f) * (meta.th * 0.35f) / 16f).toInt())
        if (cyanCnt < minCyan || cMaxX - cMinX < meta.th * 0.35f || cMaxY - cMinY < meta.th * 0.35f) {
            return ActionPromptResult(false)
        }
        val passRect = Rect(cx1 + cMinX, cy1 + cMinY, cx1 + cMaxX, cy1 + cMaxY)

        // 2. Segment circular golden (碰/杠) or red-orange (胡) buttons strictly to the LEFT of "过" on the SAME row!
        val ay1 = max(0, passRect.top - (passRect.height() * 0.30f).toInt())
        val ay2 = min(H, passRect.bottom + (passRect.height() * 0.30f).toInt())
        val ax1 = (meta.gameX1 + (gw * 0.18f).toInt()).coerceIn(0, passRect.left - 10)
        val ax2 = max(ax1 + 20, passRect.left - (passRect.width() * 0.10f).toInt())
        val aw = ax2 - ax1
        val ah = ay2 - ay1
        val apx = IntArray(aw * ah)
        bmp.getPixels(apx, 0, aw, ax1, ay1, aw, ah)

        val colGold = IntArray(aw / 3)
        val colRed = IntArray(aw / 3)
        for (xi in colGold.indices) {
            val px = xi * 3
            var gc = 0
            var rc = 0
            var yy = 0
            while (yy < ah) {
                rgbToHsv(apx[yy * aw + px], hsv)
                if (hsv[0] in 11..34 && hsv[1] >= 115 && hsv[2] >= 175) gc++
                else if ((hsv[0] <= 10 || hsv[0] >= 166) && hsv[1] >= 135 && hsv[2] >= 160) rc++
                yy += 3
            }
            colGold[xi] = gc
            colRed[xi] = rc
        }

        // Group contiguous button columns (gap > 10% of pass button width splits adjacent circular buttons)
        val gapThresh = max(6, (passRect.width() * 0.10f / 3f).toInt())
        val colThresh = max(4, (passRect.height() * 0.16f / 3f).toInt())
        data class RawBtn(val rect: Rect, val goldPx: Int, val redPx: Int)
        val rawBtns = mutableListOf<RawBtn>()
        var bs = -1
        var bgap = 0
        var sumG = 0
        var sumR = 0
        for (xi in colGold.indices) {
            val active = (colGold[xi] + colRed[xi]) >= colThresh
            if (active) {
                if (bs == -1) { bs = xi; sumG = 0; sumR = 0 }
                sumG += colGold[xi]
                sumR += colRed[xi]
                bgap = 0
            } else if (bs != -1) {
                bgap++
                if (bgap > gapThresh) {
                    val bx1 = ax1 + bs * 3
                    val bx2 = ax1 + (xi - bgap) * 3
                    if (bx2 - bx1 >= passRect.width() * 0.45f) {
                        rawBtns.add(RawBtn(Rect(bx1, passRect.top, bx2, passRect.bottom), sumG, sumR))
                    }
                    bs = -1; bgap = 0
                }
            }
        }
        if (bs != -1) {
            val bx1 = ax1 + bs * 3
            val bx2 = ax1 + colGold.size * 3
            if (bx2 - bx1 >= passRect.width() * 0.45f) {
                rawBtns.add(RawBtn(Rect(bx1, passRect.top, bx2, passRect.bottom), sumG, sumR))
            }
        }
        if (rawBtns.isEmpty()) return ActionPromptResult(false)

        // 3. Identify target tile from the orange discard pointer strictly ABOVE the action buttons (if wait turn)
        var targetIdx = -1
        var targetScore = 0f
        val cands = candidateIndices.distinct().filter { it != wildTile }
        if (!isOwnTurn && cands.isNotEmpty()) {
            val (tIdx, tScore) = matchOrangePointerTile(bmp, meta, passRect.top, cands)
            targetIdx = tIdx
            targetScore = tScore
            if (targetIdx < 0 && cands.size == 1 && rawBtns.size == 1) {
                // Only one possible pair/wait and one action button
                targetIdx = cands[0]
                targetScore = 0.75f
            }
        }

        // 4. Classify each button cleanly (Tencent Happy Mahjong left-to-right order: [胡] [杠] [碰] [过])
        val detected = mutableListOf<DetectedActionButton>()
        var hasHu = false
        var hasKong = false
        var hasPong = false

        val nonHuBtns = mutableListOf<RawBtn>()
        for (rb in rawBtns) {
            val total = max(1, rb.goldPx + rb.redPx)
            val redRatio = rb.redPx.toFloat() / total
            if (redRatio > 0.25f) {
                hasHu = true
                detected.add(DetectedActionButton(ActionButtonType.HU, rb.rect))
            } else {
                nonHuBtns.add(rb)
            }
        }

        when {
            nonHuBtns.size >= 2 -> {
                // Left = 杠, Right = 碰 (if 3 non-red buttons, leftmost is 胡!)
                if (nonHuBtns.size >= 3 && !hasHu) {
                    hasHu = true
                    detected.add(DetectedActionButton(ActionButtonType.HU, nonHuBtns[0].rect))
                    hasKong = true
                    detected.add(DetectedActionButton(ActionButtonType.KONG, nonHuBtns[1].rect))
                    hasPong = true
                    detected.add(DetectedActionButton(ActionButtonType.PONG, nonHuBtns[2].rect))
                } else {
                    hasKong = true
                    detected.add(DetectedActionButton(ActionButtonType.KONG, nonHuBtns[0].rect))
                    hasPong = true
                    detected.add(DetectedActionButton(ActionButtonType.PONG, nonHuBtns[1].rect))
                }
            }
            nonHuBtns.size == 1 -> {
                val r = nonHuBtns[0].rect
                if (isOwnTurn) {
                    // Own turn with 1 golden button + 过 is 暗杠/补杠 (or 胡 if winning hand; handled by caller)
                    hasKong = true
                    detected.add(DetectedActionButton(ActionButtonType.KONG, r))
                } else {
                    // Wait turn with ONLY 1 golden button + 过:
                    // If we hold 3 copies of targetIdx, Tencent shows BOTH 杠 & 碰 (2 buttons),
                    // so 1 golden button is NEVER 明杠 — it is 碰 (or 吃胡 if targetIdx isn't a pair in hand)!
                    val cnt = if (targetIdx in handCounts.indices) handCounts[targetIdx] else -1
                    if (cnt >= 2 || cnt < 0) {
                        hasPong = true
                        detected.add(DetectedActionButton(ActionButtonType.PONG, r))
                    } else {
                        hasHu = true
                        detected.add(DetectedActionButton(ActionButtonType.HU, r))
                    }
                }
            }
        }
        detected.add(DetectedActionButton(ActionButtonType.PASS, passRect))

        return ActionPromptResult(
            active = true,
            buttonCount = rawBtns.size,
            hasPass = true,
            hasPong = hasPong,
            hasKong = hasKong,
            hasHu = hasHu,
            buttons = detected,
            targetIdx = targetIdx,
            score = targetScore
        )
    }

    /**
     * Find the compact teardrop orange discard pointer STRICTLY inside the river region
     * (above action buttons & away from side avatars!) and match the exact tile beneath it.
     */
    private fun matchOrangePointerTile(
        bmp: Bitmap,
        meta: FrameMeta,
        passTopY: Int,
        cands: List<Int>
    ): Pair<Int, Float> {
        val W = bmp.width
        val H = bmp.height
        val gw = meta.gameX2 - meta.gameX1
        val mx1 = (meta.gameX1 + (gw * 0.24f).toInt()).coerceIn(0, W - 40)
        val mx2 = (meta.gameX1 + (gw * 0.76f).toInt()).coerceIn(mx1 + 40, W)
        val my1 = (H * 0.18f).toInt().coerceIn(0, H - 40)
        val my2 = min((H * 0.58f).toInt(), passTopY - 24).coerceIn(my1 + 20, H)
        val mw = mx2 - mx1
        val mh = my2 - my1
        if (mw < 40 || mh < 40) return -1 to 0f

        val mpx = IntArray(mw * mh)
        bmp.getPixels(mpx, 0, mw, mx1, my1, mw, mh)
        val hsv = IntArray(3)

        // Downsample 2x2 grid for fast connected-component isolation of the single orange teardrop
        val sw = mw / 2
        val sh = mh / 2
        val mask = BooleanArray(sw * sh)
        for (sy in 0 until sh) {
            val srcRow = (sy * 2) * mw
            val dstRow = sy * sw
            for (sx in 0 until sw) {
                rgbToHsv(mpx[srcRow + sx * 2], hsv)
                mask[dstRow + sx] = hsv[0] in 8..22 && hsv[1] >= 195 && hsv[2] >= 215
            }
        }

        // BFS to find the best teardrop component (rejects tiny noise & huge banners)
        val visited = BooleanArray(sw * sh)
        val queue = IntArray(sw * sh)
        var bestArea = 0
        var bestCx = -1
        var bestBotY = -1
        val minArea = max(45, ((meta.th * 0.08f) * (meta.th * 0.08f)).toInt())
        val maxArea = max(4000, ((meta.th * 0.45f) * (meta.th * 0.45f)).toInt())

        for (i in mask.indices) {
            if (!mask[i] || visited[i]) continue
            var head = 0
            var tail = 0
            queue[tail++] = i
            visited[i] = true
            var area = 0
            var sumX = 0L
            var minX = sw; var maxX = 0; var minY = sh; var maxY = 0
            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / sw
                val cx = cur % sw
                area++
                sumX += cx
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                if (cx > 0 && mask[cur - 1] && !visited[cur - 1]) { visited[cur - 1] = true; queue[tail++] = cur - 1 }
                if (cx + 1 < sw && mask[cur + 1] && !visited[cur + 1]) { visited[cur + 1] = true; queue[tail++] = cur + 1 }
                if (cy > 0 && mask[cur - sw] && !visited[cur - sw]) { visited[cur - sw] = true; queue[tail++] = cur - sw }
                if (cy + 1 < sh && mask[cur + sw] && !visited[cur + sw]) { visited[cur + sw] = true; queue[tail++] = cur + sw }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val ar = bw.toFloat() / max(1, bh)
            if (area in minArea..maxArea && ar in 0.35f..1.65f && area > bestArea) {
                bestArea = area
                bestCx = mx1 + ((sumX / area).toInt()) * 2
                bestBotY = my1 + maxY * 2
            }
        }
        if (bestCx < 0) return -1 to 0f

        val th = meta.th.toFloat()
        val relX = (bestCx - meta.gameX1).toFloat() / max(1, gw)
        val tw: Int
        val tileH: Int
        val rotDeg: Float
        val dyPx: Int
        when {
            relX < 0.40f -> {
                tw = (th * 0.48f).toInt()
                tileH = (th * 0.30f).toInt()
                rotDeg = -90f
                dyPx = (th * 0.035f).toInt()
            }
            relX > 0.60f -> {
                tw = (th * 0.48f).toInt()
                tileH = (th * 0.30f).toInt()
                rotDeg = 90f
                dyPx = (th * 0.035f).toInt()
            }
            else -> {
                tw = (th * 0.37f).toInt()
                tileH = (th * 0.42f).toInt()
                rotDeg = 180f
                dyPx = (th * 0.012f).toInt()
            }
        }

        val patchX = (bestCx - tw / 2).coerceIn(0, W - 24)
        val patchY = (bestBotY + dyPx).coerceIn(0, H - 24)
        val patchW = tw.coerceIn(24, W - patchX)
        val patchH = tileH.coerceIn(24, H - patchY)

        val sub = Bitmap.createBitmap(bmp, patchX, patchY, patchW, patchH)
        val oriented = if (rotDeg != 0f) {
            val m = Matrix().apply { postRotate(rotDeg) }
            val r = Bitmap.createBitmap(sub, 0, 0, sub.width, sub.height, m, true)
            sub.recycle()
            r
        } else sub
        val norm = Bitmap.createScaledBitmap(oriented, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H, true)
        if (norm !== oriented) oriented.recycle()

        val pPixels = IntArray(TileTemplateStore.TMPL_W * TileTemplateStore.TMPL_H)
        norm.getPixels(pPixels, 0, TileTemplateStore.TMPL_W, 0, 0, TileTemplateStore.TMPL_W, TileTemplateStore.TMPL_H)
        norm.recycle()

        var bestIdx = -1
        var bestS = -1f
        for (ci in cands) {
            val tmpl = store.entries[ci] ?: continue
            val s = shiftedRgbNcc(pPixels, tmpl.rgb64x88, 6, 82, 4, 60, maxShift = 5)
            if (s > bestS) {
                bestS = s
                bestIdx = ci
            }
        }
        return if (bestS >= 0.30f) (bestIdx to bestS) else (-1 to bestS)
    }

    /**
     * Detect the golden "下一局" button on the bottom-right of the round-end settlement screen.
     */
    fun detectNextRoundButton(bmp: Bitmap): Rect? {
        val W = bmp.width
        val H = bmp.height
        val rx1 = (W * 0.78f).toInt().coerceIn(0, W - 20)
        val rx2 = (W * 0.99f).toInt().coerceIn(rx1 + 20, W)
        val ry1 = (H * 0.74f).toInt().coerceIn(0, H - 20)
        val ry2 = (H * 0.90f).toInt().coerceIn(ry1 + 20, H)
        val rw = rx2 - rx1
        val rh = ry2 - ry1
        val px = IntArray(rw * rh)
        bmp.getPixels(px, 0, rw, rx1, ry1, rw, rh)
        val hsv = IntArray(3)

        var minX = rw; var maxX = -1; var minY = rh; var maxY = -1
        var goldCnt = 0
        var y = 0
        while (y < rh) {
            val row = y * rw
            var x = 0
            while (x < rw) {
                rgbToHsv(px[row + x], hsv)
                if (hsv[0] in 16..34 && hsv[1] >= 100 && hsv[2] >= 190) {
                    if (x < minX) minX = x
                    if (x > maxX) maxX = x
                    if (y < minY) minY = y
                    if (y > maxY) maxY = y
                    goldCnt++
                }
                x += 3
            }
            y += 3
        }
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        if (bw < W * 0.10f || bh < H * 0.045f) return null
        val boxSamples = max(1, (bw / 3) * (bh / 3))
        if (goldCnt.toFloat() / boxSamples < 0.42f) return null
        return Rect(rx1 + minX, ry1 + minY, rx1 + maxX, ry1 + maxY)
    }
}
