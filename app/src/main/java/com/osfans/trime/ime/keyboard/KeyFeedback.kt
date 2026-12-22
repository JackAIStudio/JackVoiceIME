/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

/** 直接复用高级设置的两项参数。没有振幅控制的马达也能靠时长区分三档。 */
internal enum class KeyVibrationPreset(val durationMs: Int, val amplitude: Int) {
    System(0, 0),
    Light(8, 80),
    Medium(14, 155),
    Strong(20, 235),
    ;

    companion object {
        /** 时长为零时实际走系统按键触感。其他未匹配的组合是用户的自定义值。 */
        fun match(durationMs: Int, amplitude: Int): KeyVibrationPreset? =
            if (durationMs == 0) System else entries.find { it.durationMs == durationMs && it.amplitude == amplitude }
    }
}

/** 老版高级设置中，零表示调用 AudioManager 的系统默认音量，SoundPool 则表示静音。 */
internal fun keySoundGain(volume: Int, custom: Boolean): Float =
    if (volume == 0 && !custom) -1f else volume.coerceIn(0, 100) / 100f
