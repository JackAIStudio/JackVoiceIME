/*
 * SPDX-FileCopyrightText: 2015 - 2026 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.data.theme

import com.osfans.trime.data.theme.model.KeyActionToken
import com.osfans.trime.data.theme.model.TextKeyboard
import com.osfans.trime.ime.keyboard.popupChoices
import com.osfans.trime.ime.keyboard.popupToken
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

/**
 * Golden tests for the shipped themes: parse + decode, key fields compared against the
 * source files value by value.
 *
 * - tongwenfeng.trime.yaml: no librime DSL; decodes as-is, covering anchors/aliases
 *   (style values via `*hgap`/`*jpgd4`/...) and flow mappings (`preset_keys`/`keys`).
 * - trime.yaml: two `__include` entries (librime DSL), expanded by [ThemeDslExpander] before
 *   decoding: `letter` inherits /preset_keyboards/default, `scj6` is a copy of cangjie5.
 */
class ThemeGoldenTest :
    BehaviorSpec({
        Given("the built-in tongwenfeng.trime.yaml") {
            val theme = ThemeTestSupport.decodeBuiltinTheme("tongwenfeng.trime.yaml")

            When("the whole file is decoded") {
                Then("theme header and style scalars are preserved") {
                    theme.name shouldBe "标准"
                    val style = theme.style
                    style.autoCaps shouldBe false
                    style.candidateTextSize shouldBe 18f
                    style.keyTextSize shouldBe 24f
                    style.keyWidth shouldBe 10f
                    style.keyboardHeight shouldBe 250
                    style.keyboardHeightLand shouldBe 200
                }

                Then("style values referenced through anchors/aliases resolve to the anchored values") {
                    // File defines height: {4: &jpgd4 48}, 6: &hgap 4, 7: &sgap 12, 1: &round1 6;
                    // style references them via *jpgd4 / *hgap / *sgap / *round1.
                    val style = theme.style
                    style.keyHeight shouldBe 48
                    style.horizontalGap shouldBe 4
                    style.verticalGap shouldBe 12
                    style.roundCorner shouldBe 6f
                }

                Then("enter labels are decoded") {
                    val enterLabel = theme.style.enterLabels
                    enterLabel.go shouldBe "前往"
                    enterLabel.done shouldBe "完成"
                    enterLabel.default shouldBe "Enter"
                }

                Then("all 50 preset keyboards are decoded") {
                    theme.presetKeyboards.size shouldBe 50
                    theme.presetKeyboards shouldContainKey "default"
                    theme.presetKeyboards shouldContainKey "letter"
                    theme.presetKeyboards shouldContainKey "number"
                    theme.presetKeyboards shouldContainKey "bqrw1"
                }

                Then("every preset keyboard decodes at least one key") {
                    theme.presetKeyboards.filterValues { it.keys.isEmpty() }.keys shouldBe emptySet()
                }

                Then("the default keyboard decodes keys incl. inline flow mappings and per-key colors") {
                    val keyboard = theme.presetKeyboards.getValue("default")
                    keyboard.name shouldBe "26键默认布局"
                    keyboard.author shouldBe "暖暖"
                    keyboard.width shouldBe 10f
                    keyboard.asciiMode shouldBe 0
                    keyboard.keys.size shouldBe 37
                    val firstKey = keyboard.keys.first()
                    firstKey.click shouldBe KeyActionToken.Plain("q")
                    firstKey.longClick shouldBe KeyActionToken.Plain("1")
                    firstKey.keyBackColor shouldBe "bh1"
                    firstKey.keyTextColor shouldBe "th1"
                }

                Then("all 46 color schemes are decoded, with the default scheme intact") {
                    theme.presetColorSchemes.size shouldBe 46
                    val defaultScheme = theme.presetColorSchemes.entries.first { it.key == "default" }
                    defaultScheme.value["name"] shouldBe "标准配色！"
                    defaultScheme.value["dark_scheme"] shouldBe "steam"
                }

                Then("fallback colors override table is decoded") {
                    theme.fallbackColors shouldBe mapOf("candidate_text_color" to "text_color")
                }

                Then("preset keys with inline maps are decoded") {
                    theme.presetKeys shouldContainKey "BRIGHTNESS_DOWN"
                    val brightnessDown = theme.presetKeys.getValue("BRIGHTNESS_DOWN")
                    brightnessDown.label shouldBe "亮度-"
                    brightnessDown.send shouldBe "BRIGHTNESS_DOWN"
                }
            }
        }

        Given("the built-in trime.yaml (with its two __include entries expanded)") {
            val theme = ThemeTestSupport.decodeBuiltinTheme("trime.yaml")

            When("the whole file is decoded") {
                Then("theme header and style scalars are preserved") {
                    theme.name shouldBe "預設"
                    val style = theme.style
                    style.candidateTextSize shouldBe 22f
                    style.keyHeight shouldBe 44
                    style.horizontalGap shouldBe 7
                }

                Then("color schemes and preset keys are decoded") {
                    theme.presetColorSchemes.size shouldBe 38
                    // 112 = 上游的 111 个 + 我们加的 Keyboard_emoji（底行那颗表情键）
                    theme.presetKeys.size shouldBe 112
                    val brightnessDown = theme.presetKeys.getValue("BRIGHTNESS_DOWN")
                    brightnessDown.label shouldBe "亮度-"
                    brightnessDown.send shouldBe "BRIGHTNESS_DOWN"
                }

                Then("the default scheme has a dark counterpart for the global dark mode") {
                    theme.presetColorSchemes shouldContainKey "jv_dark"
                    theme.presetColorSchemes.getValue("default")["dark_scheme"] shouldBe "jv_dark"
                }

                // 回归：数字页只是换键面，不许改语言。以前 symbols/symbols2 写了
                // ascii_mode: 1，点一下 123 就把中文强制切成英文；左下角那颗键
                // 又标成「拼音」，看着像语言开关，回字母时把英文强制切回中文。
                Then("the number pages neither switch language nor pretend to") {
                    listOf("symbols", "symbols2").forEach { id ->
                        val page = theme.presetKeyboards.getValue(id)
                        page.resetAsciiMode shouldBe false
                        page.keys.none { it.click == KeyActionToken.Plain("Mode_switch") } shouldBe true
                    }

                    val backToLetters = theme.presetKeys.getValue("Keyboard_letters")
                    backToLetters.label shouldBe "字母"
                    backToLetters.toggle shouldBe ""
                    backToLetters.select shouldBe ".default"

                    // 语言切换只留在顶栏胶囊里
                    theme.presetKeys.getValue("Mode_switch").toggle shouldBe "ascii_mode"
                }

                Then("both symbol pages commit the displayed punctuation in Pinyin and English") {
                    fun symbols(id: String, ascii: Boolean): List<String> =
                        theme.presetKeyboards.getValue(id).keys.mapNotNull { key ->
                            val action = if (ascii) key.ascii ?: key.click else key.click
                            val token = action as? KeyActionToken.Inline ?: return@mapNotNull null
                            val symbol = requireNotNull(token.commit)
                            token.label shouldBe symbol
                            theme.resolveAction(token).commit shouldBe symbol
                            symbol
                        }

                    symbols("symbols", false) shouldBe "- / ： ； （ ） ￥ @ “ ” 。 ， 、 ？ ！ .".split(" ")
                    symbols("symbols", true) shouldBe "- / : ; ( ) $ @ \" ' ... , _ ? ! .".split(" ")
                    symbols("symbols2", false) shouldBe "【 】 ｛ ｝ # % ^ * + = _ —— \\ ｜ ～ 《 》 € & . …… ， ‘ ’ ？ ！".split(" ")
                    symbols("symbols2", true) shouldBe "[ ] { } # % ^ * + = _ - \\ | ~ < > € & . ... , ` ' ? !".split(" ")
                }

                Then("the same bar key inserts exactly one character with the width of the current mode") {
                    val key = theme.presetKeyboards.getValue("symbols2").keys.single {
                        (it.click as? KeyActionToken.Inline)?.commit == "\uFF5C"
                    }
                    val pinyin = theme.resolveAction(requireNotNull(key.click)).commit
                    val english = theme.resolveAction(requireNotNull(key.ascii)).commit
                    "我${pinyin}爱你" shouldBe "我｜爱你"
                    "我${english}爱你" shouldBe "我|爱你"
                }

                Then("English has every ASCII punctuation mark, including the backtick") {
                    val punctuation = ('!'..'~').filterNot { it.isLetterOrDigit() }.map { it.toString() }
                    val english = listOf("symbols", "symbols2").flatMap { id ->
                        theme.presetKeyboards.getValue(id).keys.mapNotNull {
                            ((it.ascii ?: it.click) as? KeyActionToken.Inline)?.commit
                        }
                    }
                    (punctuation - english.toSet()) shouldBe emptyList()
                }

                Then("symbol alternatives commit literally and omit the active key in both languages") {
                    val keys = listOf("symbols", "symbols2").flatMap { theme.presetKeyboards.getValue(it).keys }
                    for (key in keys.filter { it.popup.isNotEmpty() }) {
                        for (action in listOfNotNull(key.click, key.ascii)) {
                            val primary = theme.resolveAction(action).commit
                            val choices = popupChoices(key.popup, primary)
                            choices.isNotEmpty() shouldBe true
                            (primary in choices) shouldBe false
                            for (value in choices) {
                                theme.resolveAction(popupToken(value, primary)).commit shouldBe value
                            }
                        }
                    }

                    fun variants(symbol: String): List<String> {
                        val key = keys.first { key ->
                            listOfNotNull(key.click, key.ascii).any { (it as? KeyActionToken.Inline)?.commit == symbol }
                        }
                        return popupChoices(key.popup, symbol)
                    }
                    variants("：") shouldBe listOf(":")
                    variants(":") shouldBe listOf("：")
                    variants("（") shouldBe listOf("(")
                    variants("￥").first() shouldBe "$"
                    variants("｜").containsAll(listOf("·", "|")) shouldBe true
                    variants("|").containsAll(listOf("·", "｜")) shouldBe true
                    variants("\\").containsAll(listOf("、", "＼")) shouldBe true
                    variants("^").first() shouldBe "^^"
                    variants("——").first() shouldBe "—"
                    variants("……").first() shouldBe "…"
                    with(theme.style) {
                        (popupWidth > 0 && popupHeight > 0 && popupKeyHeight > 0 && popupTextSize > 0f) shouldBe true
                    }
                }

                Then("all 19 plain keyboards are decoded with their keys") {
                    theme.presetKeyboards.size shouldBe 19
                    theme.presetKeyboards shouldContainKey "default"
                    theme.presetKeyboards shouldContainKey "qwerty0"
                    theme.presetKeyboards shouldContainKey "cangjie5"
                    theme.presetKeyboards shouldContainKey "array30"

                    val default = theme.presetKeyboards.getValue("default")
                    default.name shouldBe "預設40鍵"
                    default.width shouldBe 10f
                    default.height shouldBe 44f
                    default.lock shouldBe true
                    default.asciiMode shouldBe 0
                    default.keys.size shouldBe 47
                    default.keys.first().click shouldBe
                        KeyActionToken.Plain("1")
                    default.keys.first().longClick shouldBe
                        KeyActionToken.Plain("!")

                    val qwerty0 = theme.presetKeyboards.getValue("qwerty0")
                    qwerty0.labelTransform shouldBe TextKeyboard.LabelTransform.UPPERCASE
                }

                Then("the __include 'letter' keyboard inherits the default keyboard and overrides its own keys") {
                    val letter = theme.presetKeyboards.getValue("letter")
                    val default = theme.presetKeyboards.getValue("default")
                    letter.asciiMode shouldBe 1
                    letter.resetAsciiMode shouldBe true
                    letter.lock shouldBe false
                    letter.name shouldBe default.name
                    letter.width shouldBe default.width
                    letter.height shouldBe default.height
                    letter.keys.size shouldBe default.keys.size
                    letter.keys.first().click shouldBe default.keys.first().click
                }

                Then("the pure __include 'scj6' keyboard equals cangjie5") {
                    theme.presetKeyboards.getValue("scj6") shouldBe
                        theme.presetKeyboards.getValue("cangjie5")
                }
            }
        }
    })
