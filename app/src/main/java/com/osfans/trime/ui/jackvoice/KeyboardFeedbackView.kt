/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.PreferenceDelegate
import com.osfans.trime.data.prefs.PreferenceDelegateProvider
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ime.keyboard.KeyVibrationPreset
import com.osfans.trime.ime.keyboard.setOnKeyboardClickListener

/** 与「输入法高级设置」共用偏好。关闭反馈只改开关，保留力度和音量。 */
internal class KeyboardFeedbackView(context: Context) : LinearLayout(context) {
    private val prefs = AppPrefs.defaultInstance().keyboard
    private val listener = PreferenceDelegateProvider.OnChangeListener { refresh() }
    private val preview = Jv.text(context, "试按", 14f, Jv.ACCENT).apply {
        gravity = Gravity.CENTER
        setPadding(dp(16), dp(10), dp(24), 0)
        minimumHeight = dp(48)
        contentDescription = "试按一次，体验按键反馈"
        setOnKeyboardClickListener { }
    }
    private val vibration = toggle("按键振动", prefs.vibrateOnKeyPress) {
        InputFeedbackManager.keyPressVibrate(it)
    }
    private val levels = LinearLayout(context).apply {
        background = Jv.round(Jv.CARD_STRONG, dp(13))
        setPadding(dp(4), dp(4), dp(4), dp(4))
    }
    private val sound = toggle("按键音", prefs.soundOnKeyPress) { InputFeedbackManager.keyPressSound() }
    private val volumeRow = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(4), 0, dp(18), dp(6))
    }
    private val volume = SeekBar(context).apply {
        // 1–100%，静音用开关。保留高级设置中 0 代表系统默认音量的约定。
        max = 99
        contentDescription = "按键音量"
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
        thumbTintList = ColorStateList.valueOf(Jv.ACCENT)
        progressTintList = ColorStateList.valueOf(Jv.ACCENT)
    }
    private val percent = Jv.text(context, "", 14f, Jv.TEXT).apply {
        gravity = Gravity.END
        minWidth = dp(46)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    init {
        orientation = VERTICAL
        addView(
            LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(48)
                addView(Jv.sectionLabel(context, "按键反馈"), weighted())
                addView(preview)
            },
        )
        KeyVibrationPreset.entries.forEach { preset ->
            val label = when (preset) {
                KeyVibrationPreset.System -> "默认"
                KeyVibrationPreset.Light -> "轻"
                KeyVibrationPreset.Medium -> "中"
                KeyVibrationPreset.Strong -> "强"
            }
            val button = Jv.text(context, label, 15f).apply {
                gravity = Gravity.CENTER
                minimumHeight = dp(48)
                contentDescription = if (preset == KeyVibrationPreset.System) "系统默认振动" else "振动力度，$label"
                isSoundEffectsEnabled = false
                setOnClickListener {
                    prefs.setKeyVibration(preset.durationMs, preset.amplitude)
                    InputFeedbackManager.keyPressVibrate(this)
                }
            }
            levels.addView(button, weighted())
        }
        volume.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                private var dragging = false

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    dragging = true
                }

                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    showVolume(progress + 1)
                    // 触摸拖动只在松手时写入、试听。方向键和无障碍操作没有拖动回调。
                    if (!dragging) saveVolume()
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    dragging = false
                    saveVolume()
                }
            },
        )
        // SeekBar 会按滑块图标的高度测量，显式给足拖动区域。
        volumeRow.addView(volume, LayoutParams(0, dp(48), 1f))
        volumeRow.addView(percent)
        val card = Jv.card(context)
        card.addView(vibration)
        card.addView(
            levels,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(16), 0, dp(16), dp(14))
            },
        )
        card.addView(Jv.divider(context))
        card.addView(sound)
        card.addView(volumeRow)
        addView(card)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        prefs.registerOnChangeListener(listener)
        refresh()
    }

    override fun onDetachedFromWindow() {
        prefs.unregisterOnChangeListener(listener)
        super.onDetachedFromWindow()
    }

    private fun refresh() {
        vibration.isChecked = prefs.vibrateOnKeyPress.getValue()
        sound.isChecked = prefs.soundOnKeyPress.getValue()
        levels.isVisible = vibration.isChecked
        volumeRow.isVisible = sound.isChecked
        preview.isVisible = vibration.isChecked || sound.isChecked
        val active = KeyVibrationPreset.match(prefs.vibrationDuration.getValue(), prefs.vibrationAmplitude.getValue())
        vibration.text = if (active == null && vibration.isChecked) "按键振动 · 自定义" else "按键振动"
        KeyVibrationPreset.entries.forEachIndexed { i, preset ->
            val button = levels.getChildAt(i) as TextView
            val selected = preset == active
            button.isSelected = selected
            button.background = if (selected) Jv.round(Jv.SEGMENT, dp(10)) else null
            button.typeface = if (selected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            button.setTextColor(if (selected) Jv.ACCENT else Jv.TEXT)
        }
        val value = prefs.soundVolume.getValue().coerceIn(0, 100)
        volume.progress = (value - 1).coerceAtLeast(0)
        showVolume(value)
    }

    private fun showVolume(value: Int) {
        percent.text = if (value == 0 && !prefs.useCustomSoundEffect.getValue()) "系统默认" else "$value%"
        ViewCompat.setStateDescription(volume, percent.text)
    }

    private fun saveVolume() {
        prefs.soundVolume.setValue(volume.progress + 1)
        InputFeedbackManager.keyPressSound()
    }

    private fun toggle(
        label: String,
        pref: PreferenceDelegate<Boolean>,
        onEnable: (SwitchCompat) -> Unit,
    ) = SwitchCompat(context).apply {
        text = label
        textSize = 16f
        setTextColor(Jv.TEXT)
        setPadding(dp(18), dp(10), dp(18), dp(10))
        minimumHeight = dp(56)
        isSoundEffectsEnabled = false
        isHapticFeedbackEnabled = false
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Jv.ACCENT, JvColors.onAccent))
        trackTintList = ColorStateList(
            states,
            intArrayOf(ColorUtils.setAlphaComponent(Jv.ACCENT, 100), ColorUtils.setAlphaComponent(Jv.TEXT2, 110)),
        )
        setOnCheckedChangeListener { _, enabled ->
            // 从高级设置返回时同步界面，不触发试听。
            if (enabled == pref.getValue()) return@setOnCheckedChangeListener
            pref.setValue(enabled)
            if (enabled) onEnable(this)
        }
    }

    private fun dp(value: Int) = Jv.dp(context, value)

    private fun weighted() = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
}
