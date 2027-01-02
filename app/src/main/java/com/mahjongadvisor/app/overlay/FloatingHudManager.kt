package com.mahjongadvisor.app.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.mahjongadvisor.app.capture.AdvisorRuntime
import com.mahjongadvisor.app.capture.LiveAdvisorUiState
import com.mahjongadvisor.app.engine.Tile
import com.mahjongadvisor.app.vision.RecognizedTile
import kotlin.math.abs

/**
 * Draggable, collapsible floating overlay HUD (requires only standard SYSTEM_ALERT_WINDOW).
 * - Collapsed pill: compact live badge ("打 8筒" / "听 1/4万" / "碰 2筒" / "⚠ 屏幕被遮挡")
 *   plus 1-tap Voice toggle (🔊/🔇) and 1-tap Auto-Play toggle (🤖).
 * - Expanded card: full pre-turn guide, Pong/Kong plans, dead tiles, and 1-tap tile template calibration.
 */
class FloatingHudManager(private val context: Context) {

    private val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val density = context.resources.displayMetrics.density

    private var rootView: LinearLayout? = null
    private var params: WindowManager.LayoutParams? = null
    private var expanded = false
    private var pickingTileIndex = -1

    // UI references
    private lateinit var pillContainer: LinearLayout
    private lateinit var pillTitle: TextView
    private lateinit var pillSub: TextView
    private lateinit var pillAutoBtn: TextView
    private lateinit var pillVoiceBtn: TextView

    private lateinit var cardContainer: LinearLayout
    private lateinit var cardStatus: TextView
    private lateinit var cardAutoBtn: TextView
    private lateinit var cardVoiceBtn: TextView
    private lateinit var cardAction: TextView
    private lateinit var cardSub: TextView
    private lateinit var cardDetails: TextView
    private lateinit var cardPlans: TextView
    private lateinit var cardTilesRow: LinearLayout
    private lateinit var pickerScroll: ScrollView

    private var lastState: LiveAdvisorUiState = LiveAdvisorUiState()

    private fun dp(v: Int): Int = (v * density).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Int = 14, strokeDp: Int = 2): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(fillHex))
            setStroke(dp(strokeDp), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }

    fun show() {
        mainHandler.post {
            if (rootView != null) return@post
            val lp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(12)
                y = dp(72)
            }
            params = lp

            val root = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
            }

            buildPillView(root)
            buildExpandedCardView(root)
            attachDragListener(pillContainer)

            rootView = root
            runCatching { wm.addView(root, lp) }
            renderOnMain(AdvisorRuntime.state.value)
        }
    }

    fun hide() {
        mainHandler.post {
            rootView?.let { v ->
                runCatching { wm.removeView(v) }
            }
            rootView = null
        }
    }

    fun update(state: LiveAdvisorUiState) {
        mainHandler.post { renderOnMain(state) }
    }

    private fun buildPillView(parent: LinearLayout) {
        pillContainer = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg("#E60F172A", "#38BDF8", radiusDp = 16, strokeDp = 2)
            setPadding(dp(12), dp(7), dp(8), dp(7))
        }
        val textCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        pillTitle = TextView(context).apply {
            text = "麻将助手"
            setTextColor(Color.parseColor("#7DD3FC"))
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
        }
        pillSub = TextView(context).apply {
            text = "点击展开 · 拖动移动"
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            maxLines = 1
        }
        textCol.addView(pillTitle)
        textCol.addView(pillSub)

        pillAutoBtn = TextView(context).apply {
            text = "🤖"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = roundedBg("#334155", "#475569", radiusDp = 10, strokeDp = 1)
            setPadding(dp(7), dp(5), dp(7), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(8) }
            setOnClickListener { AdvisorRuntime.onToggleAutoPlay?.invoke() }
        }

        pillVoiceBtn = TextView(context).apply {
            text = "🔊"
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = roundedBg("#15803D", "#475569", radiusDp = 10, strokeDp = 1)
            setPadding(dp(7), dp(5), dp(7), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(5) }
            setOnClickListener { AdvisorRuntime.onToggleVoice?.invoke() }
        }

        pillContainer.addView(textCol)
        pillContainer.addView(pillAutoBtn)
        pillContainer.addView(pillVoiceBtn)
        parent.addView(pillContainer)
    }

    private fun buildExpandedCardView(parent: LinearLayout) {
        cardContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg("#F20B1120", "#334155", radiusDp = 16, strokeDp = 2)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(308), LinearLayout.LayoutParams.WRAP_CONTENT)
            visibility = View.GONE
        }

        val topBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        cardStatus = TextView(context).apply {
            text = "实时运行"
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 10.5f
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        cardAutoBtn = makeSmallBtn("自动关", "#334155") { AdvisorRuntime.onToggleAutoPlay?.invoke() }
        cardVoiceBtn = makeSmallBtn("🔊", "#15803D") { AdvisorRuntime.onToggleVoice?.invoke() }
        val replayBtn = makeSmallBtn("重播", "#1E293B") { AdvisorRuntime.onReplayVoice?.invoke() }
        val minBtn = makeSmallBtn("收起", "#1E293B") { toggleExpanded(false) }
        val stopBtn = makeSmallBtn("停", "#991B1B") { AdvisorRuntime.onStopService?.invoke() }

        topBar.addView(cardStatus)
        topBar.addView(cardAutoBtn)
        topBar.addView(cardVoiceBtn)
        topBar.addView(replayBtn)
        topBar.addView(minBtn)
        topBar.addView(stopBtn)
        attachDragListener(topBar)
        cardContainer.addView(topBar)

        cardAction = TextView(context).apply {
            text = "等待牌局"
            setTextColor(Color.parseColor("#7DD3FC"))
            textSize = 24f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(6), 0, dp(2))
        }
        cardSub = TextView(context).apply {
            text = "请切到麻将游戏界面"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 12f
            gravity = Gravity.CENTER_HORIZONTAL
        }
        cardDetails = TextView(context).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 11f
            setPadding(dp(4), dp(6), dp(4), dp(2))
            visibility = View.GONE
        }
        cardPlans = TextView(context).apply {
            setTextColor(Color.parseColor("#FDBA74"))
            textSize = 11f
            setPadding(dp(4), dp(4), dp(4), dp(4))
            visibility = View.GONE
        }
        cardContainer.addView(cardAction)
        cardContainer.addView(cardSub)
        cardContainer.addView(cardDetails)
        cardContainer.addView(cardPlans)

        val tileHint = TextView(context).apply {
            text = "手牌（点任意牌可纠错并保存模板）"
            setTextColor(Color.parseColor("#64748B"))
            textSize = 10f
            setPadding(0, dp(4), 0, dp(3))
        }
        cardContainer.addView(tileHint)

        val hScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
        }
        cardTilesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        hScroll.addView(cardTilesRow)
        cardContainer.addView(hScroll)

        pickerScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(170)).apply {
                topMargin = dp(6)
            }
            visibility = View.GONE
        }
        val grid = GridLayout(context).apply {
            columnCount = 6
        }
        for (i in 0 until Tile.COUNT) {
            val btn = TextView(context).apply {
                text = Tile.NAMES[i]
                setTextColor(Color.WHITE)
                textSize = 11f
                gravity = Gravity.CENTER
                background = roundedBg("#1E293B", "#475569", radiusDp = 6, strokeDp = 1)
                setPadding(dp(4), dp(6), dp(4), dp(6))
                layoutParams = GridLayout.LayoutParams().apply {
                    width = dp(44)
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
                setOnClickListener {
                    val idxInHand = pickingTileIndex
                    pickingTileIndex = -1
                    pickerScroll.visibility = View.GONE
                    if (idxInHand >= 0) {
                        AdvisorRuntime.onLearnTile?.invoke(idxInHand, i)
                    }
                }
            }
            grid.addView(btn)
        }
        pickerScroll.addView(grid)
        cardContainer.addView(pickerScroll)

        parent.addView(cardContainer)
    }

    private fun makeSmallBtn(label: String, bgHex: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            background = roundedBg(bgHex, "#475569", radiusDp = 8, strokeDp = 1)
            setPadding(dp(6), dp(4), dp(6), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(3) }
            setOnClickListener { onClick() }
        }

    private fun toggleExpanded(expand: Boolean) {
        expanded = expand
        pickingTileIndex = -1
        pickerScroll.visibility = View.GONE
        pillContainer.visibility = if (expand) View.GONE else View.VISIBLE
        cardContainer.visibility = if (expand) View.VISIBLE else View.GONE
        renderOnMain(lastState)
    }

    private fun attachDragListener(target: View) {
        var initX = 0
        var initY = 0
        var touchX = 0f
        var touchY = 0f
        var moved = false
        target.setOnTouchListener { _, ev ->
            val lp = params ?: return@setOnTouchListener false
            when (ev.action) {
                MotionEvent.ACTION_DOWN -> {
                    initX = lp.x
                    initY = lp.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (ev.rawY - touchY).toInt()
                    if (abs(dx) > 8 || abs(dy) > 8) moved = true
                    lp.x = initX + dx
                    lp.y = initY + dy
                    rootView?.let { runCatching { wm.updateViewLayout(it, lp) } }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && target === pillContainer) {
                        toggleExpanded(true)
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun renderOnMain(s: LiveAdvisorUiState) {
        lastState = s
        if (rootView == null) return

        val pa = s.promptAlert
        val adv = s.advice
        val pg = s.preGuide

        var mainTxt = "等待牌局"
        var subTxt = "模板 ${s.templatesCount}/34 · ${s.status}"
        var accentHex = "#38BDF8"
        var textHex = "#7DD3FC"

        when {
            s.occluded -> {
                mainTxt = "⚠ 屏幕被遮挡"
                subTxt = s.occludedReason.ifBlank { "请移开遮挡物，已暂停报牌" }
                accentHex = "#F59E0B"
                textHex = "#FCD34D"
            }
            pa != null && pa.active -> {
                mainTxt = pa.action
                subTxt = "⚡ 碰杠提示 · ${pa.reason}"
                accentHex = if (pa.recommend) "#FB923C" else "#64748B"
                textHex = if (pa.recommend) "#FDBA74" else "#CBD5E1"
            }
            adv != null && adv.ok && adv.mode == "win" -> {
                mainTxt = adv.action
                subTxt = "番型：${adv.fanText}"
                accentHex = "#FACC15"
                textHex = "#FDE047"
            }
            adv != null && adv.ok && adv.mode == "discard" -> {
                mainTxt = adv.action
                val hit = if (adv.precomputedHit) "⚡0ms · " else ""
                subTxt = "$hit${adv.subtitle}"
                accentHex = "#38BDF8"
                textHex = "#7DD3FC"
            }
            adv != null && adv.ok && adv.mode == "wait" -> {
                if (pg != null) {
                    mainTxt = pg.action
                    subTxt = "${adv.action} · ${adv.subtitle}"
                } else {
                    mainTxt = adv.action
                    subTxt = adv.subtitle
                }
                accentHex = if (adv.shanten == 0) "#22C55E" else "#334155"
                textHex = if (adv.shanten == 0) "#4ADE80" else "#E2E8F0"
            }
        }

        if (s.autoPlayEnabled && s.autoPlayStatus.isNotBlank() && !s.occluded) {
            subTxt = "${s.autoPlayStatus} · $subTxt"
        }

        // Update collapsed pill
        pillContainer.background = roundedBg("#E60F172A", accentHex, radiusDp = 16, strokeDp = 2)
        pillTitle.text = mainTxt
        pillTitle.setTextColor(Color.parseColor(textHex))
        pillSub.text = subTxt

        val autoBg = when {
            s.autoPlayEnabled && s.accessibilityReady -> "#15803D"
            s.autoPlayEnabled -> "#D97706"
            else -> "#334155"
        }
        pillAutoBtn.text = if (s.autoPlayEnabled) "🤖开" else "🤖"
        pillAutoBtn.background = roundedBg(autoBg, "#475569", 10, 1)

        pillVoiceBtn.text = if (s.voiceEnabled) "🔊" else "🔇"
        pillVoiceBtn.background = roundedBg(if (s.voiceEnabled) "#15803D" else "#DC2626", "#475569", 10, 1)

        if (!expanded) return

        // Update expanded card
        cardContainer.background = roundedBg("#F20B1120", accentHex, radiusDp = 16, strokeDp = 2)
        cardStatus.text = "视${s.visionMs}ms 算${s.engineMs}ms · 桌${s.seenTotal}张"
        cardAutoBtn.text = if (s.autoPlayEnabled) "自动开" else "自动关"
        cardAutoBtn.background = roundedBg(autoBg, "#475569", 8, 1)
        cardVoiceBtn.text = if (s.voiceEnabled) "🔊" else "🔇"
        cardVoiceBtn.background = roundedBg(if (s.voiceEnabled) "#15803D" else "#DC2626", "#475569", 8, 1)

        cardAction.text = mainTxt
        cardAction.textSize = if (mainTxt.length > 10) 18f else 24f
        cardAction.setTextColor(Color.parseColor(textHex))
        cardSub.text = subTxt

        val detailLines = mutableListOf<String>()
        if (!s.occluded) {
            if (adv != null && adv.mode == "discard" && adv.candidates.size > 1) {
                for (c in adv.candidates.take(4)) {
                    val dead = if (c.deadTile) "·绝" else ""
                    val shTxt = if (c.shanten == 0) "听${c.waits.take(3).joinToString("/")}" else "${c.shanten}向听"
                    detailLines.add("打 ${c.name}$dead  →  $shTxt (剩${c.ukeire}张)")
                }
            } else if (adv != null && adv.mode == "wait" && pg != null) {
                for (r in pg.rules.take(4)) {
                    detailLines.add("摸 ${r.triggers}  →  ${r.label}")
                }
            }
            if (s.deadTiles.isNotEmpty()) {
                detailLines.add("绝/熟张: ${s.deadTiles.joinToString(" ")}")
            }
        }
        if (detailLines.isNotEmpty()) {
            cardDetails.text = detailLines.joinToString("\n")
            cardDetails.visibility = View.VISIBLE
        } else {
            cardDetails.visibility = View.GONE
        }

        val plans = if (!s.occluded) (s.kongPlans + s.pongPlans).filter { it.recommend }.take(3) else emptyList()
        if (plans.isNotEmpty()) {
            cardPlans.text = "预判碰杠: " + plans.joinToString(" | ") { "${it.action}(${it.reason})" }
            cardPlans.visibility = View.VISIBLE
        } else {
            cardPlans.visibility = View.GONE
        }

        renderHandStrip(s.tiles, adv?.bestCode ?: pg?.bestPreCode ?: "")
    }

    private fun renderHandStrip(tiles: List<RecognizedTile>, bestCode: String) {
        cardTilesRow.removeAllViews()
        for (t in tiles) {
            if (t.crop.isRecycled) continue
            val isBest = bestCode.isNotEmpty() && t.code == bestCode
            val isCv = !t.source.startsWith("template")
            val border = when {
                isBest -> "#38BDF8"
                isCv -> "#FACC15"
                else -> "#334155"
            }
            val item = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = roundedBg("#0F172A", border, radiusDp = 6, strokeDp = 1)
                setPadding(dp(2), dp(2), dp(2), dp(2))
                layoutParams = LinearLayout.LayoutParams(dp(38), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = dp(3)
                }
                setOnClickListener {
                    pickingTileIndex = t.index
                    pickerScroll.visibility = View.VISIBLE
                }
            }
            val iv = ImageView(context).apply {
                setImageBitmap(t.crop)
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(42))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            val tv = TextView(context).apply {
                text = t.name
                setTextColor(if (isCv) Color.parseColor("#FACC15") else Color.parseColor("#E2E8F0"))
                textSize = 9.5f
                typeface = Typeface.DEFAULT_BOLD
            }
            item.addView(iv)
            item.addView(tv)
            cardTilesRow.addView(item)
        }
    }
}
