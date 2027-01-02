package com.mahjongadvisor.app.capture

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.mahjongadvisor.app.autoplay.AutoPlayAccessibilityService
import com.mahjongadvisor.app.engine.MahjongEngine
import com.mahjongadvisor.app.engine.PrecomputedPlan
import com.mahjongadvisor.app.engine.RuleConfig
import com.mahjongadvisor.app.engine.Tile
import com.mahjongadvisor.app.overlay.FloatingHudManager
import com.mahjongadvisor.app.tts.VoiceAnnouncer
import com.mahjongadvisor.app.ui.MainActivity
import com.mahjongadvisor.app.vision.ActionButtonType
import com.mahjongadvisor.app.vision.ActionPromptResult
import com.mahjongadvisor.app.vision.MahjongVision
import com.mahjongadvisor.app.vision.RecognizedTile
import com.mahjongadvisor.app.vision.TileTemplateStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min

/**
 * Root-free Foreground Service using official Android MediaProjection + VirtualDisplay + ImageReader.
 * Captures frames directly in memory (~20ms, zero PNG disk writes), runs on-device Vision + MahjongEngine,
 * detects screen occlusion, tracks round-persistent discards/melds, precomputes all 34 next draws,
 * and drives FloatingHudManager + Native TTS + optional opt-in Accessibility Auto-Play.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.mahjongadvisor.app.ACTION_START"
        const val ACTION_STOP = "com.mahjongadvisor.app.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "mahjong_advisor_capture"
        private const val NOTIF_ID = 1001
        private const val FRAME_INTERVAL_MS = 260L
        private const val AUTO_PLAY_COOLDOWN_MS = 1350L
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val precompExec = Executors.newSingleThreadExecutor()

    private lateinit var templateStore: TileTemplateStore
    private lateinit var vision: MahjongVision
    private lateinit var announcer: VoiceAnnouncer
    private lateinit var hud: FloatingHudManager

    @Volatile
    private var engine: MahjongEngine = MahjongEngine(AdvisorRuntime.config.value)
    @Volatile
    private var lastConfig: RuleConfig = AdvisorRuntime.config.value
    @Volatile
    private var lastFrameMs: Long = 0L
    @Volatile
    private var lastFrameSig: Long = 0L

    @Volatile
    private var latestSeenCounts: IntArray = IntArray(Tile.COUNT)
    @Volatile
    private var latestMyMelds: IntArray = intArrayOf()
    @Volatile
    private var precompPlan: PrecomputedPlan? = null
    private val precompGen = AtomicInteger(0)

    private var lastSpokenTurnKey: String = ""
    private var lastSpokenPreKey: String = ""
    private var lastTenpaiWaits: List<String>? = null
    private var latestTiles: List<RecognizedTile> = emptyList()

    // Auto-play stability & cooldown state
    private var pendingAutoKey: String = ""
    private var pendingAutoFrames: Int = 0
    private var lastExecutedAutoKey: String = ""
    private var lastAutoClickMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        templateStore = TileTemplateStore(this)
        vision = MahjongVision(templateStore)
        announcer = VoiceAnnouncer(this) { _, msg ->
            AdvisorRuntime.updateState { it.copy(ttsStatus = msg) }
        }
        announcer.enabled = AdvisorRuntime.config.value.voiceEnabled
        announcer.speechRate = AdvisorRuntime.config.value.speechRate
        hud = FloatingHudManager(this)

        AdvisorRuntime.onLearnTile = { handIdx, realTileIdx -> handleLearnTile(handIdx, realTileIdx) }
        AdvisorRuntime.onToggleVoice = {
            val next = !announcer.enabled
            announcer.enabled = next
            AdvisorRuntime.updateConfig(AdvisorRuntime.config.value.copy(voiceEnabled = next))
            if (next) announcer.speak("语音播报已开启", force = true)
            else announcer.stopSpeaking()
            AdvisorRuntime.updateState { it.copy(voiceEnabled = next) }
            hud.update(AdvisorRuntime.state.value)
        }
        AdvisorRuntime.onToggleAutoPlay = { toggleAutoPlay() }
        AdvisorRuntime.onReplayVoice = { announcer.replay() }
        AdvisorRuntime.onStopService = { stopSelf() }
    }

    private fun toggleAutoPlay() {
        val cur = AdvisorRuntime.config.value
        val next = !cur.autoPlayEnabled
        if (next && !AutoPlayAccessibilityService.isConnected) {
            mainHandler.post {
                Toast.makeText(this, "请先在无障碍设置中开启「麻将实时助手 · 自动打牌」", Toast.LENGTH_LONG).show()
                runCatching {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
            }
            AdvisorRuntime.updateState {
                it.copy(
                    autoPlayEnabled = false,
                    accessibilityReady = false,
                    autoPlayStatus = "请先开启无障碍权限"
                )
            }
            hud.update(AdvisorRuntime.state.value)
            return
        }
        AdvisorRuntime.updateConfig(cur.copy(autoPlayEnabled = next))
        pendingAutoKey = ""
        pendingAutoFrames = 0
        lastExecutedAutoKey = ""
        AdvisorRuntime.updateState {
            it.copy(
                autoPlayEnabled = next,
                accessibilityReady = AutoPlayAccessibilityService.isConnected,
                autoPlayStatus = if (next) "自动打牌已开启" else "自动打牌已关闭"
            )
        }
        if (next) announcer.speak("自动打牌已开启", force = true)
        else announcer.speak("自动打牌已关闭", force = true)
        hud.update(AdvisorRuntime.state.value)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED) ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundNotification()
        startCapturePipeline(resultCode, data)
        hud.show()
        AdvisorRuntime.updateState {
            it.copy(
                running = true,
                voiceEnabled = announcer.enabled,
                autoPlayEnabled = AdvisorRuntime.config.value.autoPlayEnabled,
                accessibilityReady = AutoPlayAccessibilityService.isConnected,
                status = "正在实时看牌",
                occluded = false,
                occludedReason = "",
                templatesCount = templateStore.entries.size,
                activeProfile = templateStore.activeProfile
            )
        }
        hud.update(AdvisorRuntime.state.value)
        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(CHANNEL_ID, "麻将实时看牌服务", NotificationManager.IMPORTANCE_LOW)
        nm.createNotificationChannel(ch)

        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this, 1, Intent(this, ScreenCaptureService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("麻将实时助手运行中")
            .setContentText("免Root本地内存识别 · 点击返回设置或停止")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止运行", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startCapturePipeline(resultCode: Int, data: Intent) {
        stopCapturePipeline()
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = mgr.getMediaProjection(resultCode, data) ?: run { stopSelf(); return }
        mediaProjection = mp

        val metrics = resources.displayMetrics
        val rawW = metrics.widthPixels
        val rawH = metrics.heightPixels
        val scale = if (maxOf(rawW, rawH) > 1920) 1920f / maxOf(rawW, rawH) else 1f
        val capW = (rawW * scale).toInt().coerceAtLeast(320)
        val capH = (rawH * scale).toInt().coerceAtLeast(320)

        workerThread = HandlerThread("MahjongVisionWorker").apply { start() }
        workerHandler = Handler(workerThread!!.looper)

        mp.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, workerHandler)

        val reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        imageReader = reader
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            val now = System.currentTimeMillis()
            if (now - lastFrameMs < FRAME_INTERVAL_MS) {
                img.close()
                return@setOnImageAvailableListener
            }
            lastFrameMs = now
            try {
                val plane = img.planes[0]
                val rowStride = plane.rowStride
                val pixelStride = plane.pixelStride
                val rowPadding = rowStride - pixelStride * img.width
                val fullBmp = Bitmap.createBitmap(img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888)
                fullBmp.copyPixelsFromBuffer(plane.buffer)
                val bmp = if (rowPadding == 0) fullBmp else {
                    val cropped = Bitmap.createBitmap(fullBmp, 0, 0, img.width, img.height)
                    fullBmp.recycle()
                    cropped
                }
                img.close()
                processBitmapFrame(bmp)
                bmp.recycle()
            } catch (_: Throwable) {
                runCatching { img.close() }
            }
        }, workerHandler)

        virtualDisplay = mp.createVirtualDisplay(
            "MahjongAdvisorCapture",
            capW,
            capH,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            workerHandler
        )
    }

    private fun refreshEngineIfConfigChanged() {
        val cfg = AdvisorRuntime.config.value
        if (cfg != lastConfig) {
            lastConfig = cfg
            engine = MahjongEngine(cfg)
            announcer.enabled = cfg.voiceEnabled
            announcer.speechRate = cfg.speechRate
            AdvisorRuntime.updateState {
                it.copy(
                    voiceEnabled = cfg.voiceEnabled,
                    autoPlayEnabled = cfg.autoPlayEnabled,
                    accessibilityReady = AutoPlayAccessibilityService.isConnected
                )
            }
            hud.update(AdvisorRuntime.state.value)
            precompGen.incrementAndGet()
            precompPlan = null
            lastTenpaiWaits = null
        }
    }

    private fun processBitmapFrame(bmp: Bitmap) {
        refreshEngineIfConfigChanged()
        val cfg = lastConfig

        // Fast skip if pixels haven't changed (NEVER skip when auto-play has a pending/post-pong/discard turn!)
        val sig = vision.quickFrameSignature(bmp)
        val nowMs = System.currentTimeMillis()
        val keepAutoAlive = cfg.autoPlayEnabled && AutoPlayAccessibilityService.isConnected &&
            (pendingAutoFrames > 0 || (nowMs - lastAutoClickMs < 4000L) || latestTiles.size % 3 == 2 || latestTiles.isEmpty())
        if (sig == lastFrameSig && !keepAutoAlive) return
        lastFrameSig = sig

        val t0 = System.currentTimeMillis()
        val (tiles, meta) = vision.recognizeFrame(bmp, cfg.wildTile)
        val visMs = System.currentTimeMillis() - t0

        // OCCLUSION GUARD: Immediately notify HUD "屏幕被遮挡", suppress voice & auto-play, never hallucinate!
        if (meta.occluded) {
            pendingAutoKey = ""
            pendingAutoFrames = 0
            AdvisorRuntime.updateState { prev ->
                prev.copy(
                    status = "屏幕被遮挡",
                    occluded = true,
                    occludedReason = meta.occludedReason.ifBlank { "手牌或牌桌被遮挡" },
                    visionMs = visMs,
                    promptAlert = null,
                    accessibilityReady = AutoPlayAccessibilityService.isConnected
                )
            }
            hud.update(AdvisorRuntime.state.value)
            return
        }

        val tileIds = tiles.map { it.tileIdx }

        // On waiting turns (n % 3 == 1), scan all 4 rivers + own & opponent melds with round-persistent memory
        if (tiles.isNotEmpty() && tiles.size % 3 == 1) {
            val scan = vision.detectTableTiles(bmp, meta, tiles.map { it.box }, cfg.wildTile)
            val prevTotal = latestSeenCounts.sum()
            val isNewRound = (scan.totalSeen <= 4 && prevTotal >= 10) ||
                (scan.myMelds.isEmpty() && latestMyMelds.isNotEmpty() && tiles.size >= 13)
            if (isNewRound) {
                latestSeenCounts = scan.seenCounts
                latestMyMelds = scan.myMelds
                lastTenpaiWaits = null
                lastExecutedAutoKey = ""
            } else {
                val merged = latestSeenCounts.copyOf()
                for (i in 0 until Tile.COUNT) {
                    merged[i] = min(4, max(merged[i], scan.seenCounts[i]))
                }
                latestSeenCounts = merged
                if (scan.myMelds.size >= meta.detectedOwnMelds || scan.myMelds.size > latestMyMelds.size) {
                    latestMyMelds = scan.myMelds
                }
            }
        }

        val t1 = System.currentTimeMillis()
        var advice = if (tiles.isNotEmpty()) {
            engine.analyze(tileIds, precomp = precompPlan, seen = latestSeenCounts, myMelds = latestMyMelds)
        } else null
        val engMs = System.currentTimeMillis() - t1

        val handCounts = IntArray(Tile.COUNT)
        for (id in tileIds) if (id in 0 until Tile.COUNT) handCounts[id]++

        var promptUi: PromptAlertUi? = null
        var promptResult: ActionPromptResult? = null
        if (advice != null && advice.ok && advice.mode == "wait") {
            launchBackgroundPrecompute(tileIds, latestSeenCounts.copyOf(), latestMyMelds.copyOf())
            val pairIds = tileIds.filter { it != cfg.wildTile }.groupingBy { it }.eachCount().filterValues { it >= 2 }.keys.toMutableList()
            if (advice.shanten == 0) {
                for (w in advice.waits) {
                    val clean = w.replace("(绝)", "")
                    val idx = Tile.NAMES.indexOf(clean)
                    if (idx >= 0 && idx != cfg.wildTile && idx !in pairIds) pairIds.add(idx)
                }
            }
            val prompt = vision.detectActionPrompt(bmp, meta, handCounts, pairIds, cfg.wildTile, isOwnTurn = false)
            promptResult = prompt
            if (prompt.active) {
                val pc = precompPlan
                val pongs = pc?.pongs ?: emptyMap()
                val kongs = pc?.kongs ?: emptyMap()
                val target = prompt.targetIdx
                promptUi = when {
                    prompt.hasHu && advice.shanten == 0 && (advice.hasFan || !cfg.chickenHandSelfDrawOnly) ->
                        PromptAlertUi(
                            active = true,
                            recommend = true,
                            action = "可吃胡！直接胡！",
                            reason = advice.fanTypes.joinToString("/").ifBlank { "可胡牌" },
                            speak = "吃胡！快胡牌！",
                            recommendedButton = "hu"
                        )
                    prompt.hasKong && target >= 0 && target in kongs -> kongs.getValue(target).let {
                        PromptAlertUi(true, it.recommend, it.action, it.reason, it.discardCode, it.speak, if (it.recommend) "kong" else "pass")
                    }
                    prompt.hasPong && target >= 0 && target in pongs -> pongs.getValue(target).let {
                        PromptAlertUi(true, it.recommend, it.action, it.reason, it.discardCode, it.speak, if (it.recommend) "pong" else "pass")
                    }
                    target >= 0 && target in kongs && prompt.hasPong -> pongs[target]?.let {
                        PromptAlertUi(true, it.recommend, it.action, it.reason, it.discardCode, it.speak, if (it.recommend) "pong" else "pass")
                    } ?: PromptAlertUi(true, false, "过（不碰 ${Tile.NAMES[target]}）", "当前碰不划算", "", "过，不碰", "pass")
                    else -> {
                        // Fallback when pointer target couldn't be matched: strictly respect which buttons are ACTUALLY visible!
                        val pool = buildList {
                            if (prompt.hasKong) addAll(kongs.values)
                            if (prompt.hasPong) addAll(pongs.values)
                        }
                        val recs = pool.filter { it.recommend }
                        if (recs.isNotEmpty()) {
                            val first = recs.first()
                            PromptAlertUi(
                                active = true,
                                recommend = true,
                                action = recs.take(2).joinToString(" 或 ") { it.action },
                                reason = "检测到${if (prompt.hasKong) "碰/杠" else "碰"}按钮",
                                discardCode = first.discardCode,
                                speak = first.speak,
                                recommendedButton = if (first.type == "kong" && prompt.hasKong) "kong" else "pong"
                            )
                        } else {
                            PromptAlertUi(true, false, "过（不要碰/杠）", "当前碰杠不划算", "", "过，不要碰", "pass")
                        }
                    }
                }
            }
        } else if (advice != null && advice.ok && (advice.mode == "win" || advice.ankong != null)) {
            // Detect on-screen 胡 / 暗杠 / 补杠 buttons on own turn!
            promptResult = vision.detectActionPrompt(bmp, meta, handCounts, emptyList(), cfg.wildTile, isOwnTurn = true)
            // CRITICAL FIX: Right after Pong, you have n%3==2 tiles and MUST discard even if wild cards
            // could form a winning hand! If there is NO "胡" button on screen, fall back to discard mode!
            if (advice.mode == "win" && promptResult.active.not()) {
                advice = engine.analyzeDiscardOnly(tileIds, seen = latestSeenCounts, myMelds = latestMyMelds)
                if (advice.ankong != null) {
                    promptResult = vision.detectActionPrompt(bmp, meta, handCounts, emptyList(), cfg.wildTile, isOwnTurn = true)
                }
            }
        }

        // Optional Opt-In Auto-Play Execution (including settlement "下一局" auto-tap!)
        var autoStatusMsg = ""
        if (cfg.autoPlayEnabled && AutoPlayAccessibilityService.isConnected) {
            if (advice != null && advice.ok) {
                autoStatusMsg = maybeExecuteAutoPlay(bmp, tiles, advice, promptUi, promptResult)
            } else if (meta.status == "no_table") {
                val nextRect = vision.detectNextRoundButton(bmp)
                if (nextRect != null) {
                    autoStatusMsg = maybeTapNextRound(bmp, nextRect)
                } else {
                    pendingAutoKey = ""
                    pendingAutoFrames = 0
                }
            }
        } else {
            pendingAutoKey = ""
            pendingAutoFrames = 0
        }

        // Voice announcement (with quiet-tenpai + duplicate suppression)
        var spokenNow = ""
        if (promptUi != null && promptUi.active && promptUi.speak.isNotBlank()) {
            val key = "prompt:${tileIds}:${promptUi.action}"
            if (key != lastSpokenTurnKey) {
                lastSpokenTurnKey = key
                spokenNow = promptUi.speak
                announcer.speak(spokenNow)
            }
        } else if (advice != null && advice.ok && advice.speak.isNotBlank()) {
            val key = "turn:${tileIds}"
            if (key != lastSpokenTurnKey) {
                lastSpokenTurnKey = key
                var toSpeak = advice.speak
                if (cfg.quietTenpaiMode && advice.mode == "discard" && advice.shanten == 0 && advice.ankong == null) {
                    val curW = advice.waits.sorted()
                    if (curW.isNotEmpty() && curW == lastTenpaiWaits) {
                        advice.candidates.firstOrNull()?.let { toSpeak = "打${it.speakName}" }
                    } else if (curW.isNotEmpty()) {
                        lastTenpaiWaits = curW
                    }
                } else if (advice.mode == "discard" && advice.shanten > 0) {
                    lastTenpaiWaits = null
                }
                spokenNow = toSpeak
                announcer.speak(spokenNow)
            }
        } else if (advice != null && advice.mode == "wait") {
            lastSpokenTurnKey = ""
            if (advice.shanten > 0) lastTenpaiWaits = null
        }

        val deadList = buildDeadTileTags(tileIds, latestSeenCounts)
        val oldTiles = latestTiles
        latestTiles = tiles

        AdvisorRuntime.updateState { prev ->
            prev.copy(
                status = meta.status,
                occluded = false,
                occludedReason = "",
                visionMs = visMs,
                engineMs = engMs,
                templatesCount = templateStore.entries.size,
                activeProfile = templateStore.activeProfile,
                seenTotal = latestSeenCounts.sum(),
                deadTiles = deadList,
                tiles = tiles,
                advice = advice,
                promptAlert = promptUi,
                accessibilityReady = AutoPlayAccessibilityService.isConnected,
                autoPlayStatus = if (autoStatusMsg.isNotBlank()) autoStatusMsg else prev.autoPlayStatus,
                lastSpoken = if (spokenNow.isNotBlank()) spokenNow else prev.lastSpoken
            )
        }
        hud.update(AdvisorRuntime.state.value)
        AdvisorRuntime.recycleTiles(oldTiles)
    }

    private fun maybeExecuteAutoPlay(
        bmp: Bitmap,
        tiles: List<RecognizedTile>,
        advice: com.mahjongadvisor.app.engine.AdviceResult,
        promptUi: PromptAlertUi?,
        promptResult: ActionPromptResult?
    ): String {
        val svc = AutoPlayAccessibilityService.instance ?: return "无障碍未连接"
        val metrics = resources.displayMetrics
        val scaleX = metrics.widthPixels.toFloat() / max(1, bmp.width)
        val scaleY = metrics.heightPixels.toFloat() / max(1, bmp.height)

        var key = ""
        var label = ""
        var tapRect: Rect? = null
        var useDoubleTap = false

        when {
            // 1. Wait-turn action prompt (胡 / 杠 / 碰 / 过)
            promptUi != null && promptUi.active && promptResult != null && promptResult.active -> {
                val btnType = when (promptUi.recommendedButton) {
                    "hu" -> ActionButtonType.HU
                    "kong" -> ActionButtonType.KONG
                    "pong" -> ActionButtonType.PONG
                    else -> ActionButtonType.PASS
                }
                tapRect = promptResult.rectOf(btnType) ?: promptResult.rectOf(ActionButtonType.PASS)
                key = "ap:prompt:${tiles.map { it.tileIdx }}:${promptUi.recommendedButton}"
                label = "自动点${when (btnType) { ActionButtonType.HU -> "胡"; ActionButtonType.KONG -> "杠"; ActionButtonType.PONG -> "碰"; else -> "过" }}"
            }
            // 2. Own turn 自摸胡
            advice.mode == "win" && promptResult != null && promptResult.active -> {
                tapRect = promptResult.rectOf(ActionButtonType.HU)
                    ?: promptResult.buttons.firstOrNull { it.type != ActionButtonType.PASS }?.rect
                key = "ap:win:${tiles.map { it.tileIdx }}"
                label = "自动点自摸胡"
            }
            // 3. Own turn 暗杠
            advice.mode == "discard" && advice.ankong != null && promptResult != null && promptResult.active -> {
                tapRect = promptResult.rectOf(ActionButtonType.KONG)
                    ?: promptResult.buttons.firstOrNull { it.type != ActionButtonType.PASS }?.rect
                key = "ap:ankong:${tiles.map { it.tileIdx }}:${advice.ankong.code}"
                label = "自动点暗杠 ${advice.ankong.name}"
            }
            // 4. Own turn 出牌 (double-tap target tile in hand)
            advice.mode == "discard" && advice.ankong == null && advice.bestCode.isNotEmpty() -> {
                val targetTile = tiles.lastOrNull { it.code == advice.bestCode }
                if (targetTile != null && targetTile.score >= 0.58f) {
                    tapRect = targetTile.box
                    useDoubleTap = true
                    key = "ap:discard:${tiles.map { it.tileIdx }}:${advice.bestCode}"
                    label = "自动出牌 ${targetTile.name}"
                }
            }
        }

        val rect = tapRect ?: run {
            pendingAutoKey = ""
            pendingAutoFrames = 0
            return ""
        }

        if (key == lastExecutedAutoKey) return ""

        // 2-frame consistency gate to avoid mis-clicks during dealing/slide animations
        if (key == pendingAutoKey) {
            pendingAutoFrames++
        } else {
            pendingAutoKey = key
            pendingAutoFrames = 1
            return "🤖 确认中：$label"
        }

        val now = System.currentTimeMillis()
        if (pendingAutoFrames < 2 || now - lastAutoClickMs < AUTO_PLAY_COOLDOWN_MS) {
            return "🤖 准备：$label"
        }

        val px = rect.exactCenterX() * scaleX
        val py = rect.exactCenterY() * scaleY
        lastAutoClickMs = now
        lastExecutedAutoKey = key
        pendingAutoKey = ""
        pendingAutoFrames = 0

        if (useDoubleTap) {
            svc.doubleTap(px, py)
        } else {
            svc.tap(px, py)
        }
        return "🤖 已执行：$label"
    }

    private fun maybeTapNextRound(bmp: Bitmap, nextRect: Rect): String {
        val svc = AutoPlayAccessibilityService.instance ?: return ""
        val key = "ap:next_round"
        if (key == pendingAutoKey) {
            pendingAutoFrames++
        } else {
            pendingAutoKey = key
            pendingAutoFrames = 1
            return "🤖 准备：点下一局"
        }
        val now = System.currentTimeMillis()
        if (pendingAutoFrames < 2 || now - lastAutoClickMs < 2500L) {
            return "🤖 准备：点下一局"
        }
        val metrics = resources.displayMetrics
        val scaleX = metrics.widthPixels.toFloat() / max(1, bmp.width)
        val scaleY = metrics.heightPixels.toFloat() / max(1, bmp.height)
        lastAutoClickMs = now
        pendingAutoKey = ""
        pendingAutoFrames = 0
        lastExecutedAutoKey = ""
        svc.tap(nextRect.exactCenterX() * scaleX, nextRect.exactCenterY() * scaleY)
        return "🤖 已执行：自动点下一局"
    }

    private fun launchBackgroundPrecompute(tileIds: List<Int>, seen: IntArray, myMelds: IntArray) {
        val sorted = tileIds.sorted()
        val cur = precompPlan
        if (cur != null && cur.handSig == sorted) return
        val myGen = precompGen.incrementAndGet()
        val cfg = lastConfig

        precompExec.execute {
            val plan = engine.precomputeWaitHand(tileIds, seen, myMelds) { myGen != precompGen.get() } ?: return@execute
            if (myGen != precompGen.get()) return@execute
            precompPlan = plan

            val pongList = plan.pongs.values.sortedWith(compareBy<com.mahjongadvisor.app.engine.PongKongPlan> { !it.recommend }.thenBy { it.shantenAfter })
            val kongList = plan.kongs.values.sortedWith(compareBy<com.mahjongadvisor.app.engine.PongKongPlan> { !it.recommend }.thenBy { it.shantenAfter })
            AdvisorRuntime.updateState { prev ->
                prev.copy(preGuide = plan.guide, pongPlans = pongList, kongPlans = kongList)
            }
            hud.update(AdvisorRuntime.state.value)

            val guide = plan.guide
            val stNow = AdvisorRuntime.state.value
            if (cfg.proactivePreTurnVoice && !stNow.occluded && guide != null && guide.speak.isNotBlank() &&
                stNow.advice?.mode == "wait" && stNow.promptAlert?.active != true
            ) {
                val advNow = stNow.advice
                var allowSpeak = true
                if (cfg.quietTenpaiMode && advNow.shanten == 0) {
                    val curW = advNow.waits.sorted()
                    if (curW.isNotEmpty() && curW == lastTenpaiWaits) {
                        allowSpeak = false
                    } else if (curW.isNotEmpty()) {
                        lastTenpaiWaits = curW
                    }
                }
                val preKey = "pre:$sorted:${guide.action}"
                if (allowSpeak && preKey != lastSpokenPreKey) {
                    lastSpokenPreKey = preKey
                    announcer.speak(guide.speak)
                }
            }
        }
    }

    private fun handleLearnTile(handIdx: Int, realTileIdx: Int) {
        workerHandler?.post {
            val target = latestTiles.getOrNull(handIdx) ?: return@post
            if (target.crop.isRecycled) return@post
            if (templateStore.saveTemplate(realTileIdx, target.crop)) {
                lastFrameSig = 0L
                val updated = latestTiles.map {
                    if (it.index == handIdx) it.copy(tileIdx = realTileIdx, code = Tile.CODES[realTileIdx], name = Tile.NAMES[realTileIdx], score = 1f, source = "template")
                    else it
                }
                latestTiles = updated
                val ids = updated.map { it.tileIdx }
                val adv = engine.analyze(ids, seen = latestSeenCounts, myMelds = latestMyMelds)
                AdvisorRuntime.updateState {
                    it.copy(templatesCount = templateStore.entries.size, tiles = updated, advice = adv)
                }
                hud.update(AdvisorRuntime.state.value)
                if (adv.ok && adv.speak.isNotBlank()) announcer.speak(adv.speak, force = true)
            }
        }
    }

    private fun buildDeadTileTags(handIds: List<Int>, seen: IntArray): List<String> {
        val hCounts = IntArray(Tile.COUNT)
        for (id in handIds) if (id in 0 until Tile.COUNT) hCounts[id]++
        val out = mutableListOf<String>()
        for (i in 0 until Tile.COUNT) {
            if (seen[i] >= 3 || (seen[i] >= 2 && seen[i] + hCounts[i] >= 4)) {
                out.add("${Tile.NAMES[i]}(${seen[i]}出)")
            }
        }
        return out.take(8)
    }

    private fun stopCapturePipeline() {
        runCatching { virtualDisplay?.release() }
        virtualDisplay = null
        runCatching { imageReader?.close() }
        imageReader = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
    }

    override fun onDestroy() {
        stopCapturePipeline()
        precompExec.shutdownNow()
        hud.hide()
        announcer.shutdown()
        AdvisorRuntime.recycleTiles(latestTiles)
        latestTiles = emptyList()
        AdvisorRuntime.updateState { it.copy(running = false, status = "已停止", occluded = false, tiles = emptyList(), promptAlert = null) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
