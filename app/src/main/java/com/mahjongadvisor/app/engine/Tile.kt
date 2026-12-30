package com.mahjongadvisor.app.engine

/**
 * Tile indexing (0..33):
 * - 0..8:   1m..9m (万)
 * - 9..17:  1s..9s (条)
 * - 18..26: 1p..9p (筒)
 * - 27..33: 东(27), 南(28), 西(29), 北(30), 中(31), 发(32), 白(33)
 */
object Tile {
    const val COUNT = 34
    const val EAST = 27
    const val SOUTH = 28
    const val WEST = 29
    const val NORTH = 30
    const val ZHONG = 31
    const val FA = 32
    const val BAI = 33

    val CODES = arrayOf(
        "1m", "2m", "3m", "4m", "5m", "6m", "7m", "8m", "9m",
        "1s", "2s", "3s", "4s", "5s", "6s", "7s", "8s", "9s",
        "1p", "2p", "3p", "4p", "5p", "6p", "7p", "8p", "9p",
        "东", "南", "西", "北", "中", "发", "白"
    )

    val NAMES = arrayOf(
        "1万", "2万", "3万", "4万", "5万", "6万", "7万", "8万", "9万",
        "1条", "2条", "3条", "4条", "5条", "6条", "7条", "8条", "9条",
        "1筒", "2筒", "3筒", "4筒", "5筒", "6筒", "7筒", "8筒", "9筒",
        "东", "南", "西", "北", "红中", "发", "白"
    )

    val SPEAK_NAMES = arrayOf(
        "一万", "二万", "三万", "四万", "五万", "六万", "七万", "八万", "九万",
        "一条", "二条", "三条", "四条", "五条", "六条", "七条", "八条", "九条",
        "一筒", "二筒", "三筒", "四筒", "五筒", "六筒", "七筒", "八筒", "九筒",
        "东风", "南风", "西风", "北风", "红中", "发财", "白板"
    )

    val CODE_TO_IDX: Map<String, Int> = CODES.withIndex().associate { it.value to it.index }

    val TERMINALS = intArrayOf(0, 8, 9, 17, 18, 26)
    val WINDS = intArrayOf(27, 28, 29, 30)
    val DRAGONS = intArrayOf(31, 32, 33)
    val YAO13_ALL = intArrayOf(0, 8, 9, 17, 18, 26, 27, 28, 29, 30, 31, 32, 33)
    val YAO13_SET = YAO13_ALL.toSet()

    fun sortRank(idx: Int, wildTile: Int): Int {
        if (idx == wildTile) return 0
        return when {
            idx < 27 -> idx + 1
            idx == 27 -> 28
            idx == 28 -> 29
            idx == 29 -> 30
            idx == 30 -> 31
            idx == 31 -> 32
            idx == 32 -> 33
            else -> 34
        }
    }

    fun isTerminal(idx: Int): Boolean = idx < 27 && (idx % 9 == 0 || idx % 9 == 8)
    fun isHonor(idx: Int): Boolean = idx >= 27
    fun suitOf(idx: Int): Int = if (idx < 27) idx / 9 else 3

    /** Parse both compact notation ("中333m6m888m34s456p") and Chinese ("一万二万红中东风"). */
    fun parseHandString(raw: String): List<Int> {
        val cnDigits = mapOf('一' to 1, '二' to 2, '三' to 3, '四' to 4, '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        val cnSuits = mapOf('万' to 0, '萬' to 0, '条' to 9, '索' to 9, '筒' to 18, '饼' to 18)
        val honors = mapOf('东' to 27, '東' to 27, '南' to 28, '西' to 29, '北' to 30, '中' to 31, '发' to 32, '發' to 32, '白' to 33)

        val text = raw
            .replace("红中", "中")
            .replace("发财", "发")
            .replace("白板", "白")
            .replace("东风", "东")
            .replace("南风", "南")
            .replace("西风", "西")
            .replace("北风", "北")

        val out = mutableListOf<Int>()
        val digits = mutableListOf<Int>()
        for (ch in text) {
            when {
                ch in '1'..'9' -> digits.add(ch - '0')
                ch in cnDigits -> digits.add(cnDigits.getValue(ch))
                ch == 'm' || ch == 'M' -> {
                    digits.forEach { out.add(it - 1) }
                    digits.clear()
                }
                ch == 's' || ch == 'S' -> {
                    digits.forEach { out.add(9 + it - 1) }
                    digits.clear()
                }
                ch == 'p' || ch == 'P' -> {
                    digits.forEach { out.add(18 + it - 1) }
                    digits.clear()
                }
                ch in cnSuits -> {
                    val base = cnSuits.getValue(ch)
                    digits.forEach { out.add(base + it - 1) }
                    digits.clear()
                }
                ch in honors -> {
                    digits.clear()
                    out.add(honors.getValue(ch))
                }
                else -> digits.clear()
            }
        }
        return out
    }
}
