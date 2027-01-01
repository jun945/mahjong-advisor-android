package com.mahjongadvisor.app.engine

import org.junit.Assert.*
import org.junit.Test

class MahjongEngineTest {

    private fun hand(s: String): List<Int> = Tile.parseHandString(s)

    @Test
    fun testGuangdongWildTenpai() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val r = eng.analyze(hand("中333m6m888m34s456p"))
        assertTrue(r.ok)
        assertEquals(0, r.shanten)
        assertTrue(r.waits.containsAll(listOf("6万", "7万", "2条", "5条", "红中")))
    }

    @Test
    fun testThirteenOrphansWinAndProtect() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val win = eng.analyze(hand("19m19s19p东南西北发白白中"))
        assertEquals("win", win.mode)
        assertTrue(win.fanTypes.contains("十三幺"))

        val route = eng.analyze(hand("19m19s19p东南西北发白5m6p"))
        assertEquals("discard", route.mode)
        assertTrue(route.bestCode == "5m" || route.bestCode == "6p")
    }

    @Test
    fun testLuxurySevenPairsKeepsTriplet() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val r = eng.analyze(hand("11m33m55s77p88p999s东"))
        assertEquals("东", r.bestCode)
        assertTrue(r.fanTypes.contains("豪华七对"))
    }

    @Test
    fun testBigDragonsAndBigWindsWithMelds() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val daSanYuan = eng.analyze(hand("发发发中中中234m88p"), myMelds = intArrayOf(Tile.BAI))
        assertEquals("win", daSanYuan.mode)
        assertTrue(daSanYuan.fanTypes.contains("大三元"))

        val daSiXi = eng.analyze(hand("东东东南南南西西西55m"), myMelds = intArrayOf(Tile.NORTH))
        assertEquals("win", daSiXi.mode)
        assertTrue(daSiXi.fanTypes.contains("大四喜"))
    }

    @Test
    fun testDeadTileDiscardedFirst() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val seen = IntArray(Tile.COUNT)
        seen[Tile.SOUTH] = 3 // 3 南 already discarded on table
        val r = eng.analyze(hand("123m456p23789s5m南东"), seen = seen)
        assertEquals("南", r.bestCode)
    }

    @Test
    fun testLoneHonorDiscardedBeforeNumberTie() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val r = eng.analyze(hand("234m567s3466p89s1m东"))
        assertEquals("东", r.bestCode)
    }

    @Test
    fun testSichuanVoidSuitDiscardedFirst() {
        val eng = MahjongEngine(RulePreset.SICHUAN_XUEZHAN.toConfig())
        // 1m is the only万 tile -> auto void suit is 万(0) -> must discard 1m!
        val r = eng.analyze(hand("1m234567s2345678p"))
        assertEquals("1m", r.bestCode)
    }

    @Test
    fun testPrecomputeAndPongPlans() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        val wait = hand("中8m457889s12268p")
        val plan = eng.precomputeWaitHand(wait)
        assertNotNull(plan)
        assertTrue(plan!!.pongs.containsKey(Tile.CODE_TO_IDX.getValue("2p")))
        assertTrue(plan.pongs.getValue(Tile.CODE_TO_IDX.getValue("2p")).recommend)

        val hit = eng.analyze(wait + Tile.CODE_TO_IDX.getValue("3p"), precomp = plan)
        assertTrue(hit.precomputedHit)
        assertEquals("discard", hit.mode)
    }

    @Test
    fun testNonTenpaiPongPrioritizedForKongChanceAndTenpaiPasses() {
        val eng = MahjongEngine(RulePreset.GUANGDONG_ZUOPAI.toConfig())
        // 2-shanten hand where ponging 7p keeps shanten 2->2 -> should recommend Pong (可博补杠)!
        val nonTenpai = hand("中2m2469s1236778p")
        val plan1 = eng.precomputeWaitHand(nonTenpai)!!
        val pong7p = plan1.pongs.getValue(Tile.CODE_TO_IDX.getValue("7p"))
        assertTrue("Expected non-tenpai 7p pong to be recommended, got ${pong7p.reason}", pong7p.recommend)

        // Already tenpai hand (55m pair in 45567m444s66p, M=1) -> ponging 6p breaks tenpai or isn't better -> Pass!
        val tenpai = hand("45567m444s66p")
        val plan2 = eng.precomputeWaitHand(tenpai)!!
        val pong5m = plan2.pongs.getValue(Tile.CODE_TO_IDX.getValue("5m"))
        assertFalse("Expected already-tenpai 5m pong to pass, got ${pong5m.reason}", pong5m.recommend)
    }
}
