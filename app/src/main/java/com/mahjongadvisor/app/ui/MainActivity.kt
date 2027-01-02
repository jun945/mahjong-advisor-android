package com.mahjongadvisor.app.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.mahjongadvisor.app.autoplay.AutoPlayAccessibilityService
import com.mahjongadvisor.app.capture.AdvisorRuntime
import com.mahjongadvisor.app.capture.ScreenCaptureService
import com.mahjongadvisor.app.engine.MahjongEngine
import com.mahjongadvisor.app.engine.RulePreset
import com.mahjongadvisor.app.engine.Tile
import com.mahjongadvisor.app.tts.VoiceAnnouncer
import com.mahjongadvisor.app.vision.TileTemplateStore

class MainActivity : ComponentActivity() {

    private var previewAnnouncer: VoiceAnnouncer? = null

    private val projectionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == Activity.RESULT_OK && res.data != null) {
            val svc = Intent(this, ScreenCaptureService::class.java).apply {
                action = ScreenCaptureService.ACTION_START
                putExtra(ScreenCaptureService.EXTRA_RESULT_CODE, res.resultCode)
                putExtra(ScreenCaptureService.EXTRA_RESULT_DATA, res.data)
            }
            ContextCompat.startForegroundService(this, svc)
            Toast.makeText(this, "实时麻将助手已启动，切到游戏即可", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "需要录屏授权才能本地看牌", Toast.LENGTH_SHORT).show()
        }
    }

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* optional on API 33+ */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        val templateStore = TileTemplateStore(this)
        previewAnnouncer = VoiceAnnouncer(this) { _, msg ->
            AdvisorRuntime.updateState { it.copy(ttsStatus = msg) }
        }
        AdvisorRuntime.updateState {
            it.copy(
                templatesCount = templateStore.entries.size,
                activeProfile = templateStore.activeProfile,
                voiceEnabled = AdvisorRuntime.config.value.voiceEnabled,
                autoPlayEnabled = AdvisorRuntime.config.value.autoPlayEnabled,
                accessibilityReady = AutoPlayAccessibilityService.isConnected
            )
        }

        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF38BDF8),
                    secondary = Color(0xFF22C55E),
                    background = Color(0xFF0B1120),
                    surface = Color(0xFF131C31)
                )
            ) {
                MahjongAdvisorScreen(
                    onStartClick = { startAssistantFlow() },
                    onStopClick = { stopAssistant() },
                    onToggleVoice = {
                        if (AdvisorRuntime.state.value.running) {
                            AdvisorRuntime.onToggleVoice?.invoke()
                        } else {
                            val next = !AdvisorRuntime.config.value.voiceEnabled
                            AdvisorRuntime.updateConfig(AdvisorRuntime.config.value.copy(voiceEnabled = next))
                            AdvisorRuntime.updateState { it.copy(voiceEnabled = next) }
                            if (next) {
                                previewAnnouncer?.enabled = true
                                previewAnnouncer?.speak("声音播报已开启", force = true)
                            } else {
                                previewAnnouncer?.stopSpeaking()
                            }
                        }
                    },
                    onTestVoice = {
                        previewAnnouncer?.enabled = true
                        previewAnnouncer?.speechRate = AdvisorRuntime.config.value.speechRate
                        previewAnnouncer?.speak("语音测试正常，准备打二条，听三万六万红中", force = true)
                    },
                    onToggleAutoPlay = { handleToggleAutoPlay() },
                    onOpenAccessibility = { openAccessibilitySettings() },
                    onResetTemplates = {
                        templateStore.clearUserTemplates()
                        AdvisorRuntime.updateState { it.copy(templatesCount = templateStore.entries.size) }
                        Toast.makeText(this, "已恢复默认模板库", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        AdvisorRuntime.updateState {
            it.copy(
                accessibilityReady = AutoPlayAccessibilityService.isConnected,
                autoPlayEnabled = AdvisorRuntime.config.value.autoPlayEnabled && AutoPlayAccessibilityService.isConnected
            )
        }
        if (AdvisorRuntime.config.value.autoPlayEnabled && !AutoPlayAccessibilityService.isConnected) {
            AdvisorRuntime.updateConfig(AdvisorRuntime.config.value.copy(autoPlayEnabled = false))
        }
    }

    override fun onDestroy() {
        previewAnnouncer?.shutdown()
        previewAnnouncer = null
        super.onDestroy()
    }

    private fun handleToggleAutoPlay() {
        if (AdvisorRuntime.state.value.running) {
            AdvisorRuntime.onToggleAutoPlay?.invoke()
            return
        }
        val cur = AdvisorRuntime.config.value
        val next = !cur.autoPlayEnabled
        if (next && !AutoPlayAccessibilityService.isConnected) {
            Toast.makeText(this, "请先在系统无障碍中开启「麻将实时助手 · 自动打牌」", Toast.LENGTH_LONG).show()
            openAccessibilitySettings()
            return
        }
        AdvisorRuntime.updateConfig(cur.copy(autoPlayEnabled = next))
        AdvisorRuntime.updateState {
            it.copy(
                autoPlayEnabled = next,
                accessibilityReady = AutoPlayAccessibilityService.isConnected,
                autoPlayStatus = if (next) "自动打牌已开启" else "自动打牌已关闭"
            )
        }
    }

    private fun openAccessibilitySettings() {
        runCatching {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }.onFailure {
            Toast.makeText(this, "请在系统设置中手动打开无障碍服务", Toast.LENGTH_SHORT).show()
        }
    }

    private fun startAssistantFlow() {
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "请先开启「显示在其他应用上层」悬浮窗权限", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projectionLauncher.launch(mgr.createScreenCaptureIntent())
    }

    private fun stopAssistant() {
        startService(Intent(this, ScreenCaptureService::class.java).apply {
            action = ScreenCaptureService.ACTION_STOP
        })
    }
}

@Composable
private fun MahjongAdvisorScreen(
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    onToggleVoice: () -> Unit,
    onTestVoice: () -> Unit,
    onToggleAutoPlay: () -> Unit,
    onOpenAccessibility: () -> Unit,
    onResetTemplates: () -> Unit
) {
    val uiState by AdvisorRuntime.state.collectAsState()
    val config by AdvisorRuntime.config.collectAsState()
    var simInput by remember { mutableStateOf("中333m6m888m34s456p") }
    var simOutput by remember { mutableStateOf("") }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFF0B1120)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "麻将实时助手 v1.2",
                fontSize = 24.sp,
                fontWeight = FontWeight.Black,
                color = Color(0xFFF8FAFC)
            )
            Text(
                text = "免 Root · 遮挡识别 · 精确碰杠与四家活张 · 语音 + 可选自动打牌",
                fontSize = 12.sp,
                color = Color(0xFF94A3B8)
            )

            // Main Control Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131C31)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = if (uiState.running) "状态：运行中" else "状态：未启动",
                                fontWeight = FontWeight.Bold,
                                color = if (uiState.running) Color(0xFF4ADE80) else Color(0xFFCBD5E1),
                                fontSize = 15.sp
                            )
                            Text(
                                text = "模板 ${uiState.templatesCount}/34 · 桌牌 ${uiState.seenTotal}张 · 视${uiState.visionMs}ms",
                                color = Color(0xFF94A3B8),
                                fontSize = 12.sp
                            )
                        }
                        Button(
                            onClick = { if (uiState.running) onStopClick() else onStartClick() },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (uiState.running) Color(0xFFDC2626) else Color(0xFF0284C7)
                            ),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Text(
                                text = if (uiState.running) "停止运行" else "开始实时辅助",
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }

                    // Voice controls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onToggleVoice,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (config.voiceEnabled) Color(0xFF15803D) else Color(0xFF475569)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = if (config.voiceEnabled) "🔊 语音播报：开" else "🔇 语音播报：关",
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                        OutlinedButton(
                            onClick = onTestVoice,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text("测试发声", color = Color(0xFF7DD3FC))
                        }
                    }

                    // Auto-Play controls (Opt-in, OFF by default)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = onToggleAutoPlay,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (config.autoPlayEnabled && uiState.accessibilityReady) Color(0xFF15803D) else Color(0xFF334155)
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(
                                text = if (config.autoPlayEnabled && uiState.accessibilityReady) "🤖 自动打牌：开" else "🤖 自动打牌：关",
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                        OutlinedButton(
                            onClick = onOpenAccessibility,
                            shape = RoundedCornerShape(10.dp)
                        ) {
                            Text(
                                text = if (uiState.accessibilityReady) "无障碍已连" else "开启无障碍",
                                color = if (uiState.accessibilityReady) Color(0xFF4ADE80) else Color(0xFFFBBF24)
                            )
                        }
                    }
                    Text(
                        text = "语音：${uiState.ttsStatus} · 自动打牌需先开无障碍（悬浮窗 🤖/🔊 可随时一键开关，遮挡时自动暂停）",
                        fontSize = 11.sp,
                        color = Color(0xFF94A3B8)
                    )

                    if (uiState.running && uiState.occluded) {
                        HorizontalDivider(color = Color(0xFF23304D))
                        Text(
                            text = "⚠ 屏幕被遮挡（已暂停建议与点击）",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFFCD34D)
                        )
                        Text(
                            text = uiState.occludedReason,
                            fontSize = 12.sp,
                            color = Color(0xFFCBD5E1)
                        )
                    } else if (uiState.running && uiState.advice != null) {
                        HorizontalDivider(color = Color(0xFF23304D))
                        Text(
                            text = uiState.advice!!.action,
                            fontSize = 20.sp,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF7DD3FC)
                        )
                        Text(
                            text = uiState.advice!!.subtitle,
                            fontSize = 12.sp,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                }
            }

            // Rule Presets Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131C31)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("玩法规则预设", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                    for (preset in RulePreset.entries.filter { it != RulePreset.CUSTOM }) {
                        val selected = config.preset == preset
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    if (selected) Color(0xFF0F2942) else Color(0xFF0F172A),
                                    RoundedCornerShape(10.dp)
                                )
                                .border(
                                    1.dp,
                                    if (selected) Color(0xFF38BDF8) else Color(0xFF23304D),
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable {
                                    AdvisorRuntime.updateConfig(
                                        preset.toConfig().copy(
                                            voiceEnabled = config.voiceEnabled,
                                            autoPlayEnabled = config.autoPlayEnabled,
                                            preferPongWhenNotTenpai = config.preferPongWhenNotTenpai,
                                            protectPairs = config.protectPairs,
                                            avoidRepeatDraw = config.avoidRepeatDraw,
                                            proactivePreTurnVoice = config.proactivePreTurnVoice,
                                            quietTenpaiMode = config.quietTenpaiMode,
                                            speechRate = config.speechRate
                                        )
                                    )
                                }
                                .padding(10.dp)
                        ) {
                            Text(
                                preset.title,
                                fontWeight = FontWeight.Bold,
                                color = if (selected) Color(0xFF7DD3FC) else Color.White,
                                fontSize = 14.sp
                            )
                            Text(preset.desc, color = Color(0xFF94A3B8), fontSize = 11.sp)
                        }
                    }

                    HorizontalDivider(color = Color(0xFF23304D))
                    Text("策略与播报开关", fontWeight = FontWeight.Bold, fontSize = 13.sp, color = Color(0xFFCBD5E1))

                    SwitchRow("红中做鬼（赖子）", config.wildTile == Tile.ZHONG) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, wildTile = if (on) Tile.ZHONG else -1))
                    }
                    SwitchRow("鸡胡不能吃胡（只能自摸）", config.chickenHandSelfDrawOnly) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, chickenHandSelfDrawOnly = on))
                    }
                    SwitchRow("不轻易拆对（保对子碰杠/碰碰胡）", config.protectPairs) { on ->
                        AdvisorRuntime.updateConfig(config.copy(protectPairs = on))
                    }
                    SwitchRow("未听牌优先碰（锁刻可博补杠，已听牌另判）", config.preferPongWhenNotTenpai) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preferPongWhenNotTenpai = on))
                    }
                    SwitchRow("防回头牌（同向听优先打熟张/绝张）", config.avoidRepeatDraw) { on ->
                        AdvisorRuntime.updateConfig(config.copy(avoidRepeatDraw = on))
                    }
                    SwitchRow("允许七对 / 豪华七对", config.enableSevenPairs) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, enableSevenPairs = on))
                    }
                    SwitchRow("允许十三幺", config.enableThirteenOrphans) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, enableThirteenOrphans = on))
                    }
                    SwitchRow("大番期望优先（保豪华七对/清混一色）", config.preferBigFanEv) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, preferBigFanEv = on))
                    }
                    SwitchRow("四川定缺模式（必缺一门）", config.requireVoidSuit) { on ->
                        AdvisorRuntime.updateConfig(config.copy(preset = RulePreset.CUSTOM, requireVoidSuit = on))
                    }
                    SwitchRow("等待期提前播报下轮打法", config.proactivePreTurnVoice) { on ->
                        AdvisorRuntime.updateConfig(config.copy(proactivePreTurnVoice = on))
                    }
                    SwitchRow("已听牌免打扰（不重复念听口）", config.quietTenpaiMode) { on ->
                        AdvisorRuntime.updateConfig(config.copy(quietTenpaiMode = on))
                    }
                }
            }

            // Offline Hand Simulator Card
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131C31)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("离线手牌试算器（验证任意牌型）", fontWeight = FontWeight.Bold, fontSize = 15.sp, color = Color.White)
                    OutlinedTextField(
                        value = simInput,
                        onValueChange = { simInput = it },
                        label = { Text("如 中333m6m888m34s456p 或 中文牌名") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val ids = Tile.parseHandString(simInput)
                            val eng = MahjongEngine(config)
                            val res = eng.analyze(ids)
                            simOutput = buildString {
                                appendLine("识别 ${ids.size} 张: ${ids.joinToString(" ") { Tile.NAMES[it] }}")
                                appendLine("建议: ${res.action}")
                                if (res.subtitle.isNotBlank()) appendLine(res.subtitle)
                                if (res.fanText.isNotBlank()) appendLine("番型: ${res.fanText}")
                                if (res.candidates.size > 1) {
                                    appendLine("备选:")
                                    res.candidates.take(4).forEach { c ->
                                        appendLine("  打 ${c.name} → ${c.shanten}向听 进${c.ukeire}张 ${c.fanTypes.joinToString("/")}")
                                    }
                                }
                            }
                        }) { Text("立即计算") }
                        OutlinedButton(onClick = { simInput = "11m33m55s77p88p999s东" }) { Text("豪华七对") }
                        OutlinedButton(onClick = { simInput = "19m19s19p东南西北发白5m6p" }) { Text("十三幺") }
                    }
                    if (simOutput.isNotBlank()) {
                        Text(simOutput, color = Color(0xFF7DD3FC), fontSize = 12.sp)
                    }
                }
            }

            // Template management & Notice
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131C31)),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("牌面模板库（已内置 ${uiState.templatesCount}/34 张）", fontWeight = FontWeight.Bold, color = Color.White, fontSize = 14.sp)
                        TextButton(onClick = onResetTemplates) { Text("恢复默认") }
                    }
                    Text(
                        "适配其他麻将 App 或皮肤时，在悬浮窗展开卡片中点击识别不准的牌面，选择正确牌名即可永久保存该皮肤模板。\n" +
                            "合规说明：本工具全程本地离线运行、不上传屏幕图像；自动打牌默认关闭，仅限单机练习与好友娱乐房使用。",
                        fontSize = 11.sp,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        }
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, color = Color(0xFFE2E8F0), fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
