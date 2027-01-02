package com.mahjongadvisor.app.engine

enum class RulePreset(val title: String, val desc: String) {
    GUANGDONG_ZUOPAI("广东做牌（红中鬼）", "红中做鬼 · 可碰杠不可吃 · 鸡胡只自摸 · 十三幺/豪华七对/大三元"),
    GUANGDONG_TUIDAOHU("广东推倒胡（红中鬼）", "红中做鬼 · 可碰杠不可吃 · 鸡胡可吃胡 · 效率优先"),
    SICHUAN_XUEZHAN("四川血战（定缺）", "无鬼牌 · 必缺一门 · 可碰杠不可吃 · 仅万条筒"),
    STANDARD_GENERAL("通用国标 / 平胡", "无鬼牌 · 可吃碰杠 · 支持七对与十三幺"),
    CUSTOM("自定义规则", "自由组合鬼牌、吃碰杠与番型开关");

    fun toConfig(): RuleConfig = when (this) {
        GUANGDONG_ZUOPAI -> RuleConfig(
            preset = this,
            wildTile = Tile.ZHONG,
            allowChow = false,
            allowPongKong = true,
            chickenHandSelfDrawOnly = true,
            enableSevenPairs = true,
            enableThirteenOrphans = true,
            preferBigFanEv = true,
            requireVoidSuit = false
        )
        GUANGDONG_TUIDAOHU -> RuleConfig(
            preset = this,
            wildTile = Tile.ZHONG,
            allowChow = false,
            allowPongKong = true,
            chickenHandSelfDrawOnly = false,
            enableSevenPairs = true,
            enableThirteenOrphans = true,
            preferBigFanEv = false,
            requireVoidSuit = false
        )
        SICHUAN_XUEZHAN -> RuleConfig(
            preset = this,
            wildTile = -1,
            allowChow = false,
            allowPongKong = true,
            chickenHandSelfDrawOnly = false,
            enableSevenPairs = true,
            enableThirteenOrphans = false,
            preferBigFanEv = true,
            requireVoidSuit = true,
            voidSuit = -1
        )
        STANDARD_GENERAL -> RuleConfig(
            preset = this,
            wildTile = -1,
            allowChow = true,
            allowPongKong = true,
            chickenHandSelfDrawOnly = false,
            enableSevenPairs = true,
            enableThirteenOrphans = true,
            preferBigFanEv = false,
            requireVoidSuit = false
        )
        CUSTOM -> RuleConfig(preset = this)
    }
}

/**
 * Configurable ruleset supporting major Chinese Mahjong variants.
 * @param wildTile -1 for no wild card, or 0..33 (e.g. Tile.ZHONG = 31)
 * @param voidSuit For Sichuan Mahjong: -1 = auto-pick weakest suit, 0=万, 1=条, 2=筒
 */
data class RuleConfig(
    val preset: RulePreset = RulePreset.GUANGDONG_ZUOPAI,
    val wildTile: Int = Tile.ZHONG,
    val allowChow: Boolean = false,
    val allowPongKong: Boolean = true,
    val chickenHandSelfDrawOnly: Boolean = true,
    val enableSevenPairs: Boolean = true,
    val enableThirteenOrphans: Boolean = true,
    val preferBigFanEv: Boolean = true,
    val preferPongWhenNotTenpai: Boolean = true,
    val protectPairs: Boolean = true,
    val avoidRepeatDraw: Boolean = true,
    val requireVoidSuit: Boolean = false,
    val voidSuit: Int = -1,
    val voiceEnabled: Boolean = true,
    val autoPlayEnabled: Boolean = false,
    val proactivePreTurnVoice: Boolean = true,
    val quietTenpaiMode: Boolean = true,
    val speechRate: Float = 1.22f
)
