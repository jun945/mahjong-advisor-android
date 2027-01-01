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
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.mahjongadvisor.app.engine.MahjongEngine
import com.mahjongadvisor.app.engine.PrecomputedPlan
import com.mahjongadvisor.app.engine.RuleConfig
import com.mahjongadvisor.app.engine.Tile
import com.mahjongadvisor.app.overlay.FloatingHudManager
import com.mahjongadvisor.app.tts.VoiceAnnouncer
import com.mahjongadvisor.app.ui.MainActivity
import com.mahjongadvisor.app.vision.MahjongVision
import com.mahjongadvisor.app.vision.RecognizedTile
import com.mahjongadvisor.app.vision.TileTemplateStore
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Root-free Foreground Service using official Android MediaProjection + VirtualDisplay + ImageReader.
 * Captures frames directly in memory (~20ms, zero PNG disk writes), runs on-device Vision + MahjongEngine,
 * precomputes all 34 next draws during waiting turns, and drives FloatingHudManager + Native TTS.
 */
class ScreenCaptureService : Service() {

    companion object {
        const val ACTION_START = "com.mahjongadvisor.app.ACTION_START"
        const val ACTION_STOP = "com.mahjongadvisor.app.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        private const val CHANNEL_ID = "mahjong_advisor_capture"
        private const val NOTIF_ID = 1001
        private const val FRAME_INTERVAL_MS = 280L
    }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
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
        AdvisorRuntime.onReplayVoice = { announcer.replay() }
        AdvisorRuntime.onStopService = { stopSelf() }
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
                status = "正在实时看牌",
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
        // Scale down only if ultra-high-res (>1920px wide) to keep memory & CPU super light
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
            AdvisorRuntime.updateState { it.copy(voiceEnabled = cfg.voiceEnabled) }
            hud.update(AdvisorRuntime.state.value)
            precompGen.incrementAndGet()
            precompPlan = null
            lastTenpaiWaits = null
        }
    }

    private fun processBitmapFrame(bmp: Bitmap) {
        refreshEngineIfConfigChanged()
        val cfg = lastConfig

        // Fast skip if pixels haven't changed (idle battery saver)
        val sig = vision.quickFrameSignature(bmp)
        if (sig == lastFrameSig) return
        lastFrameSig = sig

        val t0 = System.currentTimeMillis()
        val (tiles, meta) = vision.recognizeFrame(bmp, cfg.wildTile)
        val visMs = System.currentTimeMillis() - t0
        val tileIds = tiles.map { it.tileIdx }

        // On waiting turns (n % 3 == 1), scan 4 rivers + own melds so dead tiles are deducted
        if (tiles.isNotEmpty() && tiles.size % 3 == 1) {
            val scan = vision.detectTableTiles(bmp, meta, tiles.map { it.box }, cfg.wildTile)
            latestSeenCounts = scan.seenCounts
            latestMyMelds = scan.myMelds
        }

        val t1 = System.currentTimeMillis()
        val advice = if (tiles.isNotEmpty()) {
            engine.analyze(tileIds, precomp = precompPlan, seen = latestSeenCounts, myMelds = latestMyMelds)
        } else null
        val engMs = System.currentTimeMillis() - t1

        var promptUi: PromptAlertUi? = null
        if (advice != null && advice.ok && advice.mode == "wait") {
            launchBackgroundPrecompute(tileIds, latestSeenCounts.copyOf(), latestMyMelds.copyOf())
            val pairIds = tileIds.filter { it != cfg.wildTile }.groupingBy { it }.eachCount().filterValues { it >= 2 }.keys.toList()
            val prompt = vision.detectActionPrompt(bmp, meta, pairIds, cfg.wildTile)
            if (prompt.active) {
                val pc = precompPlan
                val pongs = pc?.pongs ?: emptyMap()
                val kongs = pc?.kongs ?: emptyMap()
                val target = prompt.targetIdx
                promptUi = when {
                    target >= 0 && target in kongs -> kongs.getValue(target).let {
                        PromptAlertUi(true, it.recommend, it.action, it.reason, it.discardCode, it.speak)
                    }
                    target >= 0 && target in pongs -> pongs.getValue(target).let {
                        PromptAlertUi(true, it.recommend, it.action, it.reason, it.discardCode, it.speak)
                    }
                    advice.shanten == 0 && (advice.hasFan || !cfg.chickenHandSelfDrawOnly) ->
                        PromptAlertUi(true, true, "可吃胡！直接胡！", advice.fanTypes.joinToString("/"), "", "吃胡！快胡牌！")
                    else -> {
                        val recs = (kongs.values + pongs.values).filter { it.recommend }
                        if (recs.isNotEmpty()) {
                            PromptAlertUi(true, true, recs.take(2).joinToString(" 或 ") { it.action }, "检测到碰/杠提示", recs.first().discardCode, recs.first().speak)
                        } else {
                            PromptAlertUi(true, false, "过（不要碰/杠）", "当前碰杠不划算", "", "过，不要碰")
                        }
                    }
                }
            }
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
                visionMs = visMs,
                engineMs = engMs,
                templatesCount = templateStore.entries.size,
                activeProfile = templateStore.activeProfile,
                seenTotal = latestSeenCounts.sum(),
                deadTiles = deadList,
                tiles = tiles,
                advice = advice,
                promptAlert = promptUi,
                lastSpoken = if (spokenNow.isNotBlank()) spokenNow else prev.lastSpoken
            )
        }
        hud.update(AdvisorRuntime.state.value)
        AdvisorRuntime.recycleTiles(oldTiles)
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

            // Proactive pre-turn voice (before it's even your turn!)
            val guide = plan.guide
            val stNow = AdvisorRuntime.state.value
            if (cfg.proactivePreTurnVoice && guide != null && guide.speak.isNotBlank() &&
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
                lastFrameSig = 0L // Force re-recognition on next frame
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
        AdvisorRuntime.updateState { it.copy(running = false, status = "已停止", tiles = emptyList(), promptAlert = null) }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
