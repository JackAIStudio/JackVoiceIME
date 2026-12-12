/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ui.jackvoice.JvColors

/**
 * 双击左上角「JackVoice」弹出的常用短语面板。
 *
 * 语音面板和打字键盘共用同一套覆盖层：
 * - 高度严格对齐所在面板（320dp），展开/收起键盘不抖动；
 * - 顶部栏与 [VoiceToolbarView] 同高同边距：左「常用短语」，右「管理 + ✕」；
 * - 每条短语一张白/深灰卡片（正文 + 右侧触发码胶囊），点一下直接上屏并自动收起。
 */
class QuickPhraseOverlayView(
    context: Context,
) : LinearLayout(context) {
    /** 点中某条短语，把完整正文交给当前窗口上屏。 */
    var onPick: ((QuickPhrase) -> Unit)? = null

    /** 点「管理」或空态里的「去词典添加」：直达主界面「词典 → 短语」。 */
    var onManageTap: (() -> Unit)? = null

    /** 点右上角 ✕ 关闭面板。 */
    var onCloseTap: (() -> Unit)? = null

    private var currentPhrases: List<QuickPhrase> = emptyList()

    private val titleView =
        TextView(context).apply {
            text = "常用短语"
            setTextColor(JvColors.text)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(12), 0)
        }

    private val manageButton =
        TextView(context).apply {
            text = "管理"
            setTextColor(JvColors.textSecondary)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            gravity = Gravity.CENTER
            includeFontPadding = false
            setPadding(dp(14), 0, dp(14), 0)
            isClickable = true
            setOnClickListener {
                InputFeedbackManager.keyPressVibrate(this)
                onManageTap?.invoke()
            }
        }

    private val closeGlyph = DismissComposingGlyphView(context)

    private val closeButton =
        FrameLayout(context).apply {
            isClickable = true
            setOnClickListener {
                InputFeedbackManager.keyPressVibrate(this)
                onCloseTap?.invoke()
            }
            addView(
                closeGlyph,
                FrameLayout.LayoutParams(dp(18), dp(18)).apply { gravity = Gravity.CENTER },
            )
        }

    /** 右上角胶囊：`[ 管理 | ✕ ]`，与主控栏 `[ 🎙 | 拼 | EN | ⌄ ]` 同高同圆角同边距。 */
    private val actionPill =
        LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(JvColors.keyBg, dp(18))
            setPadding(dp(3), dp(3), dp(3), dp(3))
            addView(manageButton, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
            addView(closeButton, LinearLayout.LayoutParams(dp(40), LayoutParams.MATCH_PARENT))
        }

    private val header =
        FrameLayout(context).apply {
            addView(
                titleView,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT).apply {
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    marginStart = dp(14)
                },
            )
            addView(
                actionPill,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)).apply {
                    gravity = Gravity.END or Gravity.CENTER_VERTICAL
                    marginEnd = dp(15)
                },
            )
        }

    private val listContainer =
        LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(16))
        }

    private val scroller =
        ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            addView(listContainer, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }

    init {
        orientation = VERTICAL
        visibility = GONE
        isClickable = true
        isFocusable = true
        setBackgroundColor(JvColors.keyboardBg)
        addView(
            header,
            LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(VoiceToolbarView.HEIGHT_DP)).apply {
                topMargin = dp(VoiceToolbarView.TOP_MARGIN_DP)
            },
        )
        addView(scroller, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    val isShowing: Boolean
        get() = visibility == VISIBLE

    fun show(phrases: List<QuickPhrase>) {
        currentPhrases = phrases
        rebuildList()
        scroller.scrollTo(0, 0)
        visibility = VISIBLE
    }

    fun hide() {
        if (visibility == GONE) return
        visibility = GONE
    }

    fun refreshColors() {
        setBackgroundColor(JvColors.keyboardBg)
        titleView.setTextColor(JvColors.text)
        actionPill.background = rounded(JvColors.keyBg, dp(18))
        manageButton.setTextColor(JvColors.textSecondary)
        closeGlyph.refreshColors()
        if (isShowing) rebuildList()
    }

    private fun rebuildList() {
        listContainer.removeAllViews()
        if (currentPhrases.isEmpty()) {
            listContainer.addView(emptyView())
            return
        }
        currentPhrases.forEachIndexed { index, phrase ->
            val card = phraseCard(phrase)
            val lp =
                LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    if (index > 0) topMargin = dp(8)
                }
            listContainer.addView(card, lp)
        }
    }

    private fun phraseCard(phrase: QuickPhrase): View = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(15), dp(13), dp(14), dp(13))
        background = rippleCard(JvColors.keyBg, dp(13))
        isClickable = true
        setOnClickListener {
            InputFeedbackManager.keyPressVibrate(this)
            onPick?.invoke(phrase)
        }

        val contentView =
            TextView(context).apply {
                text = phrase.content
                setTextColor(JvColors.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
        addView(contentView, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        val triggerBadge =
            TextView(context).apply {
                text = phrase.trigger
                setTextColor(JvColors.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(9), dp(4), dp(9), dp(4))
                background = rounded(JvColors.toolbarActive, dp(10))
            }
        addView(
            triggerBadge,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(10)
            },
        )
    }

    private fun emptyView(): View = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(dp(20), dp(44), dp(20), dp(20))

        addView(
            TextView(context).apply {
                text = "还没有常用短语"
                setTextColor(JvColors.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
            },
        )
        addView(
            TextView(context).apply {
                text = "把微信号、官网、手机号加进词典，以后随时一点上屏"
                setTextColor(JvColors.textSecondary)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(18))
            },
        )
        addView(
            TextView(context).apply {
                text = "去词典添加"
                setTextColor(JvColors.text)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
                setPadding(dp(20), dp(10), dp(20), dp(10))
                background = rippleCard(JvColors.keyBg, dp(18))
                isClickable = true
                setOnClickListener {
                    InputFeedbackManager.keyPressVibrate(this)
                    onManageTap?.invoke()
                }
            },
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT),
        )
    }

    private fun rippleCard(
        color: Int,
        radius: Int,
    ): RippleDrawable {
        val tint = (JvColors.text and 0x00FFFFFF) or 0x1F000000
        return RippleDrawable(ColorStateList.valueOf(tint), rounded(color, radius), null)
    }

    private fun rounded(
        color: Int,
        radius: Int,
    ) = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radius.toFloat()
        setColor(color)
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
