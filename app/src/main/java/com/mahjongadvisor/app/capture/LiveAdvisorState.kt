package com.mahjongadvisor.app.capture

import android.graphics.Bitmap
import com.mahjongadvisor.app.engine.AdviceResult
import com.mahjongadvisor.app.engine.PongKongPlan
import com.mahjongadvisor.app.engine.PreTurnGuide
import com.mahjongadvisor.app.engine.RuleConfig
import com.mahjongadvisor.app.vision.RecognizedTile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PromptAlertUi(
    val active: Boolean,
    val recommend: Boolean,
    val action: String,
    val reason: String,
    val discardCode: String = "",
    val speak: String = "",
    val recommendedButton: String = "" // "hu", "kong", "pong", "pass"
)

data class LiveAdvisorUiState(
    val running: Boolean = false,
    val voiceEnabled: Boolean = true,
    val autoPlayEnabled: Boolean = false,
    val accessibilityReady: Boolean = false,
    val autoPlayStatus: String = "",
    val ttsStatus: String = "中文语音就绪",
    val status: String = "未启动",
    val occluded: Boolean = false,
    val occludedReason: String = "",
    val visionMs: Long = 0L,
    val engineMs: Long = 0L,
    val templatesCount: Int = 0,
    val activeProfile: String = "tencent",
    val seenTotal: Int = 0,
    val deadTiles: List<String> = emptyList(),
    val tiles: List<RecognizedTile> = emptyList(),
    val advice: AdviceResult? = null,
    val preGuide: PreTurnGuide? = null,
    val pongPlans: List<PongKongPlan> = emptyList(),
    val kongPlans: List<PongKongPlan> = emptyList(),
    val promptAlert: PromptAlertUi? = null,
    val lastSpoken: String = ""
)

object AdvisorRuntime {
    private val _config = MutableStateFlow(RuleConfig())
    val config: StateFlow<RuleConfig> = _config.asStateFlow()

    private val _state = MutableStateFlow(LiveAdvisorUiState())
    val state: StateFlow<LiveAdvisorUiState> = _state.asStateFlow()

    @Volatile
    var onLearnTile: ((tileIndexInHand: Int, realTileIdx: Int) -> Unit)? = null

    @Volatile
    var onToggleVoice: (() -> Unit)? = null

    @Volatile
    var onToggleAutoPlay: (() -> Unit)? = null

    @Volatile
    var onReplayVoice: (() -> Unit)? = null

    @Volatile
    var onStopService: (() -> Unit)? = null

    fun updateConfig(newConfig: RuleConfig) {
        _config.value = newConfig
    }

    fun updateState(transform: (LiveAdvisorUiState) -> LiveAdvisorUiState) {
        _state.value = transform(_state.value)
    }

    fun recycleTiles(oldTiles: List<RecognizedTile>, keepSet: Set<Bitmap> = emptySet()) {
        for (t in oldTiles) {
            if (t.crop !in keepSet && !t.crop.isRecycled) {
                t.crop.recycle()
            }
        }
    }
}
