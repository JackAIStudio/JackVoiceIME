/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import androidx.core.graphics.ColorUtils
import com.osfans.trime.ime.voice.MicStatus
import com.osfans.trime.ime.voice.VoiceCenterStatus
import com.osfans.trime.ime.voice.VoiceHistory
import com.osfans.trime.ime.voice.VoiceOrigin
import com.osfans.trime.ime.voice.VoiceState
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 实时听写界面的纯逻辑工具与文案决策。
 *
 * 刻意不碰 Android View，确保状态文案、时间分隔、历史流筛选和走秒格式化
 * 都可以直接跑 JVM 单元测试，首页卡片和全屏界面共用同一份事实。
 */
internal object LiveDictationFormat {
    /** 两条消息间隔超过 5 分钟才插入一条时间分隔标签，与常见聊天流节奏一致。 */
    const val TIME_DIVIDER_GAP_MS = 5 * 60 * 1000L

    data class LiveStatusText(
        val title: String,
        val badge: String?,
        val placeholder: String,
        val bottomHint: String,
    )

    /** 录音计时：`0:08`、`12:34`、`1:02:03`。负数或 0 一律按 `0:00` 计。 */
    fun formatClock(elapsedMs: Long): String {
        val totalSec = (elapsedMs.coerceAtLeast(0L) / 1000L).toInt()
        val hours = totalSec / 3600
        val minutes = (totalSec % 3600) / 60
        val seconds = totalSec % 60
        return if (hours > 0) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    /** 气泡元信息里的简短时长：`12s`、`1:05`；无时长返回空串。 */
    fun formatDurationBrief(durationMs: Long): String {
        if (durationMs <= 0L) return ""
        val total = (durationMs / 1000L).coerceAtLeast(1L).toInt()
        return if (total >= 60) {
            String.format(Locale.US, "%d:%02d", total / 60, total % 60)
        } else {
            "${total}s"
        }
    }

    /**
     * 为全屏实时文字流挑选初始气泡：
     * - 只收已完成且有正文的条目；
     * - 优先展示当天全部（上限 [maxCount]），若当天不足 [minCount] 条则向前补足到 [minCount] 条；
     * - 返回**按时间正序（旧 → 新）**，方便像聊天界面一样从上往下读、最新贴底。
     */
    fun selectRecentStream(
        entries: List<VoiceHistory.Entry>,
        nowMillis: Long = System.currentTimeMillis(),
        minCount: Int = 8,
        maxCount: Int = 40,
    ): List<VoiceHistory.Entry> {
        val completed =
            entries
                .asSequence()
                .filter { it.status == VoiceHistory.Status.Completed && it.hasText }
                .sortedByDescending { it.atMillis }
                .toList()
        if (completed.isEmpty()) return emptyList()
        val dayStart = startOfDayMillis(nowMillis)
        val todayCount = completed.count { it.atMillis >= dayStart }
        val takeCount = maxOf(todayCount, minCount).coerceAtMost(maxCount)
        return completed.take(takeCount).asReversed()
    }

    /** 首条消息，或者与上一条间隔达到 5 分钟以上，展示时间分隔标签。 */
    fun shouldShowTimeDivider(
        prevMillis: Long?,
        currentMillis: Long,
    ): Boolean {
        if (prevMillis == null) return true
        return abs(currentMillis - prevMillis) >= TIME_DIVIDER_GAP_MS
    }

    /** 聊天流时间分隔文案：今天 `13:41`、昨天 `昨天 21:15`、今年 `12月10日 09:30`、跨年带年份。 */
    fun formatTimeDivider(
        atMillis: Long,
        nowMillis: Long = System.currentTimeMillis(),
    ): String {
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val targetCal = Calendar.getInstance().apply { timeInMillis = atMillis }
        val timeText = SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(atMillis))
        val sameYear = nowCal.get(Calendar.YEAR) == targetCal.get(Calendar.YEAR)
        val dayDiff =
            if (sameYear) {
                nowCal.get(Calendar.DAY_OF_YEAR) - targetCal.get(Calendar.DAY_OF_YEAR)
            } else {
                val nowDay = startOfDayMillis(nowMillis)
                val targetDay = startOfDayMillis(atMillis)
                ((nowDay - targetDay) / 86_400_000L).toInt()
            }
        return when {
            dayDiff == 0 -> timeText
            dayDiff == 1 -> "昨天 $timeText"
            sameYear -> SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(atMillis))
            else -> SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.CHINA).format(Date(atMillis))
        }
    }

    /** 统计今天完成的有效条数，供全屏顶栏副标题展示。 */
    fun countTodayCompleted(
        entries: List<VoiceHistory.Entry>,
        nowMillis: Long = System.currentTimeMillis(),
    ): Int {
        val dayStart = startOfDayMillis(nowMillis)
        return entries.count { it.status == VoiceHistory.Status.Completed && it.hasText && it.atMillis >= dayStart }
    }

    /** 统一决定首页卡片与全屏实时界面的状态文案。 */
    fun resolveStatus(
        state: VoiceState,
        origin: VoiceOrigin?,
        micBlocked: MicStatus.Reason?,
        asrDegraded: Boolean,
        asrNotice: String,
        partialChars: Int,
    ): LiveStatusText =
        when (state) {
            VoiceState.Idle -> LiveStatusText(
                title = "实时听写",
                badge = null,
                placeholder = "点下方开始说话，或从通知栏开录，这里会实时显示你说出的文字。",
                bottomHint = "说出的话会实时显示并存入历史，不会误插进其他输入框",
            )

            VoiceState.Recording -> {
                val badge =
                    when (origin) {
                        VoiceOrigin.Notification -> "通知栏发起 · 说完进待办"
                        VoiceOrigin.Panel -> "键盘面板发起"
                        else -> null
                    }
                when {
                    micBlocked != null -> LiveStatusText(
                        title = "暂时收不到声音",
                        badge = badge,
                        placeholder = micBlocked.message,
                        bottomHint = "麦克风恢复后会自动继续识别，也可先点击完成",
                    )

                    asrDegraded -> LiveStatusText(
                        title = "正在录音（本地缓冲）",
                        badge = badge,
                        placeholder =
                            if (asrNotice.isNotBlank()) {
                                "${asrNotice}，正在本地缓冲录音，网络恢复后自动追赶上传。"
                            } else {
                                "网络没连上，正在本地缓冲录音，网络恢复后自动追赶上传。"
                            },
                        bottomHint = "录音实时保存在本机，联网后会自动补转，也可点击完成",
                    )

                    else -> LiveStatusText(
                        title = "正在聆听",
                        badge = badge,
                        placeholder = "请开始说话，文字会实时出现在这里…",
                        bottomHint =
                            if (origin == VoiceOrigin.Notification) {
                                "从通知栏发起：点完成会留在当前界面，同时自动记进待办"
                            } else {
                                "再次点击以完成"
                            },
                    )
                }
            }

            VoiceState.Thinking -> LiveStatusText(
                title =
                    if (partialChars > 0) {
                        "正在整理文字 · 已收 $partialChars 字"
                    } else {
                        "正在整理文字…"
                    },
                badge = if (origin == VoiceOrigin.Notification) "说完进待办" else null,
                placeholder = "正在整理标点与词句，请稍候…",
                bottomHint = VoiceCenterStatus.thinkingHint(partialChars),
            )
        }

    private fun startOfDayMillis(nowMillis: Long): Long =
        Calendar.getInstance().apply {
            timeInMillis = nowMillis
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
}

/**
 * 实时音频波形条。
 *
 * 与语音面板 [com.osfans.trime.ime.voice.VoiceOrbView] 使用相同的物理平滑曲线：
 * 说话时 50ms 内迅速顶起，停嘴后自然回落成平整小点，**绝不假动画空转烧电**。
 */
internal class LiveWaveformView(
    context: Context,
    private val barCount: Int = 9,
) : View(context) {
    var active: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                startAt = System.currentTimeMillis()
                lastFrameNanos = 0L
            } else {
                level = 0f
                displayedLevel = 0f
            }
            invalidate()
        }

    var level: Float = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            if (active) invalidate()
        }

    var barColor: Int = JvColors.recording
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    private var startAt = 0L
    private var displayedLevel = 0f
    private var lastFrameNanos = 0L

    private val weights =
        FloatArray(barCount) { idx ->
            val mid = (barCount - 1) / 2f
            val dist = abs(idx - mid) / mid.coerceAtLeast(1f)
            (1f - 0.62f * dist * dist).coerceIn(0.32f, 1f)
        }

    private val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = barColor
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val now = System.nanoTime()
        val dt =
            if (lastFrameNanos == 0L) {
                1f / 60f
            } else {
                ((now - lastFrameNanos) / 1_000_000_000f).coerceIn(0f, 0.1f)
            }
        lastFrameNanos = now

        val target = if (active) level else 0f
        val speed = if (target > displayedLevel) ATTACK_PER_SEC else RELEASE_PER_SEC
        displayedLevel += (target - displayedLevel) * (1f - exp(-speed * dt))
        if (abs(target - displayedLevel) < 0.004f) displayedLevel = target

        val visual = sqrt(displayedLevel)
        val barW = dp(3.5f)
        val minH = dp(4f)
        val maxH = (h - dp(4f)).coerceAtLeast(minH)
        val gap = min(dp(8f), (w - barW * barCount) / (barCount - 1).coerceAtLeast(1))
        val totalW = barW * barCount + gap * (barCount - 1)
        val startX = (w - totalW) / 2f
        val cy = h / 2f
        val t = (System.currentTimeMillis() - startAt) / 1000f

        paint.color = if (active) barColor else JvColors.divider
        for (i in 0 until barCount) {
            val wobble = 1f + 0.18f * sin(t * 7.5 + i * 1.1).toFloat() * visual
            val full = maxH * weights[i] * wobble
            val bh = (minH + (full - minH) * visual).coerceIn(minH, maxH)
            val left = startX + i * (barW + gap)
            canvas.drawRoundRect(left, cy - bh / 2f, left + barW, cy + bh / 2f, barW / 2f, barW / 2f, paint)
        }

        if (active && (level > 0.001f || displayedLevel > 0.001f)) {
            postInvalidateOnAnimation()
        }
    }

    private fun dp(v: Float): Float = v * resources.displayMetrics.density

    companion object {
        private const val ATTACK_PER_SEC = 22f
        private const val RELEASE_PER_SEC = 5.5f
    }
}

/**
 * 呼吸状态小圆点：录音中红色轻脉冲，整理中琥珀色脉冲，空闲保持静态小点。
 */
internal class LiveDotView(
    context: Context,
) : View(context) {
    var dotColor: Int = JvColors.textSecondary
        set(value) {
            field = value
            invalidate()
        }

    var pulsing: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (value) startAt = System.currentTimeMillis()
            invalidate()
        }

    private var startAt = 0L

    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val maxR = min(width, height) / 2f
        val coreR = maxR * 0.44f

        if (pulsing) {
            val phase = ((System.currentTimeMillis() - startAt) % 1300L) / 1300f
            val ringR = coreR + (maxR - coreR) * phase
            val alpha = ((1f - phase) * 110).toInt().coerceIn(0, 255)
            ringPaint.color = ColorUtils.setAlphaComponent(dotColor, alpha)
            canvas.drawCircle(cx, cy, ringR, ringPaint)
            postInvalidateOnAnimation()
        }
        corePaint.color = dotColor
        canvas.drawCircle(cx, cy, coreR, corePaint)
    }
}

/**
 * JackVoice 同款自绘麦克风图标（与语音面板 [com.osfans.trime.ime.voice.VoiceOrbView] 同比例）。
 */
internal class MicGlyphView(
    context: Context,
    initialColor: Int = JvColors.orbFg,
) : View(context) {
    var glyphColor: Int = initialColor
        set(value) {
            field = value
            fill.color = value
            stroke.color = value
            invalidate()
        }

    private val fill =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = glyphColor
        }

    private val stroke =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = glyphColor
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val s = min(width, height) * 0.88f
        val bodyW = s * 0.46f
        val bodyH = s * 0.58f
        val top = cy - s * 0.45f
        canvas.drawRoundRect(
            RectF(cx - bodyW / 2f, top, cx + bodyW / 2f, top + bodyH),
            bodyW / 2f,
            bodyW / 2f,
            fill,
        )
        val r = s * 0.36f
        val cradleCy = top + s * 0.40f
        stroke.strokeWidth = s * 0.11f
        canvas.drawArc(
            RectF(cx - r, cradleCy - r, cx + r, cradleCy + r),
            0f,
            180f,
            false,
            stroke,
        )
        canvas.drawLine(cx, cradleCy + r, cx, cradleCy + r + s * 0.12f, stroke)
    }
}

/** 停止图标（圆角小方块），与录音中「完成」胶囊配合。 */
internal class StopGlyphView(
    context: Context,
    initialColor: Int = JvColors.onAccent,
) : View(context) {
    var glyphColor: Int = initialColor
        set(value) {
            field = value
            paint.color = value
            invalidate()
        }

    private val paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = glyphColor
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val s = min(width, height) * 0.58f
        val cx = width / 2f
        val cy = height / 2f
        val r = s * 0.24f
        canvas.drawRoundRect(RectF(cx - s / 2f, cy - s / 2f, cx + s / 2f, cy + s / 2f), r, r, paint)
    }
}
