/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.keyboard

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class KeyFeedbackTest :
    BehaviorSpec({
        Given("已有的按键振动设置") {
            Then("时长为零沿用系统键盘触感，忽略旧的振幅") {
                KeyVibrationPreset.match(0, 0) shouldBe KeyVibrationPreset.System
                KeyVibrationPreset.match(0, 120) shouldBe KeyVibrationPreset.System
            }
            Then("高级设置里单独调过的参数不会被误判为预设") {
                KeyVibrationPreset.match(37, 113) shouldBe null
                KeyVibrationPreset.match(KeyVibrationPreset.Light.durationMs, 0) shouldBe null
            }
            Then("每档都能从原有的时长和振幅读回，弱到强在不支持调振幅的设备上也有区别") {
                val levels = KeyVibrationPreset.entries
                levels.forEach {
                    KeyVibrationPreset.match(it.durationMs, it.amplitude) shouldBe it
                }
                levels.zipWithNext().forEach { (a, b) ->
                    (b.durationMs in (a.durationMs + 1)..100) shouldBe true
                    (b.amplitude in (a.amplitude + 1)..255) shouldBe true
                }
            }
        }

        Given("按键音的音量") {
            Then("音量转换为单次播放的增益，最大不超过 1") {
                keySoundGain(10, custom = false) shouldBe 0.1f
                keySoundGain(70, custom = true) shouldBe 0.7f
                keySoundGain(100, custom = false) shouldBe 1f
                keySoundGain(125, custom = true) shouldBe 1f
            }
            Then("保留高级设置里零值的语义，系统音使用默认音量，自定义音效静音") {
                keySoundGain(0, custom = false) shouldBe -1f
                keySoundGain(0, custom = true) shouldBe 0f
            }
        }
    })
