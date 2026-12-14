/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.osfans.trime.R
import com.osfans.trime.ime.voice.AsrEngine
import com.osfans.trime.ime.voice.VoiceFinalResult
import com.osfans.trime.ime.voice.VoiceHistory
import com.osfans.trime.ime.voice.VoiceSession
import com.osfans.trime.ime.voice.VoiceState

/**
 * 全屏「实时听写」文字流界面。
 *
 * 像实时聊天窗口一样自上而下展示最近说过的文字气泡，底部在说话时生长出一条
 * 高亮实时气泡，流式逐字呈现、不截断字数；说完后平滑落成正式气泡，可长按选词、
 * 一键复制或「记为待办」，也可以立刻接着说下一段。
 */
internal class LiveDictationView(
    context: Context,
) : LinearLayout(context) {
    var onCloseTap: (() -> Unit)? = null
    var onStartTap: (() -> Unit)? = null
    var onStopTap: (() -> Unit)? = null
    var onFinishNowTap: (() -> Unit)? = null
    var onEngineTap: (() -> Unit)? = null
    var onCopyText: ((String) -> Unit)? = null
    var onSaveMemo: ((entryId: String, text: String) -> Unit)? = null

    private var state: VoiceState = VoiceState.Idle
    private var currentPartial: String = ""
    private var engine: AsrEngine = AsrEngine.Cloud
    private var lastDividerTimestamp: Long? = null
    private var todayCount: Int = 0
    private val renderedEntryIds = mutableSetOf<String>()
    private val memoButtonByEntryId = mutableMapOf<String, TextView>()
    private val memoTagByEntryId = mutableMapOf<String, TextView>()

    // ── 顶栏 ────────────────────────────────────────────────────────────

    private val subtitleView = Jv.text(context, "说话即成文", 12f, Jv.TEXT2)
    private val engineButton: TextView

    // ── 中间消息流 ──────────────────────────────────────────────────────

    private val streamScroll: ScrollView
    private val streamContent: LinearLayout
    private val emptyHintView: LinearLayout
    private val historyContainer: LinearLayout

    // 实时流式气泡（固定在消息流最底端，录音 / 整理中显示）
    private val liveBubble: LinearLayout
    private val liveDot = LiveDotView(context)
    private val liveTitleView =
        Jv.text(context, "正在聆听", 13f, Jv.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
    private val liveClockView =
        Jv.text(context, "", 12f, JvColors.recording, bold = true).apply {
            typeface = Typeface.MONOSPACE
            visibility = GONE
        }
    private val liveBadgeView =
        Jv.text(context, "", 11f, Jv.TEXT2).apply {
            setPadding(dp(7), dp(2), dp(7), dp(2))
            visibility = GONE
        }
    private val liveBodyView =
        Jv.text(context, "", 18f, Jv.TEXT).apply {
            setLineSpacing(dp(6).toFloat(), 1f)
            setTextIsSelectable(true)
        }

    // ── 底部控制台 ──────────────────────────────────────────────────────

    private val noticeView =
        Jv.text(context, "", 13f, Jv.TEXT).apply {
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = Jv.round(Jv.CARD_STRONG, dp(14))
            visibility = GONE
        }
    private val waveformView =
        LiveWaveformView(context, barCount = 11).apply {
            visibility = GONE
        }
    private val mainButton: LinearLayout
    private val micGlyph = MicGlyphView(context, JvColors.orbFg)
    private val stopGlyph = StopGlyphView(context, JvColors.onAccent)
    private val mainButtonLabel = Jv.text(context, "点击说话", 16f, JvColors.orbFg, bold = true)
    private val bottomHintView =
        Jv.text(context, "", 12f, Jv.TEXT2).apply {
            gravity = Gravity.CENTER
        }

    private val clearNoticeRunnable =
        Runnable {
            noticeView.visibility = GONE
        }

    private val clockTicker =
        object : Runnable {
            override fun run() {
                if (state != VoiceState.Recording) return
                updateClockText()
                postDelayed(this, CLOCK_TICK_MS)
            }
        }

    init {
        orientation = VERTICAL
        setBackgroundColor(Jv.BG)
        isClickable = true
        isFocusable = true

        // 1. 顶栏
        val topBar =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10), dp(8), dp(16), dp(8))
            }
        val backButton =
            ImageView(context).apply {
                setImageResource(R.drawable.ic_baseline_arrow_back_24)
                setColorFilter(Jv.TEXT)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val pad = dp(9)
                setPadding(pad, pad, pad, pad)
                isClickable = true
                contentDescription = "返回首页"
                setOnClickListener { onCloseTap?.invoke() }
            }
        topBar.addView(backButton, LayoutParams(dp(42), dp(42)))

        val titleCol =
            LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(4), 0, dp(8), 0)
            }
        titleCol.addView(Jv.text(context, "实时听写", 19f, Jv.TEXT, bold = true))
        titleCol.addView(
            subtitleView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) },
        )
        topBar.addView(titleCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        engineButton =
            Jv.text(context, AsrEngine.Cloud.label, 13f, Jv.TEXT, bold = true).apply {
                setPadding(dp(12), dp(6), dp(12), dp(6))
                background = Jv.round(Jv.CARD, dp(14))
                isClickable = true
                setOnClickListener { onEngineTap?.invoke() }
            }
        topBar.addView(engineButton)
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(View(context).apply { setBackgroundColor(Jv.DIVIDER) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))

        // 2. 中间消息流
        streamContent =
            LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(16), dp(12), dp(16), dp(20))
            }

        emptyHintView =
            LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(72), dp(24), dp(40))
                addView(
                    Jv.text(context, "实时看到自己正在说的话", 17f, Jv.TEXT, bold = true).apply {
                        gravity = Gravity.CENTER
                    },
                )
                addView(
                    Jv.text(
                        context,
                        "点下方按钮开始说话，你说出的每一段文字都会逐字实时出现在这里，说完可直接复制或记为待办。",
                        14f,
                        Jv.TEXT2,
                    ).apply {
                        gravity = Gravity.CENTER
                        setLineSpacing(dp(5).toFloat(), 1f)
                        setPadding(0, dp(10), 0, 0)
                    },
                )
            }
        streamContent.addView(emptyHintView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        historyContainer =
            LinearLayout(context).apply {
                orientation = VERTICAL
            }
        streamContent.addView(historyContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 实时流式气泡
        liveBubble =
            LinearLayout(context).apply {
                orientation = VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(16))
                visibility = GONE
            }
        val liveHeader =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        liveHeader.addView(liveDot, LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(8) })
        liveHeader.addView(liveTitleView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        liveHeader.addView(
            liveClockView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) },
        )
        liveBubble.addView(liveHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        liveBubble.addView(
            liveBadgeView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) },
        )
        liveBubble.addView(
            liveBodyView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) },
        )
        streamContent.addView(
            liveBubble,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
        )

        streamScroll =
            ScrollView(context).apply {
                isFillViewport = true
                addView(
                    streamContent,
                    FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
                )
            }
        addView(streamScroll, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        // 3. 底部固定控制台
        addView(View(context).apply { setBackgroundColor(Jv.DIVIDER) }, LayoutParams(LayoutParams.MATCH_PARENT, dp(1)))

        val footer =
            LinearLayout(context).apply {
                orientation = VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setBackgroundColor(Jv.BG)
                setPadding(dp(20), dp(10), dp(20), dp(14))
            }
        footer.addView(
            noticeView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { bottomMargin = dp(8) },
        )
        footer.addView(
            waveformView,
            LayoutParams(dp(180), dp(26)).apply { bottomMargin = dp(10) },
        )

        mainButton =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                isClickable = true
                setPadding(dp(28), 0, dp(28), 0)
                setOnClickListener {
                    when (state) {
                        VoiceState.Idle -> onStartTap?.invoke()
                        VoiceState.Recording -> onStopTap?.invoke()
                        VoiceState.Thinking -> onFinishNowTap?.invoke()
                    }
                }
                addView(micGlyph, LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) })
                addView(stopGlyph, LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(8) })
                addView(mainButtonLabel)
            }
        footer.addView(mainButton, LayoutParams(LayoutParams.MATCH_PARENT, dp(52)))
        footer.addView(
            bottomHintView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )
        addView(footer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    /** 打开界面或回到前台时加载最近历史气泡并同步当前会话状态。 */
    fun bindAndRefresh(currentEngine: AsrEngine) {
        engine = currentEngine
        engineButton.text = engine.label
        reloadHistoryStream()
        state = VoiceSession.state
        currentPartial = VoiceSession.lastPartial
        renderState(scrollToBottom = true)
    }

    fun setEngine(currentEngine: AsrEngine) {
        engine = currentEngine
        engineButton.text = engine.label
    }

    fun onStateChanged(newState: VoiceState) {
        state = newState
        if (newState == VoiceState.Recording || newState == VoiceState.Thinking) {
            if (VoiceSession.lastPartial.isNotEmpty()) {
                currentPartial = VoiceSession.lastPartial
            }
        } else {
            currentPartial = ""
        }
        renderState(scrollToBottom = newState != VoiceState.Idle)
    }

    fun onPartial(text: String) {
        currentPartial = text
        if (state == VoiceState.Recording || state == VoiceState.Thinking) {
            val stickBottom = isNearBottom()
            renderLiveBubbleBody()
            if (state == VoiceState.Thinking) {
                renderStatusViews()
            }
            if (stickBottom) scrollToBottom()
        }
    }

    fun onLevel(level: Float) {
        waveformView.level = level
    }

    fun onNotice(message: String) {
        if (message.isBlank()) return
        removeCallbacks(clearNoticeRunnable)
        noticeView.text = message
        noticeView.visibility = VISIBLE
        postDelayed(clearNoticeRunnable, NOTICE_DURATION_MS)
    }

    fun onFinal(result: VoiceFinalResult) {
        currentPartial = ""
        state = VoiceState.Idle
        // 避免重复插入（例如刚 reloadHistoryStream 已经把这一条加载进来）。
        if (result.entryId.isEmpty() || result.entryId !in renderedEntryIds) {
            appendBubble(
                entryId = result.entryId,
                text = result.text,
                atMillis = result.atMillis,
                durationMs = result.durationMs,
                filedAsMemo = result.filedAsMemo || VoiceSession.isEntryFiledAsMemo(result.entryId),
            )
            todayCount += 1
        } else if (result.filedAsMemo) {
            markBubbleFiledAsMemo(result.entryId)
        }
        renderState(scrollToBottom = true)
    }

    fun markBubbleFiledAsMemo(entryId: String) {
        memoTagByEntryId[entryId]?.visibility = VISIBLE
        memoButtonByEntryId[entryId]?.apply {
            text = "已记待办"
            setTextColor(Jv.TEXT2)
            isEnabled = false
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clockTicker)
        removeCallbacks(clearNoticeRunnable)
        waveformView.active = false
        liveDot.pulsing = false
        super.onDetachedFromWindow()
    }

    // ── 历史流渲染 ──────────────────────────────────────────────────────

    private fun reloadHistoryStream() {
        historyContainer.removeAllViews()
        renderedEntryIds.clear()
        memoButtonByEntryId.clear()
        memoTagByEntryId.clear()
        lastDividerTimestamp = null

        val all = VoiceHistory.list(context)
        val now = System.currentTimeMillis()
        todayCount = LiveDictationFormat.countTodayCompleted(all, now)
        val stream = LiveDictationFormat.selectRecentStream(all, now)
        stream.forEach { entry ->
            appendBubble(
                entryId = entry.id,
                text = entry.text,
                atMillis = entry.atMillis,
                durationMs = entry.durationMs,
                filedAsMemo = VoiceSession.isEntryFiledAsMemo(entry.id),
                nowMillis = now,
            )
        }
    }

    private fun appendBubble(
        entryId: String,
        text: String,
        atMillis: Long,
        durationMs: Long,
        filedAsMemo: Boolean,
        nowMillis: Long = System.currentTimeMillis(),
    ) {
        if (entryId.isNotEmpty()) renderedEntryIds += entryId
        if (LiveDictationFormat.shouldShowTimeDivider(lastDividerTimestamp, atMillis)) {
            historyContainer.addView(
                Jv.text(context, LiveDictationFormat.formatTimeDivider(atMillis, nowMillis), 12f, Jv.TEXT2).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(12), 0, dp(6))
                },
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT),
            )
        }
        lastDividerTimestamp = atMillis

        val bubble =
            LinearLayout(context).apply {
                orientation = VERTICAL
                background = Jv.round(Jv.CARD, dp(18))
                setPadding(dp(16), dp(14), dp(16), dp(12))
            }

        val body =
            Jv.text(context, text, 16f, Jv.TEXT).apply {
                setLineSpacing(dp(5).toFloat(), 1f)
                setTextIsSelectable(true)
            }
        bubble.addView(body, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val metaRow =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        val metaParts = mutableListOf<String>()
        val dur = LiveDictationFormat.formatDurationBrief(durationMs)
        if (dur.isNotEmpty()) metaParts += dur
        metaParts += "${text.length} 字"
        metaRow.addView(Jv.text(context, metaParts.joinToString(" · "), 12f, Jv.TEXT2))

        val memoTag =
            Jv.text(context, "已记待办", 11f, Jv.ACCENT, bold = true).apply {
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = Jv.round(ColorUtils.setAlphaComponent(Jv.ACCENT, 26), dp(8))
                visibility = if (filedAsMemo) VISIBLE else GONE
            }
        metaRow.addView(
            memoTag,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) },
        )
        metaRow.addView(View(context), LayoutParams(0, 1, 1f))

        val copyBtn =
            actionChip("复制", Jv.TEXT) {
                onCopyText?.invoke(text)
            }
        val memoBtn =
            actionChip(if (filedAsMemo) "已记待办" else "记为待办", if (filedAsMemo) Jv.TEXT2 else Jv.ACCENT) {
                if (!filedAsMemo && !VoiceSession.isEntryFiledAsMemo(entryId)) {
                    onSaveMemo?.invoke(entryId, text)
                }
            }.apply {
                isEnabled = !filedAsMemo
            }
        if (entryId.isNotEmpty()) {
            memoTagByEntryId[entryId] = memoTag
            memoButtonByEntryId[entryId] = memoBtn
        }

        metaRow.addView(copyBtn)
        metaRow.addView(
            memoBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { marginStart = dp(8) },
        )
        bubble.addView(
            metaRow,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) },
        )

        historyContainer.addView(
            bubble,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) },
        )
    }

    // ── 实时状态渲染 ────────────────────────────────────────────────────

    private fun renderState(scrollToBottom: Boolean) {
        renderStatusViews()
        renderLiveBubbleBody()
        val hasAny = historyContainer.childCount > 0 || state != VoiceState.Idle
        emptyHintView.visibility = if (hasAny) GONE else VISIBLE

        when (state) {
            VoiceState.Idle -> {
                removeCallbacks(clockTicker)
                liveBubble.visibility = GONE
                liveDot.pulsing = false
                waveformView.active = false
                waveformView.visibility = GONE
            }

            VoiceState.Recording -> {
                liveBubble.visibility = VISIBLE
                liveBubble.background = liveBubbleBackground(JvColors.recording)
                liveDot.dotColor = JvColors.recording
                liveDot.pulsing = true
                waveformView.visibility = VISIBLE
                waveformView.active = true
                startClockTicker()
            }

            VoiceState.Thinking -> {
                removeCallbacks(clockTicker)
                liveBubble.visibility = VISIBLE
                liveBubble.background = liveBubbleBackground(JvColors.thinking)
                liveDot.dotColor = JvColors.thinking
                liveDot.pulsing = true
                waveformView.active = false
                waveformView.visibility = GONE
            }
        }

        if (scrollToBottom) scrollToBottom()
    }

    private fun renderStatusViews() {
        val status =
            LiveDictationFormat.resolveStatus(
                state = state,
                origin = VoiceSession.currentOrigin,
                micBlocked = VoiceSession.micBlocked,
                asrDegraded = VoiceSession.asrDegraded,
                asrNotice = VoiceSession.asrNotice,
                partialChars = maxOf(VoiceSession.partialLength, currentPartial.length),
            )
        liveTitleView.text = status.title
        bottomHintView.text = status.bottomHint

        if (!status.badge.isNullOrBlank()) {
            val badgeColor = if (state == VoiceState.Thinking) JvColors.thinking else JvColors.recording
            liveBadgeView.text = status.badge
            liveBadgeView.setTextColor(badgeColor)
            liveBadgeView.background = Jv.round(ColorUtils.setAlphaComponent(badgeColor, 26), dp(9))
            liveBadgeView.visibility = VISIBLE
        } else {
            liveBadgeView.visibility = GONE
        }

        when (state) {
            VoiceState.Idle -> {
                subtitleView.text = if (todayCount > 0) "今天已听写 $todayCount 条" else "说话即成文"
                liveClockView.visibility = GONE
                mainButton.background = Jv.round(JvColors.orbBg, dp(26))
                micGlyph.visibility = VISIBLE
                micGlyph.glyphColor = JvColors.orbFg
                stopGlyph.visibility = GONE
                mainButtonLabel.text = "点击说话"
                mainButtonLabel.setTextColor(JvColors.orbFg)
            }

            VoiceState.Recording -> {
                liveClockView.visibility = VISIBLE
                updateClockText()
                mainButton.background = Jv.round(JvColors.recording, dp(26))
                micGlyph.visibility = GONE
                stopGlyph.visibility = VISIBLE
                stopGlyph.glyphColor = JvColors.onAccent
                mainButtonLabel.text = "说完了"
                mainButtonLabel.setTextColor(JvColors.onAccent)
            }

            VoiceState.Thinking -> {
                subtitleView.text = status.title
                liveClockView.visibility = GONE
                mainButton.background = Jv.round(JvColors.thinkingBg, dp(26))
                micGlyph.visibility = GONE
                stopGlyph.visibility = GONE
                mainButtonLabel.text = "正在整理文字…"
                mainButtonLabel.setTextColor(JvColors.thinkingText)
            }
        }
    }

    private fun renderLiveBubbleBody() {
        val status =
            LiveDictationFormat.resolveStatus(
                state = state,
                origin = VoiceSession.currentOrigin,
                micBlocked = VoiceSession.micBlocked,
                asrDegraded = VoiceSession.asrDegraded,
                asrNotice = VoiceSession.asrNotice,
                partialChars = maxOf(VoiceSession.partialLength, currentPartial.length),
            )
        val hasProblem = VoiceSession.micBlocked != null || VoiceSession.asrDegraded
        if (currentPartial.isNotBlank() && !hasProblem) {
            liveBodyView.text =
                if (state == VoiceState.Recording) {
                    "$currentPartial ▎"
                } else {
                    currentPartial
                }
            liveBodyView.setTextColor(if (state == VoiceState.Thinking) Jv.TEXT2 else Jv.TEXT)
        } else {
            liveBodyView.text = status.placeholder
            liveBodyView.setTextColor(if (VoiceSession.micBlocked != null) JvColors.recording else Jv.TEXT2)
        }
    }

    private fun startClockTicker() {
        removeCallbacks(clockTicker)
        updateClockText()
        postDelayed(clockTicker, CLOCK_TICK_MS)
    }

    private fun updateClockText() {
        val started = VoiceSession.startedAtMillis
        val elapsed = if (started > 0L) System.currentTimeMillis() - started else 0L
        val formatted = LiveDictationFormat.formatClock(elapsed)
        liveClockView.text = formatted
        subtitleView.text = "正在聆听 · $formatted"
    }

    private fun isNearBottom(): Boolean {
        val child = streamScroll.getChildAt(0) ?: return true
        val distanceFromBottom = child.bottom - (streamScroll.scrollY + streamScroll.height)
        return distanceFromBottom <= dp(96)
    }

    private fun scrollToBottom() {
        streamScroll.post {
            streamScroll.fullScroll(View.FOCUS_DOWN)
        }
    }

    private fun liveBubbleBackground(strokeColor: Int) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(Jv.CARD)
            setStroke(dp(1.5f), ColorUtils.setAlphaComponent(strokeColor, 130))
        }

    private fun actionChip(
        label: String,
        color: Int,
        onClick: () -> Unit,
    ): TextView =
        Jv.text(context, label, 12.5f, color, bold = true).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Jv.round(Jv.BG, dp(10))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val CLOCK_TICK_MS = 500L
        private const val NOTICE_DURATION_MS = 2800L
    }
}
