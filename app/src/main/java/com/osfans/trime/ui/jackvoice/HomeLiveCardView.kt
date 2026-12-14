/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.osfans.trime.ime.voice.AsrEngine
import com.osfans.trime.ime.voice.VoiceFinalResult
import com.osfans.trime.ime.voice.VoiceSession
import com.osfans.trime.ime.voice.VoiceState

/**
 * 首页顶部的「实时听写」卡片。
 *
 * 解决两个核心场景：
 * 1. 不论从首页、通知栏还是键盘开录，只要回到首页，就能一眼看到「正在聆听」的状态、
 *    真实音量波形、走秒计时与**完整实时识别出的文字**，并可当场点「完成」；
 * 2. 空闲时既可直接在首页点「开始说话」，也能查看刚刚说完的那段文字（一键复制 / 记为待办），
 *    或点右上角「全屏」进入聊天流式的全屏实时听写界面。
 *
 * 所有实时回调都在内部原地更新，不触发整页重建，避免滚动跳动和闪烁。
 */
internal class HomeLiveCardView(
    context: Context,
) : LinearLayout(context) {
    var onStartTap: (() -> Unit)? = null
    var onStopTap: (() -> Unit)? = null
    var onFinishNowTap: (() -> Unit)? = null
    var onExpandTap: (() -> Unit)? = null
    var onCopyText: ((String) -> Unit)? = null
    var onSaveMemo: ((entryId: String, text: String) -> Unit)? = null

    private var state: VoiceState = VoiceState.Idle
    private var currentPartial: String = ""
    private var latestFinal: VoiceFinalResult? = null
    private var engine: AsrEngine = AsrEngine.Cloud

    private val dotView = LiveDotView(context)
    private val titleView =
        Jv.text(context, "实时听写", 17f, Jv.TEXT, bold = true).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
    private val clockView =
        Jv.text(context, "", 13f, JvColors.recording, bold = true).apply {
            typeface = Typeface.MONOSPACE
            visibility = GONE
        }
    private val badgeView =
        Jv.text(context, "", 11f, Jv.TEXT2).apply {
            setPadding(dp(8), dp(3), dp(8), dp(3))
            background = Jv.round(Jv.CARD_STRONG, dp(10))
            visibility = GONE
        }
    private val expandButton =
        Jv.text(context, "全屏 ↗", 12f, Jv.TEXT2, bold = true).apply {
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = Jv.round(Jv.CARD_STRONG, dp(12))
            isClickable = true
            setOnClickListener { onExpandTap?.invoke() }
        }

    // ── 中间文字区（支持实时流式滚动 & 刚说完结果展示）───────────────────

    private val transcriptBox: LinearLayout
    private val liveScroll: ScrollView
    private val liveTextView: TextView

    private val finalContainer: LinearLayout
    private val finalMetaView: TextView
    private val finalMemoTag: TextView
    private val finalBodyView: TextView
    private val finalCopyBtn: TextView
    private val finalMemoBtn: TextView

    private val idleHintView: TextView

    // ── 底部操作区（空闲：开始说话；录音：波形 + 完成；整理中：提前结束）──

    private val idleActionButton: LinearLayout
    private val recordingControls: LinearLayout
    private val waveformView = LiveWaveformView(context, barCount = 9)
    private val stopButton: LinearLayout
    private val thinkingControls: LinearLayout
    private val thinkingHintView: TextView
    private val finishNowButton: TextView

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
        layoutParams =
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(8)
            }
        setPadding(dp(16), dp(16), dp(16), dp(16))

        // 顶行：状态圆点 + 标题 + 计时 + 右侧「全屏」（固定不换行，窄屏和大字体下绝不挤压）
        val header =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        header.addView(
            dotView,
            LayoutParams(dp(14), dp(14)).apply { marginEnd = dp(8) },
        )
        header.addView(
            titleView,
            LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f),
        )
        header.addView(
            clockView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            },
        )
        header.addView(
            expandButton,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            },
        )
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 次行轻徽章：空闲展示引擎（云端/本地），通知栏发起时提示完成后自动进待办。
        addView(
            badgeView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            },
        )

        // 中间文字展示盒：柔和内嵌圆角区域
        transcriptBox =
            LinearLayout(context).apply {
                orientation = VERTICAL
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(14).toFloat()
                        setColor(Jv.BG)
                        setStroke(dp(1), Jv.DIVIDER)
                    }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                isClickable = true
                setOnClickListener { onExpandTap?.invoke() }
            }

        liveTextView =
            Jv.text(context, "", 16f, Jv.TEXT).apply {
                setLineSpacing(dp(4).toFloat(), 1f)
                setOnClickListener { onExpandTap?.invoke() }
            }
        liveScroll =
            object : ScrollView(context) {
                override fun onMeasure(
                    widthMeasureSpec: Int,
                    heightMeasureSpec: Int,
                ) {
                    val maxH = MeasureSpec.makeMeasureSpec(dp(164), MeasureSpec.AT_MOST)
                    super.onMeasure(widthMeasureSpec, maxH)
                }

                override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
                    // 文字超过最大高度时允许在卡片内独立滑动，避免被外层首页 ScrollView 抢走手势。
                    if (canScrollVertically(1) || canScrollVertically(-1)) {
                        parent?.requestDisallowInterceptTouchEvent(true)
                    }
                    return super.onTouchEvent(ev)
                }
            }.apply {
                isFillViewport = false
                minimumHeight = dp(64)
                visibility = GONE
                addView(liveTextView, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            }
        transcriptBox.addView(liveScroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 空闲且有刚刚说完的文字时显示
        finalContainer =
            LinearLayout(context).apply {
                orientation = VERTICAL
                visibility = GONE
            }
        val finalHeader =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        finalMetaView = Jv.text(context, "", 12f, Jv.TEXT2)
        finalMemoTag =
            Jv.text(context, "已记待办", 11f, Jv.ACCENT, bold = true).apply {
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = Jv.round(ColorUtils.setAlphaComponent(Jv.ACCENT, 26), dp(8))
                visibility = GONE
            }
        finalHeader.addView(finalMetaView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        finalHeader.addView(finalMemoTag)
        finalContainer.addView(finalHeader, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        finalBodyView =
            Jv.text(context, "", 15f, Jv.TEXT).apply {
                setLineSpacing(dp(4).toFloat(), 1f)
                maxLines = 4
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(7), 0, dp(8))
                setOnClickListener { onExpandTap?.invoke() }
            }
        finalContainer.addView(finalBodyView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        val finalActions =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
        finalCopyBtn =
            chipAction("复制", Jv.TEXT) {
                latestFinal?.text?.takeIf { it.isNotBlank() }?.let { onCopyText?.invoke(it) }
            }
        finalMemoBtn =
            chipAction("记为待办", Jv.ACCENT) {
                val item = latestFinal ?: return@chipAction
                if (item.text.isNotBlank() && !isLatestMemoFiled()) {
                    onSaveMemo?.invoke(item.entryId, item.text)
                }
            }
        finalActions.addView(finalCopyBtn)
        finalActions.addView(
            finalMemoBtn,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(8)
            },
        )
        finalActions.addView(View(context), LayoutParams(0, 1, 1f))
        finalActions.addView(Jv.text(context, "查看全文 ›", 12f, Jv.TEXT2))
        finalContainer.addView(finalActions, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        transcriptBox.addView(finalContainer, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        // 空闲且尚未在本次会话说话时的干净占位
        idleHintView =
            Jv.text(
                context,
                "点下方开始说话，或从通知栏开录，这里会实时显示你说出的文字。",
                14f,
                Jv.TEXT2,
            ).apply {
                setLineSpacing(dp(4).toFloat(), 1f)
            }
        transcriptBox.addView(idleHintView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        addView(
            transcriptBox,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(12)
            },
        )

        // ── 底部控制区 ─────────────────────────────────────────────────

        // 1) 空闲：JackVoice 风格大胶囊「开始说话」
        idleActionButton =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                background = Jv.round(JvColors.orbBg, dp(23))
                isClickable = true
                setOnClickListener { onStartTap?.invoke() }
                addView(
                    MicGlyphView(context, JvColors.orbFg),
                    LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) },
                )
                addView(Jv.text(context, "开始说话", 15f, JvColors.orbFg, bold = true))
            }
        addView(
            idleActionButton,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(46)).apply { topMargin = dp(12) },
        )

        // 2) 录音中：左侧真实音频波形 + 右侧「完成」红色胶囊
        stopButton =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER
                background = Jv.round(JvColors.recording, dp(21))
                setPadding(dp(18), 0, dp(18), 0)
                isClickable = true
                setOnClickListener { onStopTap?.invoke() }
                addView(
                    StopGlyphView(context, JvColors.onAccent),
                    LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(6) },
                )
                addView(Jv.text(context, "完成", 14f, JvColors.onAccent, bold = true))
            }
        recordingControls =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = GONE
                addView(waveformView, LayoutParams(0, dp(32), 1f).apply { marginEnd = dp(12) })
                addView(stopButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(42)))
            }
        addView(
            recordingControls,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
        )

        // 3) 整理文字中：提示 + 提前结束按钮
        thinkingHintView = Jv.text(context, "", 13f, Jv.TEXT2)
        finishNowButton =
            Jv.text(context, "提前结束", 13f, Jv.TEXT, bold = true).apply {
                setPadding(dp(14), dp(9), dp(14), dp(9))
                background = Jv.round(Jv.CARD_STRONG, dp(18))
                isClickable = true
                setOnClickListener { onFinishNowTap?.invoke() }
            }
        thinkingControls =
            LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                visibility = GONE
                addView(thinkingHintView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
                addView(finishNowButton)
            }
        addView(
            thinkingControls,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) },
        )

        applyCardBorder(VoiceState.Idle)
    }

    fun syncFromSession(currentEngine: AsrEngine) {
        engine = currentEngine
        state = VoiceSession.state
        currentPartial = VoiceSession.lastPartial
        latestFinal = VoiceSession.lastFinal
        render()
    }

    fun setEngine(currentEngine: AsrEngine) {
        engine = currentEngine
        render()
    }

    fun onStateChanged(newState: VoiceState) {
        state = newState
        if (newState == VoiceState.Recording || newState == VoiceState.Thinking) {
            // 保留已收到的流式文本，防止 Thinking 态文字突然闪空。
            if (VoiceSession.lastPartial.isNotEmpty()) {
                currentPartial = VoiceSession.lastPartial
            }
        } else {
            currentPartial = ""
            latestFinal = VoiceSession.lastFinal
        }
        render()
    }

    fun onPartial(text: String) {
        currentPartial = text
        if (state == VoiceState.Recording || state == VoiceState.Thinking) {
            renderLiveText()
            if (state == VoiceState.Thinking) {
                renderHeaderAndControls()
            }
        }
    }

    fun onLevel(level: Float) {
        waveformView.level = level
    }

    fun onFinal(result: VoiceFinalResult) {
        latestFinal = result
        currentPartial = ""
        state = VoiceState.Idle
        render()
    }

    fun refreshMemoBadge() {
        latestFinal = VoiceSession.lastFinal ?: latestFinal
        if (state == VoiceState.Idle && latestFinal != null) {
            renderFinalSection()
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(clockTicker)
        waveformView.active = false
        dotView.pulsing = false
        super.onDetachedFromWindow()
    }

    // ── 渲染 ────────────────────────────────────────────────────────────

    private fun render() {
        applyCardBorder(state)
        renderHeaderAndControls()
        when (state) {
            VoiceState.Idle -> {
                removeCallbacks(clockTicker)
                waveformView.active = false
                liveScroll.visibility = GONE
                if (latestFinal != null) {
                    idleHintView.visibility = GONE
                    finalContainer.visibility = VISIBLE
                    renderFinalSection()
                } else {
                    finalContainer.visibility = GONE
                    idleHintView.visibility = VISIBLE
                }
            }

            VoiceState.Recording -> {
                idleHintView.visibility = GONE
                finalContainer.visibility = GONE
                liveScroll.visibility = VISIBLE
                waveformView.active = true
                renderLiveText()
                startClockTicker()
            }

            VoiceState.Thinking -> {
                removeCallbacks(clockTicker)
                waveformView.active = false
                idleHintView.visibility = GONE
                finalContainer.visibility = GONE
                liveScroll.visibility = VISIBLE
                renderLiveText()
            }
        }
    }

    private fun renderHeaderAndControls() {
        val status =
            LiveDictationFormat.resolveStatus(
                state = state,
                origin = VoiceSession.currentOrigin,
                micBlocked = VoiceSession.micBlocked,
                asrDegraded = VoiceSession.asrDegraded,
                asrNotice = VoiceSession.asrNotice,
                partialChars = maxOf(VoiceSession.partialLength, currentPartial.length),
            )
        titleView.text = status.title

        when (state) {
            VoiceState.Idle -> {
                dotView.dotColor = Jv.TEXT2
                dotView.pulsing = false
                clockView.visibility = GONE
                badgeView.text = engine.label
                badgeView.setTextColor(Jv.TEXT2)
                badgeView.background = Jv.round(Jv.CARD_STRONG, dp(10))
                badgeView.visibility = VISIBLE

                idleActionButton.visibility = VISIBLE
                recordingControls.visibility = GONE
                thinkingControls.visibility = GONE
            }

            VoiceState.Recording -> {
                dotView.dotColor = JvColors.recording
                dotView.pulsing = true
                clockView.visibility = VISIBLE
                updateClockText()
                if (!status.badge.isNullOrBlank()) {
                    badgeView.text = status.badge
                    badgeView.setTextColor(JvColors.recording)
                    badgeView.background = Jv.round(ColorUtils.setAlphaComponent(JvColors.recording, 24), dp(10))
                    badgeView.visibility = VISIBLE
                } else {
                    badgeView.text = engine.label
                    badgeView.setTextColor(Jv.TEXT2)
                    badgeView.background = Jv.round(Jv.CARD_STRONG, dp(10))
                    badgeView.visibility = VISIBLE
                }

                idleActionButton.visibility = GONE
                recordingControls.visibility = VISIBLE
                thinkingControls.visibility = GONE
            }

            VoiceState.Thinking -> {
                dotView.dotColor = JvColors.thinking
                dotView.pulsing = true
                clockView.visibility = GONE
                if (!status.badge.isNullOrBlank()) {
                    badgeView.text = status.badge
                    badgeView.setTextColor(JvColors.thinking)
                    badgeView.background = Jv.round(ColorUtils.setAlphaComponent(JvColors.thinking, 28), dp(10))
                    badgeView.visibility = VISIBLE
                } else {
                    badgeView.visibility = GONE
                }

                idleActionButton.visibility = GONE
                recordingControls.visibility = GONE
                thinkingControls.visibility = VISIBLE
                thinkingHintView.text = status.bottomHint
            }
        }
    }

    private fun renderLiveText() {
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
            liveTextView.text = currentPartial
            liveTextView.setTextColor(if (state == VoiceState.Thinking) Jv.TEXT2 else Jv.TEXT)
        } else {
            liveTextView.text = status.placeholder
            liveTextView.setTextColor(if (VoiceSession.micBlocked != null) JvColors.recording else Jv.TEXT2)
        }
        liveScroll.post { liveScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun renderFinalSection() {
        val item = latestFinal ?: return
        val parts = mutableListOf("刚刚说完")
        val dur = LiveDictationFormat.formatDurationBrief(item.durationMs)
        if (dur.isNotEmpty()) parts += dur
        parts += "${item.text.length} 字"
        finalMetaView.text = parts.joinToString(" · ")
        finalBodyView.text = item.text

        val filed = isLatestMemoFiled()
        finalMemoTag.visibility = if (filed) VISIBLE else GONE
        finalMemoBtn.text = if (filed) "已记待办" else "记为待办"
        finalMemoBtn.setTextColor(if (filed) Jv.TEXT2 else Jv.ACCENT)
        finalMemoBtn.isEnabled = !filed
    }

    private fun isLatestMemoFiled(): Boolean {
        val item = latestFinal ?: return false
        return item.filedAsMemo || VoiceSession.isEntryFiledAsMemo(item.entryId)
    }

    private fun applyCardBorder(currentState: VoiceState) {
        background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Jv.CARD)
                when (currentState) {
                    VoiceState.Recording -> setStroke(dp(1.5f), ColorUtils.setAlphaComponent(JvColors.recording, 115))
                    VoiceState.Thinking -> setStroke(dp(1.5f), ColorUtils.setAlphaComponent(JvColors.thinking, 125))
                    VoiceState.Idle -> Unit
                }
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
        clockView.text = LiveDictationFormat.formatClock(elapsed)
    }

    private fun chipAction(
        label: String,
        color: Int,
        onClick: () -> Unit,
    ): TextView =
        Jv.text(context, label, 13f, color, bold = true).apply {
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = Jv.round(Jv.CARD, dp(12))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val CLOCK_TICK_MS = 500L
    }
}
