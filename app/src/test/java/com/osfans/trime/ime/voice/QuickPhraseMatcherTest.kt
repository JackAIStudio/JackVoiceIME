/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.osfans.trime.core.CandidateProto
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe

class QuickPhraseMatcherTest :
    FunSpec({
        val sample =
            listOf(
                QuickPhrase("wx", "jack_wu_88"),
                QuickPhrase("gw", "https://jackwu.dev"),
                QuickPhrase("sj", "13800138000"),
                QuickPhrase("weixin", "jack_work_wx"),
            )

        test("触发码规范化：支持 2–24 位字母数字并统一小写，拒绝过短和特殊符号") {
            QuickPhraseMatcher.normalizeTrigger(" WX ") shouldBe "wx"
            QuickPhraseMatcher.normalizeTrigger("wx1") shouldBe "wx1"
            QuickPhraseMatcher.normalizeTrigger("w") shouldBe ""
            QuickPhraseMatcher.normalizeTrigger("wx_1") shouldBe ""
            QuickPhraseMatcher.normalizeTrigger("微信") shouldBe ""
            QuickPhraseMatcher.normalizeTrigger("a".repeat(25)) shouldBe ""
        }

        test("单字母绝不触发短语，避免打扰平时打字") {
            QuickPhraseMatcher.match("w", sample).shouldBeEmpty()
            QuickPhraseMatcher.match("g", sample).shouldBeEmpty()
        }

        test("只做触发码精确匹配，且容忍 Rime 分音空格和光标符；敲前缀不提前弹窗") {
            QuickPhraseMatcher.match("w x", sample).map { it.content } shouldBe listOf("jack_wu_88")
            QuickPhraseMatcher.match("weixin‸", sample).map { it.content } shouldBe listOf("jack_work_wx")
            // 仅敲了 3+ 位触发码的前缀，不应提前抢占正常候选
            QuickPhraseMatcher.match("wei", sample).shouldBeEmpty()
            QuickPhraseMatcher.match("we", sample).shouldBeEmpty()
        }

        test("仅匹配内容开头但未完整命中触发码时不误弹") {
            QuickPhraseMatcher.match("jac", sample).shouldBeEmpty()
            QuickPhraseMatcher.match("jackwu", sample).shouldBeEmpty()
        }

        test("未命中的普通双字母（如 cy）不再强行弹出全部短语，避免打扰正常输入") {
            QuickPhraseMatcher.match("cy", sample).shouldBeEmpty()
        }

        test("已选了半截汉字的混合 preedit 不触发短语，防止清组合时误删已选字") {
            QuickPhraseMatcher.cleanQuery("你好 wx") shouldBe ""
            QuickPhraseMatcher.match("你好 wx", sample).shouldBeEmpty()
        }

        test("拼音候选合并：保留 Rime 首候选在 0 位防空格误触，短语插第 2 位且 rimeIndex 不错位") {
            val rime =
                arrayOf(
                    CandidateProto("微信", "", ""),
                    CandidateProto("危险", "", ""),
                    CandidateProto("文学", "", ""),
                )
            val hits = QuickPhraseMatcher.match("wx", sample)
            val merged = QuickPhraseMatcher.mergeWithPinyin(rime, rimeHighlighted = 0, phrases = hits)

            merged.insertedPhraseCount shouldBe 1
            merged.highlighted shouldBe 0
            merged.items.map { it.displayText } shouldBe listOf("微信", "jack_wu_88", "危险", "文学")
            merged.items[0].isPhrase shouldBe false
            merged.items[0].rimeIndex shouldBe 0
            merged.items[1].isPhrase shouldBe true
            merged.items[1].rimeIndex shouldBe null
            merged.items[1].commitText shouldBe "jack_wu_88"
            merged.items[2].rimeIndex shouldBe 1
            merged.items[3].rimeIndex shouldBe 2
        }

        test("拼音高亮非首位时顺延偏移；Rime 无候选时短语直接占首位") {
            val rime = arrayOf(CandidateProto("微信", "", ""), CandidateProto("危险", "", ""))
            val hits = listOf(QuickPhrase("wx", "jack_wu_88"))
            val shifted = QuickPhraseMatcher.mergeWithPinyin(rime, rimeHighlighted = 1, phrases = hits)
            shifted.highlighted shouldBe 2

            val emptyRime = QuickPhraseMatcher.mergeWithPinyin(emptyArray(), rimeHighlighted = 0, phrases = hits)
            emptyRime.highlighted shouldBe 0
            emptyRime.insertedPhraseCount shouldBe 1
            emptyRime.items.map { it.commitText } shouldBe listOf("jack_wu_88")
        }

        test("英文候选合并：命中的短语排首位，英文词紧随其后并忽略大小写去重") {
            val hits = listOf(QuickPhrase("gw", "https://jackwu.dev"), QuickPhrase("wk", "Work"))
            val merged = QuickPhraseMatcher.mergeWithEnglish(listOf("work", "world"), hits)

            merged.highlighted shouldBe 0
            merged.insertedPhraseCount shouldBe 2
            merged.items.map { it.commitText } shouldBe listOf("https://jackwu.dev", "Work", "world")
            merged.items[0].isPhrase shouldBe true
            merged.items[2].isPhrase shouldBe false
        }

        test("拼音模式下无中文候选但有大写组合（如 JACK）：兜底展示原文确认项，不悬空") {
            val merged =
                QuickPhraseMatcher.mergeWithPinyin(
                    rimeCandidates = emptyArray(),
                    rimeHighlighted = 0,
                    phrases = emptyList(),
                    rawPreedit = "JACK",
                )
            merged.highlighted shouldBe 0
            merged.insertedPhraseCount shouldBe 1
            merged.items.map { it.commitText } shouldBe listOf("JACK")
            merged.items[0].isPhrase shouldBe true

            // 若同时命中常用短语且原串含大写，保留原串排首位，短语紧跟在后
            val withPhrase =
                QuickPhraseMatcher.mergeWithPinyin(
                    rimeCandidates = emptyArray(),
                    rimeHighlighted = 0,
                    phrases = listOf(QuickPhrase("wx", "jack_wu_88")),
                    rawPreedit = "Jack",
                )
            withPhrase.items.map { it.commitText } shouldBe listOf("Jack", "jack_wu_88")
        }

        test("多行短语展示时压成单行，但 commitText 保持完整原文") {
            val multi = listOf(QuickPhrase("dz", "杭州市西湖区\n文三路 1 号"))
            val merged = QuickPhraseMatcher.mergeWithEnglish(emptyList(), multi)
            merged.items[0].displayText shouldBe "杭州市西湖区 文三路 1 号"
            merged.items[0].commitText shouldBe "杭州市西湖区\n文三路 1 号"
        }
    })
