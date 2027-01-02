package com.mahjongadvisor.app.engine

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DiscardCandidate(
    val idx: Int,
    val code: String,
    val name: String,
    val speakName: String,
    val shanten: Int,
    val ukeire: Int,
    val waits: List<String>,
    val waitSpeak: List<String>,
    val hasFan: Boolean,
    val fanTypes: List<String>,
    val maxFan: Int,
    val deadTile: Boolean,
    val evScore: Double
)

data class AnKongInfo(
    val idx: Int,
    val code: String,
    val name: String,
    val speakName: String,
    val shantenAfter: Int,
    val isAddKong: Boolean = false
)

data class AdviceResult(
    val ok: Boolean,
    val mode: String, // "win", "discard", "wait", "invalid"
    val count: Int,
    val meldsCount: Int = 0,
    val jokers: Int = 0,
    val action: String = "",
    val bestCode: String = "",
    val subtitle: String = "",
    val shanten: Int = 99,
    val ukeire: Int = 0,
    val waits: List<String> = emptyList(),
    val hasFan: Boolean = false,
    val fanTypes: List<String> = emptyList(),
    val fanText: String = "",
    val speak: String = "",
    val ankong: AnKongInfo? = null,
    val candidates: List<DiscardCandidate> = emptyList(),
    val precomputedHit: Boolean = false,
    val drawnName: String = "",
    val activeVoidSuit: Int = -1
)

data class PongKongPlan(
    val type: String, // "pong" or "kong"
    val idx: Int,
    val code: String,
    val name: String,
    val speakName: String,
    val recommend: Boolean,
    val verdict: String, // "碰", "杠", "过"
    val discardCode: String = "",
    val discardName: String = "",
    val shantenBefore: Int,
    val shantenAfter: Int,
    val ukeireAfter: Int,
    val waits: List<String> = emptyList(),
    val hasFan: Boolean = false,
    val fanTypes: List<String> = emptyList(),
    val reason: String,
    val action: String,
    val speak: String
)

data class PreTurnRule(
    val kind: String, // "win", "discard", "tsumogiri"
    val label: String,
    val triggers: String,
    val weight: Int,
    val pct: Int = 0,
    val discardCode: String = ""
)

data class PreTurnGuide(
    val action: String,
    val bestPreCode: String,
    val speak: String,
    val rules: List<PreTurnRule>,
    val tsumogiriPct: Int
)

data class PrecomputedPlan(
    val handSig: List<Int>,
    val counts: IntArray,
    val jokers: Int,
    val meldsCount: Int,
    val draws: Map<Int, AdviceResult>,
    val pongs: Map<Int, PongKongPlan>,
    val kongs: Map<Int, PongKongPlan>,
    val guide: PreTurnGuide?
)

/**
 * Pure-Kotlin Universal Chinese Mahjong Decision Engine.
 * Supports configurable wild cards, table-discard dead-tile deduction,
 * 13-Orphans, Luxury 7-Pairs, Big-Fan EV ranking, Sichuan Void Suit,
 * Pong/Kong recommendations, and 0ms background precomputation.
 */
class MahjongEngine(val config: RuleConfig = RuleConfig()) {

    companion object {
        val FAN_WEIGHTS = mapOf(
            "十三幺" to 13,
            "大四喜" to 13,
            "九莲宝灯" to 13,
            "字一色" to 10,
            "清幺九" to 10,
            "大三元" to 10,
            "小四喜" to 10,
            "三豪华七对" to 13,
            "双豪华七对" to 11,
            "豪华七对" to 8,
            "小三元" to 6,
            "混幺九" to 6,
            "清一色" to 6,
            "暗手清一色" to 5,
            "七对" to 4,
            "混一色" to 3,
            "暗手混一色" to 2,
            "碰碰胡" to 3
        )
    }

    private val winStdCache = ConcurrentHashMap<Long, Boolean>(16384)
    private val winPphCache = ConcurrentHashMap<Long, Boolean>(8192)
    private val maxUseCache = ConcurrentHashMap<Long, Int>(32768)

    private fun packKey(counts: IntArray, jokers: Int, m: Int, p: Int): Long {
        // Collision-resistant FNV-1a 64-bit hash over non-zero slots + state params
        var h = -3750763034362895579L
        for (i in 0 until Tile.COUNT) {
            val v = counts[i]
            if (v != 0) {
                h = (h xor ((i shl 3) or v).toLong()) * 1099511628211L
            }
        }
        h = (h xor ((jokers shl 8) or (m shl 4) or p).toLong()) * 1099511628211L
        return h
    }

    fun clearCachesIfHuge() {
        if (maxUseCache.size > 120_000) maxUseCache.clear()
        if (winStdCache.size > 80_000) winStdCache.clear()
        if (winPphCache.size > 40_000) winPphCache.clear()
    }

    fun splitCountsAndJokers(tiles: List<Int>): Pair<IntArray, Int> {
        val counts = IntArray(Tile.COUNT)
        var jokers = 0
        val wild = config.wildTile
        for (t in tiles) {
            if (t !in 0 until Tile.COUNT) continue
            if (t == wild) jokers++ else counts[t]++
        }
        return counts to jokers
    }

    private fun winStd(counts: IntArray, jokers: Int, meldsNeeded: Int, pairNeeded: Int): Boolean {
        if (meldsNeeded == 0 && pairNeeded == 0) {
            for (c in counts) if (c != 0) return false
            return jokers == 0
        }
        var first = -1
        for (k in 0 until Tile.COUNT) {
            if (counts[k] > 0) {
                first = k
                break
            }
        }
        if (first == -1) {
            return jokers == meldsNeeded * 3 + pairNeeded * 2
        }
        val key = packKey(counts, jokers, meldsNeeded, pairNeeded)
        winStdCache[key]?.let { return it }

        var ok = false
        if (pairNeeded > 0) {
            if (counts[first] >= 2) {
                counts[first] -= 2
                ok = winStd(counts, jokers, meldsNeeded, 0)
                counts[first] += 2
                if (ok) { winStdCache[key] = true; return true }
            }
            if (counts[first] >= 1 && jokers >= 1) {
                counts[first] -= 1
                ok = winStd(counts, jokers - 1, meldsNeeded, 0)
                counts[first] += 1
                if (ok) { winStdCache[key] = true; return true }
            }
        }
        if (meldsNeeded > 0) {
            val maxUseHere = min(counts[first], 3)
            for (use in 1..maxUseHere) {
                val jneed = 3 - use
                if (jneed <= jokers) {
                    counts[first] -= use
                    ok = winStd(counts, jokers - jneed, meldsNeeded - 1, pairNeeded)
                    counts[first] += use
                    if (ok) { winStdCache[key] = true; return true }
                }
            }
            if (first < 27) {
                val suit = first / 9
                for (start in first - 2..first) {
                    if (start < 0 || start / 9 != suit || start % 9 > 6) continue
                    val u0 = if (counts[start] > 0) 1 else 0
                    val u1 = if (counts[start + 1] > 0) 1 else 0
                    val u2 = if (counts[start + 2] > 0) 1 else 0
                    val juse = 3 - (u0 + u1 + u2)
                    if (juse <= jokers) {
                        counts[start] -= u0
                        counts[start + 1] -= u1
                        counts[start + 2] -= u2
                        ok = winStd(counts, jokers - juse, meldsNeeded - 1, pairNeeded)
                        counts[start] += u0
                        counts[start + 1] += u1
                        counts[start + 2] += u2
                        if (ok) { winStdCache[key] = true; return true }
                    }
                }
            }
        }
        winStdCache[key] = false
        return false
    }

    private fun winPph(counts: IntArray, jokers: Int, meldsNeeded: Int, pairNeeded: Int): Boolean {
        if (meldsNeeded == 0 && pairNeeded == 0) {
            for (c in counts) if (c != 0) return false
            return jokers == 0
        }
        var first = -1
        for (k in 0 until Tile.COUNT) {
            if (counts[k] > 0) { first = k; break }
        }
        if (first == -1) return jokers == meldsNeeded * 3 + pairNeeded * 2
        val key = packKey(counts, jokers, meldsNeeded, pairNeeded)
        winPphCache[key]?.let { return it }

        if (pairNeeded > 0) {
            if (counts[first] >= 2) {
                counts[first] -= 2
                val ok = winPph(counts, jokers, meldsNeeded, 0)
                counts[first] += 2
                if (ok) { winPphCache[key] = true; return true }
            }
            if (counts[first] >= 1 && jokers >= 1) {
                counts[first] -= 1
                val ok = winPph(counts, jokers - 1, meldsNeeded, 0)
                counts[first] += 1
                if (ok) { winPphCache[key] = true; return true }
            }
        }
        if (meldsNeeded > 0) {
            val maxUseHere = min(counts[first], 3)
            for (use in 1..maxUseHere) {
                val jneed = 3 - use
                if (jneed <= jokers) {
                    counts[first] -= use
                    val ok = winPph(counts, jokers - jneed, meldsNeeded - 1, pairNeeded)
                    counts[first] += use
                    if (ok) { winPphCache[key] = true; return true }
                }
            }
        }
        winPphCache[key] = false
        return false
    }

    fun winSevenPairs(counts: IntArray, jokers: Int, M: Int): Boolean {
        if (!config.enableSevenPairs || M != 0) return false
        var total = jokers
        var odd = 0
        for (c in counts) {
            total += c
            if (c % 2 != 0) odd++
        }
        return total == 14 && jokers >= odd && (jokers - odd) % 2 == 0
    }

    fun sevenPairsQuads(counts: IntArray, jokers: Int, M: Int): Int {
        if (!winSevenPairs(counts, jokers, M)) return 0
        var odd = 0
        var quads = 0
        var pairSlots = 0
        for (c in counts) {
            if (c % 2 != 0) odd++
            if (c >= 3) quads++
            if (c == 1 || c == 2) pairSlots++
        }
        var remJ = jokers - odd
        val upgrades = min(pairSlots, remJ / 2)
        quads += upgrades
        remJ -= upgrades * 2
        quads += remJ / 4
        return quads
    }

    fun shantenSevenPairs(counts: IntArray, jokers: Int, M: Int): Int {
        if (!config.enableSevenPairs || M != 0) return 99
        var pairs = 0
        var singles = 0
        for (c in counts) {
            pairs += c / 2
            singles += c % 2
        }
        val useOnSingles = min(jokers, singles)
        pairs += useOnSingles
        pairs += (jokers - useOnSingles) / 2
        return max(0, 6 - pairs)
    }

    fun win13Yao(counts: IntArray, jokers: Int, M: Int): Boolean {
        if (!config.enableThirteenOrphans || M != 0) return false
        var total = jokers
        for (i in 0 until Tile.COUNT) {
            total += counts[i]
            if (counts[i] > 0 && i !in Tile.YAO13_SET) return false
        }
        if (total != 14) return false
        var extras = 0
        for (i in Tile.YAO13_ALL) {
            if (i == config.wildTile) continue
            if (counts[i] > 1) extras += counts[i] - 1
        }
        return extras <= 1
    }

    fun shanten13Yao(counts: IntArray, jokers: Int, M: Int): Int {
        if (!config.enableThirteenOrphans || M != 0) return 99
        var uniq = 0
        var hasPair = false
        for (i in Tile.YAO13_ALL) {
            if (i == config.wildTile) continue
            if (counts[i] >= 1) uniq++
            if (counts[i] >= 2) hasPair = true
        }
        val wildIsYao = config.wildTile in Tile.YAO13_SET
        val effective = uniq + (if (hasPair) 1 else 0) + (if (wildIsYao) jokers else min(jokers, 13 - uniq))
        return max(0, 13 - effective)
    }

    private fun hasVoidSuitTile(counts: IntArray, myMelds: IntArray, voidSuit: Int): Boolean {
        if (voidSuit !in 0..2) return false
        val base = voidSuit * 9
        for (i in base until base + 9) if (counts[i] > 0) return true
        for (m in myMelds) if (m in base until base + 9) return true
        return false
    }

    fun resolveVoidSuit(counts: IntArray, myMelds: IntArray): Int {
        if (!config.requireVoidSuit) return -1
        if (config.voidSuit in 0..2) return config.voidSuit
        // Auto-select the suit with fewest tiles (excluding suits already melded)
        val meldedSuits = myMelds.filter { it < 27 }.map { it / 9 }.toSet()
        var bestSuit = 0
        var bestCount = Int.MAX_VALUE
        for (s in 0..2) {
            if (s in meldedSuits) continue
            var cnt = 0
            for (i in s * 9 until s * 9 + 9) cnt += counts[i]
            if (cnt < bestCount) {
                bestCount = cnt
                bestSuit = s
            }
        }
        return bestSuit
    }

    fun isWin(counts: IntArray, jokers: Int, M: Int, myMelds: IntArray = intArrayOf(), voidSuit: Int = -1): Boolean {
        if (voidSuit in 0..2 && hasVoidSuitTile(counts, myMelds, voidSuit)) return false
        if (M == 0) {
            if (win13Yao(counts, jokers, 0) || winSevenPairs(counts, jokers, 0)) return true
        }
        return winStd(counts, jokers, 4 - M, 1)
    }

    private fun checkSanYuan(counts: IntArray, jokers: Int, M: Int, myMelds: IntArray): String? {
        val openDragons = myMelds.filter { it in 31..33 }.toSet()
        val wild = config.wildTile

        fun canForm(reqTrip: IntArray, reqPair: Int): Boolean {
            val nc = counts.copyOf()
            var nj = jokers
            var meldsUsed = 0
            var pairUsed = 0
            for (d in reqTrip) {
                if (d in openDragons) continue
                if (d == wild) {
                    if (nj < 3) return false
                    nj -= 3
                    meldsUsed++
                } else {
                    val have = min(nc[d], 3)
                    val needJ = 3 - have
                    if (needJ > nj) return false
                    nc[d] -= have
                    nj -= needJ
                    meldsUsed++
                }
            }
            if (reqPair >= 0) {
                if (reqPair in openDragons) return false
                if (reqPair == wild) {
                    if (nj < 2) return false
                    nj -= 2
                    pairUsed = 1
                } else {
                    val have = min(nc[reqPair], 2)
                    val needJ = 2 - have
                    if (needJ > nj) return false
                    nc[reqPair] -= have
                    nj -= needJ
                    pairUsed = 1
                }
            }
            val remM = (4 - M) - meldsUsed
            val remP = 1 - pairUsed
            if (remM < 0 || remP < 0) return false
            return winStd(nc, nj, remM, remP)
        }

        if (canForm(Tile.DRAGONS, -1)) return "大三元"
        for (p in Tile.DRAGONS) {
            val trips = Tile.DRAGONS.filter { it != p }.toIntArray()
            if (canForm(trips, p)) return "小三元"
        }
        return null
    }

    private fun checkSiXi(counts: IntArray, jokers: Int, M: Int, myMelds: IntArray): String? {
        val openWinds = myMelds.filter { it in 27..30 }.toSet()
        val wild = config.wildTile

        fun canForm(reqTrip: IntArray, reqPair: Int): Boolean {
            val nc = counts.copyOf()
            var nj = jokers
            var meldsUsed = 0
            var pairUsed = 0
            for (w in reqTrip) {
                if (w in openWinds) continue
                if (w == wild) {
                    if (nj < 3) return false
                    nj -= 3
                    meldsUsed++
                } else {
                    val have = min(nc[w], 3)
                    val needJ = 3 - have
                    if (needJ > nj) return false
                    nc[w] -= have
                    nj -= needJ
                    meldsUsed++
                }
            }
            if (reqPair >= 0) {
                if (reqPair in openWinds) return false
                val have = min(nc[reqPair], 2)
                val needJ = 2 - have
                if (needJ > nj) return false
                nc[reqPair] -= have
                nj -= needJ
                pairUsed = 1
            }
            val remM = (4 - M) - meldsUsed
            val remP = 1 - pairUsed
            if (remM < 0 || remP < 0) return false
            return winStd(nc, nj, remM, remP)
        }

        if (canForm(Tile.WINDS, -1)) return "大四喜"
        for (p in Tile.WINDS) {
            val trips = Tile.WINDS.filter { it != p }.toIntArray()
            if (canForm(trips, p)) return "小四喜"
        }
        return null
    }

    private fun checkJiulian(counts: IntArray, jokers: Int, M: Int): Boolean {
        if (M != 0) return false
        var total = jokers
        var suit = -1
        for (i in 0 until Tile.COUNT) {
            if (counts[i] > 0) {
                total += counts[i]
                if (i >= 27) return false
                val s = i / 9
                if (suit == -1) suit = s else if (suit != s) return false
            }
        }
        if (total != 14 || suit == -1) return false
        val req = intArrayOf(3, 1, 1, 1, 1, 1, 1, 1, 3)
        var missing = 0
        for (k in 0..8) {
            val have = counts[suit * 9 + k]
            if (have < req[k]) missing += req[k] - have
        }
        return missing <= jokers
    }

    fun detectFanTypes(counts: IntArray, jokers: Int, M: Int, myMelds: IntArray = intArrayOf()): List<String> {
        if (M == 0 && win13Yao(counts, jokers, 0)) return listOf("十三幺")
        val fans = mutableListOf<String>()
        if (M == 0 && checkJiulian(counts, jokers, 0)) fans.add("九莲宝灯")

        val is7p = M == 0 && winSevenPairs(counts, jokers, 0)
        if (is7p) {
            val q = sevenPairsQuads(counts, jokers, 0)
            fans.add(
                when {
                    q >= 3 -> "三豪华七对"
                    q == 2 -> "双豪华七对"
                    q == 1 -> "豪华七对"
                    else -> "七对"
                }
            )
        }

        val isStd = winStd(counts, jokers, 4 - M, 1)
        if (isStd) {
            val sx = checkSiXi(counts, jokers, M, myMelds)
            if (sx != null) fans.add(sx)
            val sy = checkSanYuan(counts, jokers, M, myMelds)
            if (sy != null) fans.add(sy)
            if (winPph(counts, jokers, 4 - M, 1) && sx != "大四喜") fans.add("碰碰胡")
        }

        val allPresent = mutableListOf<Int>()
        for (i in 0 until Tile.COUNT) if (counts[i] > 0) allPresent.add(i)
        for (m in myMelds) allPresent.add(m)

        // NEVER claim 字一色 / 清一色 / 混一色 unless ALL M open melds are positively known!
        // Prevents bogus "听字一色/清一色" hallucinations when melds are unseen or hand is occluded.
        val meldsKnown = (M == 0 || myMelds.size >= M)
        val suits = allPresent.filter { it < 27 }.map { it / 9 }.toSet()
        val hasHonor = allPresent.any { it >= 27 }
        val allTermOrHonor = allPresent.isNotEmpty() && allPresent.all { it in Tile.YAO13_SET }
        val allTermOnly = allPresent.isNotEmpty() && allPresent.all { Tile.isTerminal(it) }

        if (meldsKnown && (allPresent.isNotEmpty() || jokers >= 2)) {
            when {
                suits.isEmpty() && (hasHonor || jokers > 0) -> fans.add("字一色")
                allTermOnly -> fans.add("清幺九")
                allTermOrHonor && (isStd || is7p) -> fans.add("混幺九")
                suits.size == 1 && !hasHonor -> fans.add("清一色")
                suits.size == 1 && hasHonor -> fans.add("混一色")
            }
        }

        return fans.distinct().sortedByDescending { FAN_WEIGHTS[it] ?: 1 }
    }

    fun fanScore(fans: List<String>): Int = fans.sumOf { FAN_WEIGHTS[it] ?: 2 }

    private fun maxUse(counts: IntArray, jokers: Int, meldSlots: Int, pairSlots: Int): Int {
        if (meldSlots == 0 && pairSlots == 0) return 0
        var first = -1
        for (k in 0 until Tile.COUNT) {
            if (counts[k] > 0) { first = k; break }
        }
        if (first == -1) return min(jokers, meldSlots * 3 + pairSlots * 2)

        val key = packKey(counts, jokers, meldSlots, pairSlots)
        maxUseCache[key]?.let { return it }

        counts[first] -= 1
        var best = maxUse(counts, jokers, meldSlots, pairSlots)
        counts[first] += 1

        if (meldSlots > 0) {
            val maxK = min(counts[first], 3)
            for (k in 1..maxK) {
                val maxJ = min(jokers, 3 - k)
                counts[first] -= k
                for (j in 0..maxJ) {
                    val v = k + j + maxUse(counts, jokers - j, meldSlots - 1, pairSlots)
                    if (v > best) best = v
                }
                counts[first] += k
            }
            if (first < 27) {
                val suit = first / 9
                for (start in first - 2..first) {
                    if (start < 0 || start / 9 != suit || start % 9 > 6) continue
                    val u0 = if (counts[start] > 0) 1 else 0
                    val u1 = if (counts[start + 1] > 0) 1 else 0
                    val u2 = if (counts[start + 2] > 0) 1 else 0
                    val base = u0 + u1 + u2
                    val missing = 3 - base
                    counts[start] -= u0
                    counts[start + 1] -= u1
                    counts[start + 2] -= u2
                    val maxM = min(missing, jokers)
                    for (m in 0..maxM) {
                        val v = base + m + maxUse(counts, jokers - m, meldSlots - 1, pairSlots)
                        if (v > best) best = v
                    }
                    counts[start] += u0
                    counts[start + 1] += u1
                    counts[start + 2] += u2
                }
            }
        }
        if (pairSlots > 0) {
            val maxK = min(counts[first], 2)
            for (k in 1..maxK) {
                val maxJ = min(jokers, 2 - k)
                counts[first] -= k
                for (j in 0..maxJ) {
                    val v = k + j + maxUse(counts, jokers - j, meldSlots, pairSlots - 1)
                    if (v > best) best = v
                }
                counts[first] += k
            }
        }
        maxUseCache[key] = best
        return best
    }

    fun shanten(counts: IntArray, jokers: Int, M: Int): Int {
        val std = (13 - 3 * M) - maxUse(counts, jokers, 4 - M, 1)
        if (M == 0) {
            return min(std, min(shantenSevenPairs(counts, jokers, 0), shanten13Yao(counts, jokers, 0)))
        }
        return std
    }

    private fun winningTiles(
        counts: IntArray,
        jokers: Int,
        M: Int,
        seen: IntArray,
        myMelds: IntArray,
        voidSuit: Int
    ): List<Triple<Int, List<String>, Int>> {
        val res = mutableListOf<Triple<Int, List<String>, Int>>()
        val wild = config.wildTile
        for (t in 0 until Tile.COUNT) {
            if (voidSuit in 0..2 && t in (voidSuit * 9) until (voidSuit * 9 + 9)) continue
            if (t == wild) {
                val rem = max(0, 4 - jokers - seen[t])
                if (isWin(counts, jokers + 1, M, myMelds, voidSuit)) {
                    res.add(Triple(t, detectFanTypes(counts, jokers + 1, M, myMelds), rem))
                }
            } else {
                val rem = max(0, 4 - counts[t] - seen[t])
                counts[t]++
                if (isWin(counts, jokers, M, myMelds, voidSuit)) {
                    res.add(Triple(t, detectFanTypes(counts, jokers, M, myMelds), rem))
                }
                counts[t]--
            }
        }
        return res
    }

    fun ukeire(
        counts: IntArray,
        jokers: Int,
        M: Int,
        baseSh: Int,
        seen: IntArray,
        myMelds: IntArray = intArrayOf(),
        voidSuit: Int = -1
    ): Int {
        var total = 0
        val wild = config.wildTile
        val base7p = if (M == 0) shantenSevenPairs(counts, jokers, 0) else 99
        val base13 = if (M == 0) shanten13Yao(counts, jokers, 0) else 99

        for (t in 0 until Tile.COUNT) {
            if (voidSuit in 0..2 && t in (voidSuit * 9) until (voidSuit * 9 + 9)) continue
            if (config.requireVoidSuit && t >= 27) continue // Sichuan has no honors
            val remain = if (t == wild) max(0, 4 - jokers - seen[t]) else max(0, 4 - counts[t] - seen[t])
            if (remain <= 0) continue

            val nj = if (t == wild) jokers + 1 else jokers
            if (t != wild) counts[t]++

            var improved = false
            if (baseSh == 0) {
                improved = isWin(counts, nj, M, myMelds, voidSuit)
            } else {
                val stdNew = (13 - 3 * M) - maxUse(counts, nj, 4 - M, 1)
                if (stdNew < baseSh) {
                    improved = true
                }
                if (!improved && M == 0 && base7p <= baseSh + 1) {
                    for (d in 0 until Tile.COUNT) {
                        if (d == wild) {
                            if (nj > 0 && shantenSevenPairs(counts, nj - 1, 0) < baseSh) { improved = true; break }
                        } else if (counts[d] > 0) {
                            counts[d]--
                            if (shantenSevenPairs(counts, nj, 0) < baseSh) improved = true
                            counts[d]++
                            if (improved) break
                        }
                    }
                }
                if (!improved && M == 0 && base13 <= baseSh + 1) {
                    for (d in 0 until Tile.COUNT) {
                        if (d == wild || counts[d] <= 0) continue
                        counts[d]--
                        if (shanten13Yao(counts, nj, 0) < baseSh) improved = true
                        counts[d]++
                        if (improved) break
                    }
                }
            }

            if (t != wild) counts[t]--
            if (improved) total += remain
        }
        return total
    }

    private fun fanPotentialBonus(counts: IntArray, jokers: Int, M: Int, seen: IntArray, myMelds: IntArray): Int {
        var maxSuit = 0
        for (s in 0..2) {
            var cnt = 0
            for (i in s * 9 until s * 9 + 9) cnt += counts[i]
            for (m in myMelds) if (m < 27 && m / 9 == s) cnt += 3
            if (cnt > maxSuit) maxSuit = cnt
        }
        var honors = 0
        for (i in 27..33) honors += counts[i]
        for (m in myMelds) if (m >= 27) honors += 3
        val totalEff = counts.sum() + jokers + myMelds.size * 3

        var bonus = 0
        if (maxSuit + honors + jokers == totalEff) bonus += 14

        val dragonSets = Tile.DRAGONS.count { it != config.wildTile && (counts[it] >= 2 || it in myMelds) }
        if (dragonSets >= 2 || (dragonSets >= 1 && jokers >= 2)) bonus += 16
        val windSets = Tile.WINDS.count { counts[it] >= 2 || it in myMelds }
        if (windSets >= 3) bonus += 16

        if (M == 0 && shantenSevenPairs(counts, jokers, 0) <= 1) {
            for (c in counts) if (c >= 3) bonus += 6
        }
        if (M == 0 && shanten13Yao(counts, jokers, 0) <= 2) bonus += 20

        for (h in 27..33) {
            if (h == config.wildTile) continue
            if (counts[h] == 1) {
                val rem = max(0, 4 - counts[h] - seen[h])
                if (rem == 0) bonus -= 25 else if (rem == 1) bonus -= 8
            }
        }
        var livePairs = 0
        var triplets = 0
        for (i in 0 until Tile.COUNT) {
            if (i == config.wildTile) continue
            val rem = max(0, 4 - counts[i] - seen[i])
            if (counts[i] == 2 && rem > 0) {
                livePairs++
                bonus += if (config.protectPairs && config.allowPongKong) 4 else 1
            } else if (counts[i] >= 3) {
                triplets++
                bonus += if (config.protectPairs && config.allowPongKong) 7 else 2
            }
        }
        // Extra 碰碰胡 momentum when already holding multiple pairs/triplets/melds
        if (config.protectPairs && config.allowPongKong && (livePairs + triplets + M) >= 3) {
            bonus += (livePairs + triplets) * 3
        }
        return bonus
    }

    private fun discardPriority(
        d: Int,
        counts: IntArray,
        nc: IntArray,
        jokers: Int,
        M: Int,
        seen: IntArray,
        myMelds: IntArray,
        voidSuit: Int
    ): Int {
        if (d == config.wildTile) return -999
        // Sichuan void suit: ALWAYS discard tiles from the void suit first!
        if (voidSuit in 0..2 && d in (voidSuit * 9) until (voidSuit * 9 + 9)) {
            return 200 + seen[d] * 2
        }
        val rem = max(0, 4 - counts[d] - seen[d])

        if (M == 0 && shanten13Yao(counts, jokers, 0) <= 2) {
            if (d !in Tile.YAO13_SET) return 90 + seen[d] * 2
            if (counts[d] >= 2) {
                val dupRanks = Tile.YAO13_ALL.count { it != config.wildTile && counts[it] >= 2 }
                if (dupRanks >= 2 || counts[d] >= 3) return 60 + seen[d] * 2
            }
            return -50
        }

        val suitsBefore = (0..2).filter { s ->
            (s * 9 until s * 9 + 9).any { counts[it] > 0 } || myMelds.any { it < 27 && it / 9 == s }
        }.toSet()
        val suitsAfter = (0..2).filter { s ->
            (s * 9 until s * 9 + 9).any { nc[it] > 0 } || myMelds.any { it < 27 && it / 9 == s }
        }.toSet()
        if (suitsBefore.size >= 2 && suitsAfter.size <= 1 && d < 27) {
            return 70 + seen[d] * 2
        }

        val isHonitsuCand = suitsBefore.size <= 1
        if (d in 31..33 && d != config.wildTile) {
            val otherDragon = Tile.DRAGONS.any { it != d && it != config.wildTile && (counts[it] >= 2 || it in myMelds) }
            if (otherDragon && (jokers >= 1 || counts[d] >= 2)) return -5 + seen[d]
        }

        // Anti-repeat-draw: favor discarding tiles with fewer live copies left in the wall
        val wallScore = if (config.avoidRepeatDraw) seen[d] * 4 + (if (rem == 0) 14 else if (rem == 1) 6 else 0) else seen[d] * 2
        val protectPair = config.protectPairs && config.allowPongKong
        return if (d >= 27) {
            when {
                counts[d] == 1 && rem == 0 -> 80 + wallScore
                counts[d] == 1 && isHonitsuCand -> 12 + wallScore
                counts[d] == 1 -> 50 + wallScore
                counts[d] == 2 && protectPair && rem > 0 -> -35 + seen[d]
                counts[d] == 2 -> 2 + wallScore
                else -> -55
            }
        } else {
            val rank = d % 9
            val hasAdj1 = (rank > 0 && counts[d - 1] > 0) || (rank < 8 && counts[d + 1] > 0)
            val hasAdj2 = (rank > 1 && counts[d - 2] > 0) || (rank < 7 && counts[d + 2] > 0)
            when {
                counts[d] >= 3 && protectPair -> -55 + seen[d]
                counts[d] == 2 && protectPair && rem > 0 -> -32 + seen[d]
                counts[d] == 1 && !hasAdj1 && !hasAdj2 && (rank == 0 || rank == 8) -> 34 + wallScore
                counts[d] == 1 && !hasAdj1 && !hasAdj2 && (rank == 1 || rank == 7) -> 24 + wallScore
                counts[d] == 1 && !hasAdj1 && !hasAdj2 -> 16 + wallScore
                rank == 0 || rank == 8 -> 12 + wallScore
                rank == 1 || rank == 7 -> 8 + wallScore
                else -> 3 + wallScore
            }
        }
    }

    private fun bestDiscardsFromCounts(
        counts: IntArray,
        jokers: Int,
        M: Int,
        seen: IntArray,
        myMelds: IntArray,
        voidSuit: Int
    ): List<DiscardCandidate> {
        val wild = config.wildTile
        val hasVoid = voidSuit in 0..2 && hasVoidSuitTile(counts, myMelds, voidSuit)
        data class Scored(val c: DiscardCandidate, val wildPen: Int, val voidPen: Int, val effSh: Double, val ev: Double, val prio: Int, val bonus: Int)
        val list = mutableListOf<Scored>()

        for (d in 0 until Tile.COUNT) {
            val nc: IntArray
            val nj: Int
            val remD: Int
            if (d == wild) {
                if (jokers <= 0) continue
                nc = counts.copyOf()
                nj = jokers - 1
                remD = max(0, 4 - jokers - seen[d])
            } else {
                if (counts[d] <= 0) continue
                nc = counts.copyOf()
                nc[d]--
                nj = jokers
                remD = max(0, 4 - counts[d] - seen[d])
            }

            // If Sichuan void suit tiles exist in hand, heavily prioritize discarding them first
            val isDiscardingVoid = voidSuit in 0..2 && d in (voidSuit * 9) until (voidSuit * 9 + 9)
            val voidPen = if (hasVoid && !isDiscardingVoid) 1 else 0

            val sh = shanten(nc, nj, M)
            val uk = ukeire(nc, nj, M, sh, seen, myMelds, voidSuit)
            val wt = if (sh == 0) winningTiles(nc, nj, M, seen, myMelds, voidSuit) else emptyList()
            val liveWt = wt.filter { it.third > 0 }
            val effSh = if (sh > 0 || liveWt.isNotEmpty()) sh.toDouble() else 0.5
            val hasFanWait = liveWt.any { it.second.isNotEmpty() }
            val maxFanVal = liveWt.maxOfOrNull { fanScore(it.second) } ?: 0
            val wildPen = if (d == wild) 1 else 0
            val prio = discardPriority(d, counts, nc, jokers, M, seen, myMelds, voidSuit)
            val bonus = fanPotentialBonus(nc, nj, M, seen, myMelds)

            val evScore = run {
                var ev = if (config.preferBigFanEv) {
                    if (effSh == 0.0) {
                        if (hasFanWait) uk * (2.0 + 0.8 * maxFanVal)
                        else if (config.chickenHandSelfDrawOnly) uk.toDouble()
                        else uk * 1.5
                    } else {
                        var baseEv = uk.toDouble()
                        if (M == 0 && sh <= 1 && shantenSevenPairs(nc, nj, 0) == sh) {
                            val liveWilds = if (wild >= 0) max(0, 4 - nj - seen[wild]) else 0
                            val liveTriples = (0 until Tile.COUNT).count { i ->
                                nc[i] == 3 && (max(0, 4 - nc[i] - seen[i]) + liveWilds) >= 2
                            }
                            baseEv += liveTriples * 3.5
                        }
                        baseEv
                    }
                } else {
                    uk.toDouble()
                }

                // Pair & triplet protection (avoid unnecessary 拆对 when not yet tenpai,
                // because live pairs can Pong from ALL 3 opponents + upgrade to 补杠/碰碰胡!)
                if (sh > 0 && config.allowPongKong && config.protectPairs && !isDiscardingVoid && d != wild) {
                    var livePairsAfter = 0
                    var tripsAfter = 0
                    for (i in 0 until Tile.COUNT) {
                        if (i == wild) continue
                        if (nc[i] == 2 && (4 - nc[i] - seen[i]) > 0) livePairsAfter++
                        else if (nc[i] >= 3) tripsAfter++
                    }
                    // Pong-acceleration value: each live pair can be called from 3 opponents
                    val pphMomentum = (livePairsAfter + tripsAfter + M) >= 3
                    ev += livePairsAfter * (if (pphMomentum) 4.0 else 2.5)
                    ev += tripsAfter * (if (pphMomentum) 5.5 else 3.5)

                    // Direct penalty for breaking a live pair or triplet when shanten doesn't improve
                    if (counts[d] == 2 && remD > 0) {
                        ev -= if (pphMomentum) 8.0 else 6.5
                    } else if (counts[d] == 3) {
                        ev -= 9.5
                    }
                }

                // Regret minimization ("防回头牌"): when shanten is tied, gently favor discarding
                // dead/seen tiles (fewer copies left in wall -> far less likely to draw it right back!)
                if (sh > 0 && config.avoidRepeatDraw && d != wild) {
                    ev += when (remD) {
                        0 -> 2.4
                        1 -> 1.4
                        2 -> 0.4
                        else -> -0.8
                    }
                    if (d < 27) {
                        val rank = d % 9
                        var adjLive = 0
                        if (rank > 0) adjLive += max(0, 4 - counts[d - 1] - seen[d - 1])
                        if (rank < 8) adjLive += max(0, 4 - counts[d + 1] - seen[d + 1])
                        ev -= adjLive * 0.22
                    }
                }
                ev
            }

            val waitLabels = wt.map { (t, _, r) -> Tile.NAMES[t] + if (r > 0) "" else "(绝)" }
            val waitSpeak = (if (liveWt.isNotEmpty()) liveWt else wt).map { Tile.SPEAK_NAMES[it.first] }
            val allFans = liveWt.flatMap { it.second }.distinct().sortedByDescending { FAN_WEIGHTS[it] ?: 1 }

            list.add(
                Scored(
                    DiscardCandidate(
                        idx = d,
                        code = Tile.CODES[d],
                        name = Tile.NAMES[d],
                        speakName = Tile.SPEAK_NAMES[d],
                        shanten = sh,
                        ukeire = uk,
                        waits = waitLabels,
                        waitSpeak = waitSpeak,
                        hasFan = hasFanWait,
                        fanTypes = allFans,
                        maxFan = maxFanVal,
                        deadTile = (remD == 0),
                        evScore = evScore
                    ),
                    wildPen, voidPen, effSh, (evScore * 100).roundToInt() / 100.0, prio, bonus
                )
            )
        }

        list.sortWith(
            compareBy<Scored> { it.wildPen }
                .thenBy { it.voidPen }
                .thenBy { it.effSh }
                .thenByDescending { it.ev }
                .thenByDescending { it.c.ukeire }
                .thenByDescending { it.c.maxFan }
                .thenByDescending { it.prio }
                .thenByDescending { it.bonus }
        )
        return list.map { it.c }
    }

    fun analyzeTurnCounts(
        counts: IntArray,
        jokers: Int,
        M: Int,
        seen: IntArray,
        myMelds: IntArray,
        voidSuit: Int,
        allowWin: Boolean = true
    ): AdviceResult {
        val n = counts.sum() + jokers
        if (allowWin && isWin(counts, jokers, M, myMelds, voidSuit)) {
            val fans = detectFanTypes(counts, jokers, M, myMelds)
            val fanStr = if (fans.isNotEmpty()) fans.joinToString("、") else "鸡胡自摸"
            val speak = if (fans.isNotEmpty()) "自摸${fans[0]}，胡牌！" else "自摸胡牌！"
            return AdviceResult(
                ok = true,
                mode = "win",
                count = n,
                meldsCount = M,
                jokers = jokers,
                action = if (fans.isNotEmpty()) "自摸胡（${fans[0]}）" else "自摸胡！",
                fanText = fanStr,
                fanTypes = fans,
                hasFan = fans.isNotEmpty(),
                speak = speak,
                shanten = -1,
                activeVoidSuit = voidSuit
            )
        }

        val cands = bestDiscardsFromCounts(counts, jokers, M, seen, myMelds, voidSuit)
        val best = cands.first()

        // Check 补杠 (Add-Kong: 4th copy of an already-Ponged meld in myMelds!) & 暗杠 (4 copies in hand)
        val sh7p = if (M == 0) shantenSevenPairs(counts, jokers, 0) else 99
        val sh13 = if (M == 0) shanten13Yao(counts, jokers, 0) else 99
        val protectSpecial = (M == 0 && min(sh7p, sh13) <= best.shanten)
        var ankong: AnKongInfo? = null
        if (config.allowPongKong && !protectSpecial) {
            // 1. Check 补杠 (Add-Kong) first!
            for (mTile in myMelds) {
                if (mTile !in 0 until Tile.COUNT || mTile == config.wildTile || counts[mTile] < 1) continue
                if (voidSuit in 0..2 && mTile in (voidSuit * 9) until (voidSuit * 9 + 9)) continue
                val nc = counts.copyOf()
                nc[mTile] -= 1
                val shK = shanten(nc, jokers, M)
                if (shK <= best.shanten) {
                    ankong = AnKongInfo(mTile, Tile.CODES[mTile], Tile.NAMES[mTile], Tile.SPEAK_NAMES[mTile], shK, isAddKong = true)
                    break
                }
            }
            // 2. Check 暗杠 (Concealed Kong)
            if (ankong == null) {
                for (g in 0 until Tile.COUNT) {
                    if (g == config.wildTile || counts[g] < 4) continue
                    if (voidSuit in 0..2 && g in (voidSuit * 9) until (voidSuit * 9 + 9)) continue
                    val nc = counts.copyOf()
                    nc[g] -= 4
                    val shK = shanten(nc, jokers, M + 1)
                    if (shK <= best.shanten) {
                        ankong = AnKongInfo(g, Tile.CODES[g], Tile.NAMES[g], Tile.SPEAK_NAMES[g], shK, isAddKong = false)
                        break
                    }
                }
            }
        }

        if (ankong != null) {
            val kongLabel = if (ankong.isAddKong) "补杠" else "暗杠"
            return AdviceResult(
                ok = true,
                mode = "discard",
                count = n,
                meldsCount = M,
                jokers = jokers,
                action = "$kongLabel ${ankong.name}",
                bestCode = ankong.code,
                subtitle = "杠后补牌仍 ${ankong.shantenAfter}向听（不杠则打 ${best.name}）",
                shanten = ankong.shantenAfter,
                ukeire = best.ukeire,
                waits = best.waits,
                hasFan = best.hasFan,
                fanTypes = best.fanTypes,
                speak = "$kongLabel${ankong.speakName}！",
                ankong = ankong,
                candidates = cands.take(5),
                activeVoidSuit = voidSuit
            )
        }

        val deadTag = if (best.deadTile) "（绝张）" else ""
        val sub: String
        val speak: String
        if (best.shanten == 0) {
            val waitTxt = best.waits.take(6).joinToString("、")
            if (best.hasFan) {
                val topFan = best.fanTypes.take(2).joinToString("/")
                sub = "听 $waitTxt（剩余${best.ukeire}张 · 可吃胡·$topFan）"
                speak = "打${best.speakName}，听${best.fanTypes[0]}，${best.waitSpeak.take(4).joinToString("、")}"
            } else {
                val modeTag = if (config.chickenHandSelfDrawOnly) "鸡胡·只自摸" else "可胡"
                sub = "听 $waitTxt（剩余${best.ukeire}张 · $modeTag）"
                speak = "打${best.speakName}，听${best.waitSpeak.take(4).joinToString("、")}"
            }
        } else {
            val routeTag = when {
                voidSuit in 0..2 && best.idx in (voidSuit * 9) until (voidSuit * 9 + 9) -> " · 先打缺门"
                M == 0 && sh13 == best.shanten && sh13 <= 2 -> " · 冲十三幺"
                M == 0 && sh7p == best.shanten && sh7p <= 1 -> " · 冲七对"
                else -> ""
            }
            sub = "${best.shanten}向听 · 剩余进张 ${best.ukeire} 枚$deadTag$routeTag"
            speak = "打${best.speakName}"
        }

        return AdviceResult(
            ok = true,
            mode = "discard",
            count = n,
            meldsCount = M,
            jokers = jokers,
            action = "打 ${best.name}",
            bestCode = best.code,
            subtitle = sub,
            shanten = best.shanten,
            ukeire = best.ukeire,
            waits = best.waits,
            hasFan = best.hasFan,
            fanTypes = best.fanTypes,
            speak = speak,
            candidates = cands.take(5),
            activeVoidSuit = voidSuit
        )
    }

    fun evaluatePongKongPlans(
        counts: IntArray,
        jokers: Int,
        M: Int,
        seen: IntArray,
        myMelds: IntArray,
        voidSuit: Int
    ): Pair<Map<Int, PongKongPlan>, Map<Int, PongKongPlan>> {
        if (!config.allowPongKong) return emptyMap<Int, PongKongPlan>() to emptyMap()
        val shStdBefore = (13 - 3 * M) - maxUse(counts, jokers, 4 - M, 1)
        val sh7pBefore = if (M == 0) shantenSevenPairs(counts, jokers, 0) else 99
        val sh13Before = if (M == 0) shanten13Yao(counts, jokers, 0) else 99
        val shBefore = min(shStdBefore, min(sh7pBefore, sh13Before))
        val ukBefore = ukeire(counts, jokers, M, shBefore, seen, myMelds, voidSuit)
        val wtBefore = if (shBefore == 0) winningTiles(counts, jokers, M, seen, myMelds, voidSuit) else emptyList()
        val fanBefore = wtBefore.filter { it.third > 0 }.maxOfOrNull { fanScore(it.second) } ?: 0

        val protect13 = (M == 0 && sh13Before <= 2 && sh13Before <= shStdBefore)
        val protect7p = (M == 0 && sh7pBefore <= 1 && sh7pBefore < shStdBefore)

        val pongs = mutableMapOf<Int, PongKongPlan>()
        val kongs = mutableMapOf<Int, PongKongPlan>()

        for (p in 0 until Tile.COUNT) {
            if (p == config.wildTile || counts[p] < 2) continue
            if (voidSuit in 0..2 && p in (voidSuit * 9) until (voidSuit * 9 + 9)) continue
            val nc = counts.copyOf()
            nc[p] -= 2
            if (nc.sum() + jokers < 2) continue
            val newMelds = myMelds + p
            val best = bestDiscardsFromCounts(nc, jokers, M + 1, seen, newMelds, voidSuit).first()
            val shAfter = best.shanten
            val ukAfter = best.ukeire
            val fanAfter = best.maxFan
            val isDragonPong = p in 31..33 && (Tile.DRAGONS.any { it != p && it != config.wildTile && (it in myMelds || counts[it] >= 2) } || jokers >= 2)

            // If we already have 3 copies of p, opponent discarding the 4th is a Ming-Kong (明杠),
            // never "碰 p → 打 p"! Skip adding a redundant/silly self-discard pong plan.
            val skipSelfDiscardPong = (counts[p] >= 3 && best.idx == p)

            var rec = false
            val reason: String
            when {
                skipSelfDiscardPong -> { reason = "已有3张，直接明杠更优" }
                protect13 -> { reason = "冲十三幺不碰" }
                protect7p -> { reason = "保七对不碰" }
                shAfter == 0 && ukAfter > 0 && shBefore > 0 -> {
                    rec = true
                    reason = if (best.fanTypes.isNotEmpty()) "碰完听${best.fanTypes[0]}" else "碰完听牌(剩${ukAfter}张)"
                }
                shAfter == 0 && shBefore == 0 -> {
                    if ((fanAfter > fanBefore && ukAfter > 0) || ukAfter >= ukBefore + 3) {
                        rec = true
                        reason = if (fanAfter > fanBefore && best.fanTypes.isNotEmpty()) "碰完升番(${best.fanTypes[0]})" else "碰完活张更宽"
                    } else {
                        reason = "已听牌，碰不划算"
                    }
                }
                shAfter < shBefore -> {
                    rec = true
                    reason = "向听 $shBefore→$shAfter"
                }
                shAfter == shBefore && (isDragonPong || (fanAfter > fanBefore && ukAfter >= ukBefore - 2)) -> {
                    rec = true
                    reason = if (isDragonPong) "碰完冲大三元/大番" else "碰完做大番"
                }
                config.preferPongWhenNotTenpai && shBefore > 0 && shAfter == shBefore && ukAfter >= (ukBefore * 0.48).toInt() -> {
                    rec = true
                    val pphSets = (0 until Tile.COUNT).count { i -> i != config.wildTile && nc[i] >= 2 } + M + 1
                    reason = if (pphSets >= 3) "冲碰碰胡·锁刻可博补杠" else "未听优先碰·锁刻可博补杠"
                }
                else -> { reason = if (shAfter > shBefore) "碰会掉向听($shBefore→$shAfter)" else "碰后进张骤减" }
            }

            val speak = if (rec) {
                if (shAfter == 0) "碰${Tile.SPEAK_NAMES[p]}，打${best.speakName}，听${best.waitSpeak.take(4).joinToString("、")}"
                else "碰${Tile.SPEAK_NAMES[p]}，打${best.speakName}"
            } else {
                "过，不碰${Tile.SPEAK_NAMES[p]}"
            }

            pongs[p] = PongKongPlan(
                type = "pong",
                idx = p,
                code = Tile.CODES[p],
                name = Tile.NAMES[p],
                speakName = Tile.SPEAK_NAMES[p],
                recommend = rec,
                verdict = if (rec) "碰" else "过",
                discardCode = best.code,
                discardName = best.name,
                shantenBefore = shBefore,
                shantenAfter = shAfter,
                ukeireAfter = ukAfter,
                waits = best.waits,
                hasFan = best.hasFan,
                fanTypes = best.fanTypes,
                reason = reason,
                action = if (rec) "碰 ${Tile.NAMES[p]} → 打 ${best.name}" else "过（不碰 ${Tile.NAMES[p]}）",
                speak = speak
            )

            if (counts[p] >= 3) {
                val ncK = counts.copyOf()
                ncK[p] -= 3
                val shK = shanten(ncK, jokers, M + 1)
                val ukK = ukeire(ncK, jokers, M + 1, shK, seen, newMelds, voidSuit)
                val recK = !protect13 && !protect7p && shK <= shBefore
                kongs[p] = PongKongPlan(
                    type = "kong",
                    idx = p,
                    code = Tile.CODES[p],
                    name = Tile.NAMES[p],
                    speakName = Tile.SPEAK_NAMES[p],
                    recommend = recK,
                    verdict = if (recK) "杠" else "过",
                    shantenBefore = shBefore,
                    shantenAfter = shK,
                    ukeireAfter = ukK,
                    reason = if (recK) "杠后仍${shK}向听且补张" else if (protect13 || protect7p) "保大番不杠" else "杠会拆牌($shBefore→${shK}向听)",
                    action = if (recK) "明杠 ${Tile.NAMES[p]}！" else "过（不杠 ${Tile.NAMES[p]}）",
                    speak = if (recK) "明杠${Tile.SPEAK_NAMES[p]}！" else "过，不杠${Tile.SPEAK_NAMES[p]}"
                )
            }
        }
        return pongs to kongs
    }

    fun summarizePrecomp(
        counts: IntArray,
        jokers: Int,
        M: Int,
        draws: Map<Int, AdviceResult>,
        seen: IntArray
    ): PreTurnGuide? {
        val baseSh = shanten(counts, jokers, M)
        data class WinItem(val idx: Int, val rem: Int, val fan: String)
        data class TrigItem(val idx: Int, val rem: Int, val shAfter: Int)
        data class Group(val code: String, val idx: Int, var weight: Int = 0, val triggers: MutableList<TrigItem> = mutableListOf(), var ankong: Boolean = false)

        val winTiles = mutableListOf<WinItem>()
        var tsumogiriW = 0
        var totalW = 0
        val groups = mutableMapOf<String, Group>()

        for ((t, res) in draws) {
            val rem = if (t == config.wildTile) max(0, 4 - jokers - seen[t]) else max(0, 4 - counts[t] - seen[t])
            if (rem <= 0) continue
            totalW += rem
            if (res.mode == "win") {
                winTiles.add(WinItem(t, rem, res.fanTypes.firstOrNull() ?: ""))
                continue
            }
            val bestC = res.bestCode
            if (bestC.isEmpty()) continue
            if (bestC == Tile.CODES[t] && res.ankong == null) {
                tsumogiriW += rem
            } else {
                val bIdx = Tile.CODE_TO_IDX[bestC] ?: continue
                val g = groups.getOrPut(bestC) { Group(bestC, bIdx, ankong = res.ankong != null) }
                g.weight += rem
                g.triggers.add(TrigItem(t, rem, res.shanten))
            }
        }
        if (totalW == 0) return null

        val sortedGroups = groups.values.sortedByDescending { it.weight }
        val rules = mutableListOf<PreTurnRule>()
        if (winTiles.isNotEmpty()) {
            val topF = winTiles.firstOrNull { it.fan.isNotEmpty() }?.fan ?: ""
            rules.add(
                PreTurnRule(
                    kind = "win",
                    label = if (topF.isNotEmpty()) "胡·$topF" else "自摸胡",
                    triggers = winTiles.take(8).joinToString(" ") { Tile.NAMES[it.idx] },
                    weight = winTiles.sumOf { it.rem }
                )
            )
        }
        for (g in sortedGroups.take(4)) {
            val trigs = g.triggers.sortedWith(compareBy<TrigItem> { it.shAfter }.thenByDescending { it.rem })
            val trigNames = trigs.map { Tile.NAMES[it.idx] }
            val trigTxt = if (trigNames.size > 10) trigNames.take(6).joinToString(" ") + " 等${trigNames.size}种" else trigNames.joinToString(" ")
            rules.add(
                PreTurnRule(
                    kind = "discard",
                    label = if (g.ankong) "暗杠 ${Tile.NAMES[g.idx]}" else "打 ${Tile.NAMES[g.idx]}",
                    triggers = trigTxt,
                    weight = g.weight,
                    pct = (g.weight * 100.0 / totalW).roundToInt(),
                    discardCode = g.code
                )
            )
        }
        if (tsumogiriW > 0) {
            rules.add(
                PreTurnRule(
                    kind = "tsumogiri",
                    label = "摸切（直接打出）",
                    triggers = "其余无关牌",
                    weight = tsumogiriW,
                    pct = (tsumogiriW * 100.0 / totalW).roundToInt()
                )
            )
        }

        val topG = sortedGroups.firstOrNull()
        val topPct = if (topG != null) (topG.weight * 100.0 / totalW).roundToInt() else 0
        val action: String
        val speak: String
        var bestPreCode = ""

        if (baseSh == 0 && winTiles.isNotEmpty()) {
            val wSpeak = winTiles.take(4).joinToString("、") { Tile.SPEAK_NAMES[it.idx] }
            val topF = winTiles.firstOrNull { it.fan.isNotEmpty() }?.fan ?: ""
            val fPrefix = if (topF.isNotEmpty()) "听$topF，" else "已听牌，"
            if (topG != null && !topG.ankong) {
                bestPreCode = topG.code
                val tSpeak = topG.triggers.take(3).joinToString("、") { Tile.SPEAK_NAMES[it.idx] }
                val tDisp = topG.triggers.take(3).joinToString("/") { Tile.NAMES[it.idx] }
                action = "摸${tDisp}改打${Tile.NAMES[topG.idx]} ｜ 其余摸切"
                speak = "${fPrefix}胡$wSpeak，摸${tSpeak}改打${Tile.SPEAK_NAMES[topG.idx]}，其余摸切"
            } else {
                action = if (topF.isNotEmpty()) "听$topF ｜ 不胡摸切" else "已听牌 ｜ 不胡直接摸切"
                speak = "${fPrefix}胡$wSpeak，不胡直接摸切"
            }
        } else if (topG != null && topG.weight >= tsumogiriW) {
            bestPreCode = topG.code
            val dName = Tile.NAMES[topG.idx]
            val dSpeak = Tile.SPEAK_NAMES[topG.idx]
            val isDead = topG.idx != config.wildTile && (counts[topG.idx] + seen[topG.idx]) >= 4
            if (topPct >= 65) {
                action = "下轮预判：打 $dName" + if (isDead) "（绝张）" else "（${topPct}%）"
                speak = if (isDead) "${dSpeak}绝张，下轮直接打$dSpeak" else "下轮大概率打$dSpeak"
            } else {
                action = "下轮优先打 $dName（${topPct}%）"
                var sp = "下轮优先打$dSpeak"
                if (sortedGroups.size >= 2 && sortedGroups[1].weight >= 8) {
                    val g2 = sortedGroups[1]
                    val t2Sp = g2.triggers.sortedWith(compareBy<TrigItem> { it.shAfter }.thenByDescending { it.rem })
                        .take(2).joinToString("、") { Tile.SPEAK_NAMES[it.idx] }
                    sp += "，摸${t2Sp}改打${Tile.SPEAK_NAMES[g2.idx]}"
                }
                speak = sp
            }
        } else if (topG != null) {
            bestPreCode = topG.code
            val trigs = topG.triggers.sortedWith(compareBy<TrigItem> { it.shAfter }.thenByDescending { it.rem })
            if (trigs.size <= 4) {
                val tSp = trigs.joinToString("、") { Tile.SPEAK_NAMES[it.idx] }
                val tDp = trigs.joinToString("/") { Tile.NAMES[it.idx] }
                action = "摸${tDp}打${Tile.NAMES[topG.idx]} ｜ 其余摸切"
                speak = "下轮摸${tSp}打${Tile.SPEAK_NAMES[topG.idx]}，其余摸切"
            } else {
                action = "进张打 ${Tile.NAMES[topG.idx]} ｜ 无用摸切"
                speak = "下轮进好牌打${Tile.SPEAK_NAMES[topG.idx]}，无用牌直接摸切"
            }
        } else {
            action = "下轮直接摸切"
            speak = "下轮无关牌直接摸切"
        }

        return PreTurnGuide(action, bestPreCode, speak, rules, (tsumogiriW * 100.0 / totalW).roundToInt())
    }

    fun precomputeWaitHand(
        tiles: List<Int>,
        seen: IntArray = IntArray(Tile.COUNT),
        myMelds: IntArray = intArrayOf(),
        isCancelled: () -> Boolean = { false }
    ): PrecomputedPlan? {
        val n = tiles.size
        if (n == 0 || n > 13 || n % 3 != 1) return null
        val M = (14 - n) / 3
        val (counts, jokers) = splitCountsAndJokers(tiles)
        val voidSuit = resolveVoidSuit(counts, myMelds)

        val (pongs, kongs) = evaluatePongKongPlans(counts, jokers, M, seen, myMelds, voidSuit)
        val draws = mutableMapOf<Int, AdviceResult>()
        val wild = config.wildTile

        for (t in 0 until Tile.COUNT) {
            if (isCancelled()) return null
            if (config.requireVoidSuit && t >= 27) continue
            if (t == wild) {
                if (jokers + seen[t] >= 4) continue
                draws[t] = analyzeTurnCounts(counts.copyOf(), jokers + 1, M, seen, myMelds, voidSuit)
            } else {
                if (counts[t] + seen[t] >= 4) continue
                val nc = counts.copyOf()
                nc[t]++
                draws[t] = analyzeTurnCounts(nc, jokers, M, seen, myMelds, voidSuit)
            }
        }
        val guide = summarizePrecomp(counts, jokers, M, draws, seen)
        return PrecomputedPlan(tiles.sorted(), counts, jokers, M, draws, pongs, kongs, guide)
    }

    fun lookupPrecomputedDraw(precomp: PrecomputedPlan?, newTiles: List<Int>): Pair<AdviceResult, Int>? {
        if (precomp == null || newTiles.size % 3 != 2) return null
        val (counts, jokers) = splitCountsAndJokers(newTiles)
        val baseC = precomp.counts
        val baseJ = precomp.jokers
        var diffTile = -1
        if (jokers == baseJ + 1 && config.wildTile >= 0) {
            if (counts.contentEquals(baseC)) diffTile = config.wildTile
        } else if (jokers == baseJ) {
            for (i in 0 until Tile.COUNT) {
                val d = counts[i] - baseC[i]
                if (d == 1) {
                    if (diffTile != -1) return null
                    diffTile = i
                } else if (d != 0) {
                    return null
                }
            }
        }
        val hit = precomp.draws[diffTile] ?: return null
        return hit.copy(precomputedHit = true, drawnName = Tile.NAMES[diffTile]) to diffTile
    }

    /**
     * Force discard evaluation (skip win check), used right after Pong when the player
     * MUST discard a tile even if wild cards could form a winning shape.
     */
    fun analyzeDiscardOnly(
        tiles: List<Int>,
        seen: IntArray = IntArray(Tile.COUNT),
        myMelds: IntArray = intArrayOf()
    ): AdviceResult {
        val n = tiles.size
        if (n == 0 || n > 14 || n % 3 != 2) {
            return AdviceResult(ok = false, mode = "invalid", count = n)
        }
        val M = (14 - n) / 3
        val (counts, jokers) = splitCountsAndJokers(tiles)
        val voidSuit = resolveVoidSuit(counts, myMelds)
        return analyzeTurnCounts(counts, jokers, M, seen, myMelds, voidSuit, allowWin = false)
    }

    fun analyze(
        tiles: List<Int>,
        precomp: PrecomputedPlan? = null,
        seen: IntArray = IntArray(Tile.COUNT),
        myMelds: IntArray = intArrayOf()
    ): AdviceResult {
        clearCachesIfHuge()
        val n = tiles.size
        if (n == 0 || n > 14 || n % 3 == 0) {
            return AdviceResult(ok = false, mode = "invalid", count = n, subtitle = "识别到 $n 张（等待 13/14/10/11... 张有效手牌）")
        }
        if (n % 3 == 2 && precomp != null) {
            lookupPrecomputedDraw(precomp, tiles)?.let { return it.first }
        }
        val M = (14 - n) / 3
        val (counts, jokers) = splitCountsAndJokers(tiles)
        val voidSuit = resolveVoidSuit(counts, myMelds)

        if (n % 3 == 2) {
            return analyzeTurnCounts(counts, jokers, M, seen, myMelds, voidSuit)
        }

        val sh = shanten(counts, jokers, M)
        val uk = ukeire(counts, jokers, M, sh, seen, myMelds, voidSuit)
        val wt = if (sh == 0) winningTiles(counts, jokers, M, seen, myMelds, voidSuit) else emptyList()
        val liveWt = wt.filter { it.third > 0 }
        val hasFan = liveWt.any { it.second.isNotEmpty() }
        val fanTypes = liveWt.flatMap { it.second }.distinct().sortedByDescending { FAN_WEIGHTS[it] ?: 1 }
        val waitNames = wt.map { (t, _, r) -> Tile.NAMES[t] + if (r > 0) "" else "(绝)" }

        val action: String
        val sub: String
        if (sh == 0) {
            val fanTag = if (hasFan) "可吃胡·${fanTypes.take(2).joinToString("/")}" else if (config.chickenHandSelfDrawOnly) "鸡胡·只自摸" else "可胡"
            action = "听 ${waitNames.take(6).joinToString(" ")}"
            sub = "剩余活张 $uk 枚 · $fanTag"
        } else {
            val route = when {
                voidSuit in 0..2 -> " · 定缺${arrayOf("万", "条", "筒")[voidSuit]}"
                M == 0 && shanten13Yao(counts, jokers, 0) == sh && sh <= 2 -> " · 冲十三幺"
                M == 0 && shantenSevenPairs(counts, jokers, 0) == sh && sh <= 1 -> " · 冲七对"
                else -> ""
            }
            action = "$sh 向听"
            sub = "剩余进张 $uk 枚 · 等待摸牌$route"
        }

        return AdviceResult(
            ok = true,
            mode = "wait",
            count = n,
            meldsCount = M,
            jokers = jokers,
            action = action,
            subtitle = sub,
            shanten = sh,
            ukeire = uk,
            waits = waitNames,
            hasFan = hasFan,
            fanTypes = fanTypes,
            activeVoidSuit = voidSuit
        )
    }
}
