package com.mahjongadvisor.app.vision

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.mahjongadvisor.app.engine.Tile
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class TemplateEntry(
    val idx: Int,
    val code: String,
    val rgb64x88: IntArray,      // 64*88 ARGB pixels
    val fastVec: FloatArray,     // 16*22*3 L2-normalized vector
    val tightInk: FloatArray?    // 48*56 normalized grayscale ink patch (or null)
)

/**
 * Multi-skin tile template bank.
 * Loads built-in templates from assets/templates/tencent/ (32/34 tiles out-of-the-box)
 * and overlays user-calibrated templates saved under filesDir/templates/<profile>/.
 */
class TileTemplateStore(private val context: Context) {

    companion object {
        const val TMPL_W = 64
        const val TMPL_H = 88
        const val FAST_W = 16
        const val FAST_H = 22
        const val INK_W = 48
        const val INK_H = 56
        const val DEFAULT_PROFILE = "tencent"
    }

    @Volatile
    var activeProfile: String = DEFAULT_PROFILE
        private set

    @Volatile
    var entries: Map<Int, TemplateEntry> = emptyMap()
        private set

    @Volatile
    var entryList: List<TemplateEntry> = emptyList()
        private set

    init {
        reload(DEFAULT_PROFILE)
    }

    fun listProfiles(): List<String> {
        val base = File(context.filesDir, "templates")
        val custom = base.listFiles()?.filter { it.isDirectory }?.map { it.name } ?: emptyList()
        return (listOf(DEFAULT_PROFILE) + custom).distinct()
    }

    fun reload(profile: String = activeProfile) {
        activeProfile = profile
        val loaded = LinkedHashMap<Int, TemplateEntry>()

        // 1. Load bundled default templates when using default profile
        if (profile == DEFAULT_PROFILE) {
            val assetList = runCatching { context.assets.list("templates/tencent") }.getOrNull() ?: emptyArray()
            for (name in assetList) {
                if (!name.endsWith(".png")) continue
                val code = name.removeSuffix(".png")
                val idx = Tile.CODE_TO_IDX[code] ?: continue
                runCatching {
                    context.assets.open("templates/tencent/$name").use { ins ->
                        BitmapFactory.decodeStream(ins)?.let { bmp ->
                            loaded[idx] = buildEntry(idx, code, bmp)
                            bmp.recycle()
                        }
                    }
                }
            }
        }

        // 2. Overlay user-saved templates for this profile
        val dir = profileDir(profile)
        dir.listFiles()?.forEach { f ->
            if (!f.name.endsWith(".png")) return@forEach
            val code = f.name.removeSuffix(".png")
            val idx = Tile.CODE_TO_IDX[code] ?: return@forEach
            runCatching {
                BitmapFactory.decodeFile(f.absolutePath)?.let { bmp ->
                    loaded[idx] = buildEntry(idx, code, bmp)
                    bmp.recycle()
                }
            }
        }

        entries = loaded
        entryList = loaded.values.toList()
    }

    fun saveTemplate(tileIdx: Int, crop64x88: Bitmap): Boolean {
        if (tileIdx !in 0 until Tile.COUNT) return false
        val code = Tile.CODES[tileIdx]
        val scaled = if (crop64x88.width == TMPL_W && crop64x88.height == TMPL_H) {
            crop64x88
        } else {
            Bitmap.createScaledBitmap(crop64x88, TMPL_W, TMPL_H, true)
        }
        val dir = profileDir(activeProfile)
        dir.mkdirs()
        val outFile = File(dir, "$code.png")
        val ok = runCatching {
            FileOutputStream(outFile).use { fos ->
                scaled.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            true
        }.getOrDefault(false)
        if (scaled !== crop64x88) scaled.recycle()
        if (ok) reload(activeProfile)
        return ok
    }

    fun clearUserTemplates(profile: String = activeProfile) {
        profileDir(profile).listFiles()?.forEach { it.delete() }
        reload(profile)
    }

    private fun profileDir(profile: String): File = File(File(context.filesDir, "templates"), profile)

    private fun buildEntry(idx: Int, code: String, bmp: Bitmap): TemplateEntry {
        val norm = if (bmp.width == TMPL_W && bmp.height == TMPL_H) {
            bmp
        } else {
            Bitmap.createScaledBitmap(bmp, TMPL_W, TMPL_H, true)
        }
        val pixels = IntArray(TMPL_W * TMPL_H)
        norm.getPixels(pixels, 0, TMPL_W, 0, 0, TMPL_W, TMPL_H)
        if (norm !== bmp) norm.recycle()

        val fast = computeFastVec(pixels, TMPL_W, TMPL_H)
        val ink = computeTightInk(pixels, TMPL_W, TMPL_H)
        return TemplateEntry(idx, code, pixels, fast, ink)
    }
}

fun computeFastVec(pixels: IntArray, w: Int, h: Int): FloatArray {
    val fw = TileTemplateStore.FAST_W
    val fh = TileTemplateStore.FAST_H
    val vec = FloatArray(fw * fh * 3)
    var sum = 0.0
    var k = 0
    for (y in 0 until fh) {
        val sy = (y * h) / fh
        val row = sy * w
        for (x in 0 until fw) {
            val sx = (x * w) / fw
            val c = pixels[row + sx]
            val r = ((c shr 16) and 0xFF).toFloat()
            val g = ((c shr 8) and 0xFF).toFloat()
            val b = (c and 0xFF).toFloat()
            vec[k++] = r
            vec[k++] = g
            vec[k++] = b
            sum += r + g + b
        }
    }
    val mean = (sum / vec.size).toFloat()
    var sq = 0.0
    for (i in vec.indices) {
        val v = vec[i] - mean
        vec[i] = v
        sq += v * v
    }
    val inv = 1f / (sqrt(sq).toFloat() + 1e-6f)
    for (i in vec.indices) vec[i] *= inv
    return vec
}

/**
 * Padding- & scale-invariant tight-ink grayscale patch (48x56, zero-mean unit-norm).
 * Ignores outer 3D bevels so river templates match hand tiles at 0.85+ NCC.
 */
fun computeTightInk(pixels: IntArray, w: Int, h: Int): FloatArray? {
    var minX = w
    var maxX = -1
    var minY = h
    var maxY = -1
    var count = 0
    for (y in 4 until h - 4) {
        val row = y * w
        for (x in 4 until w - 4) {
            val c = pixels[row + x]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val maxC = max(r, max(g, b))
            val minC = min(r, min(g, b))
            val sat = if (maxC == 0) 0 else ((maxC - minC) * 255) / maxC
            if (maxC < 130 || (sat > 75 && maxC < 210)) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
                count++
            }
        }
    }
    if (count < 15 || maxX <= minX + 2 || maxY <= minY + 2) return null

    val iw = TileTemplateStore.INK_W
    val ih = TileTemplateStore.INK_H
    val out = FloatArray(iw * ih)
    val bw = maxX - minX + 1
    val bh = maxY - minY + 1
    var sum = 0.0
    var k = 0
    for (y in 0 until ih) {
        val sy = minY + (y * bh) / ih
        val row = sy * w
        for (x in 0 until iw) {
            val sx = minX + (x * bw) / iw
            val c = pixels[row + sx]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val gray = 0.299f * r + 0.587f * g + 0.114f * b
            out[k++] = gray
            sum += gray
        }
    }
    val mean = (sum / out.size).toFloat()
    var sq = 0.0
    for (i in out.indices) {
        val v = out[i] - mean
        out[i] = v
        sq += v * v
    }
    val inv = 1f / (sqrt(sq).toFloat() + 1e-6f)
    for (i in out.indices) out[i] *= inv
    return out
}
