/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.osfans.trime.core.CandidateProto
import java.util.Locale

/**
 * 一条常用短语：敲 [trigger]（如 `wx`、`gw`、`sj`）或内容开头即可在候选栏一键上屏 [content]。
 */
data class QuickPhrase(
    val trigger: String,
    val content: String,
)

/**
 * 合并进候选栏后的统一条目。
 *
 * - [isPhrase] 为 true：本地快捷短语，点选后直接提交完整 [commitText]；
 * - [isPhrase] 为 false：原有候选（Rime 中文候选带 [rimeIndex]，英文补全候选带 [commitText]）。
 */
data class MergedCandidate(
    val displayText: String,
    val commitText: String,
    val rimeIndex: Int? = null,
    val isPhrase: Boolean = false,
)

/** 候选合并结果：既管展示列表，也管插入短语数量，保证展开面板分页与全局下标不错位。 */
data class CandidateMergeResult(
    val items: List<MergedCandidate>,
    val highlighted: Int,
    val insertedPhraseCount: Int,
) {
    fun toProtos(): Array<CandidateProto> =
        items.map { CandidateProto(it.displayText, "", "") }.toTypedArray()
}

/**
 * 常用短语匹配与候选合并引擎（纯逻辑，不碰 Android / Rime）。
 *
 * 设计原则：
 * - 至少 2 个字符才触发，单字母绝不打扰正常打字；
 * - **只做触发码精确匹配（`trigger == query`）**：设了 3 位触发码时，敲前 2 位绝不提前弹窗抢占正常候选；
 * - 拼音模式下保留 Rime 首候选在首位（按空格永不误上短语），短语紧随其后排在第 2 位；
 * - 英文模式下按空格不选候选，命中的短语直接排首位，方便点选；
 * - 忘记简码时，在语音面板或键盘左上角双击「JackVoice」即可直接呼出全部短语面板。
 */
object QuickPhraseMatcher {
    const val MIN_TRIGGER_LENGTH = 2
    const val MAX_TRIGGER_LENGTH = 24

    /** 规范化触发词：去首尾空白、转小写；含非 ASCII 字母/数字或长度越界时返回空串。 */
    fun normalizeTrigger(raw: String): String {
        val cleaned = raw.trim().lowercase(Locale.ROOT)
        if (cleaned.length !in MIN_TRIGGER_LENGTH..MAX_TRIGGER_LENGTH) return ""
        if (!cleaned.all { it in 'a'..'z' || it in '0'..'9' }) return ""
        return cleaned
    }

    fun isValidTrigger(raw: String): Boolean = normalizeTrigger(raw).isNotEmpty()

    /**
     * 把拼音预编辑或英文词干洗成可匹配的查询串。
     *
     * 如果包含非 ASCII 字符（例如拼音里已经选了一半汉字变成 `你好 wx`），直接返回空串——
     * 避免此时点短语把已选的那半截汉字冲掉。
     */
    fun cleanQuery(rawInput: String): String {
        val stripped = rawInput.replace(" ", "").replace("‸", "").trim()
        if (stripped.isEmpty()) return ""
        if (!stripped.all { it.code < 128 && it.isLetterOrDigit() }) return ""
        return stripped.lowercase(Locale.ROOT)
    }

    /** 按当前输入精确匹配常用短语触发码，保持用户列表顺序，绝不因前缀匹配提前打扰正常打字。 */
    fun match(
        rawInput: String,
        phrases: List<QuickPhrase>,
    ): List<QuickPhrase> {
        if (phrases.isEmpty()) return emptyList()
        val query = cleanQuery(rawInput)
        if (query.length < MIN_TRIGGER_LENGTH) return emptyList()
        return phrases.filter { it.trigger.lowercase(Locale.ROOT) == query }
    }

    /**
     * 把命中的常用短语合并进中文 Rime 候选列表。
     *
     * 当 Rime 正在组合（[rawPreedit] 非空，例如拼音模式下按大写敲出 `JACK`、网址或邮箱）
     * 却没有产生中文候选时，补一条原文确认项，避免输入框带下划线和气泡悬空、顶栏既无候选也无 ✕。
     */
    fun mergeWithPinyin(
        rimeCandidates: Array<CandidateProto>,
        rimeHighlighted: Int,
        phrases: List<QuickPhrase>,
        rawPreedit: String = "",
    ): CandidateMergeResult {
        val raw = rawPreedit.replace(" ", "").replace("‸", "").trim()
        if (rimeCandidates.isEmpty()) {
            if (phrases.isEmpty() && raw.isEmpty()) {
                return CandidateMergeResult(items = emptyList(), highlighted = 0, insertedPhraseCount = 0)
            }
            val items = ArrayList<MergedCandidate>(phrases.size + 1)
            val seen = HashSet<String>()
            val preferRawFirst = raw.isNotEmpty() && raw.any { it in 'A'..'Z' }
            if (preferRawFirst && seen.add(raw)) {
                items += rawEntry(raw)
            }
            for (phrase in phrases) {
                if (seen.add(phrase.content)) {
                    items += phraseEntry(phrase)
                }
            }
            if (!preferRawFirst && raw.isNotEmpty() && seen.add(raw)) {
                items += rawEntry(raw)
            }
            return CandidateMergeResult(items = items, highlighted = 0, insertedPhraseCount = items.size)
        }

        if (phrases.isEmpty()) {
            val items =
                rimeCandidates.mapIndexed { i, c ->
                    MergedCandidate(displayText = c.text, commitText = c.text, rimeIndex = i, isPhrase = false)
                }
            return CandidateMergeResult(items = items, highlighted = rimeHighlighted, insertedPhraseCount = 0)
        }

        val items = ArrayList<MergedCandidate>(rimeCandidates.size + phrases.size)

        // 首候选保持为 Rime 第 0 项，确保空格永远按原习惯选汉字，绝不误上短语。
        val first = rimeCandidates[0]
        items += MergedCandidate(displayText = first.text, commitText = first.text, rimeIndex = 0, isPhrase = false)

        var inserted = 0
        for (phrase in phrases) {
            if (phrase.content == first.text) continue
            items += phraseEntry(phrase)
            inserted++
        }

        for (i in 1 until rimeCandidates.size) {
            val c = rimeCandidates[i]
            items += MergedCandidate(displayText = c.text, commitText = c.text, rimeIndex = i, isPhrase = false)
        }

        val highlighted = if (rimeHighlighted <= 0) 0 else rimeHighlighted + inserted
        return CandidateMergeResult(items = items, highlighted = highlighted, insertedPhraseCount = inserted)
    }

    /** 把命中的常用短语合并进英文补全候选列表（短语排首位，英文词紧随其后并去重）。 */
    fun mergeWithEnglish(
        englishWords: List<String>,
        phrases: List<QuickPhrase>,
    ): CandidateMergeResult {
        if (phrases.isEmpty() && englishWords.isEmpty()) {
            return CandidateMergeResult(items = emptyList(), highlighted = 0, insertedPhraseCount = 0)
        }
        val items = ArrayList<MergedCandidate>(phrases.size + englishWords.size)
        val seen = HashSet<String>()
        var inserted = 0
        for (phrase in phrases) {
            val key = phrase.content.lowercase(Locale.ROOT)
            if (seen.add(key)) {
                items += phraseEntry(phrase)
                inserted++
            }
        }
        for (word in englishWords) {
            if (seen.add(word.lowercase(Locale.ROOT))) {
                items += MergedCandidate(displayText = word, commitText = word, rimeIndex = null, isPhrase = false)
            }
        }
        return CandidateMergeResult(items = items, highlighted = 0, insertedPhraseCount = inserted)
    }

    /** 展示在候选格里的文本：把多行压成单行，超长截断交给 TextView 的 ellipsize。 */
    fun displayTextFor(content: String): String =
        content.replace('\r', ' ').replace('\n', ' ').trim()

    private fun phraseEntry(phrase: QuickPhrase): MergedCandidate =
        MergedCandidate(
            displayText = displayTextFor(phrase.content),
            commitText = phrase.content,
            rimeIndex = null,
            isPhrase = true,
        )

    private fun rawEntry(raw: String): MergedCandidate =
        MergedCandidate(
            displayText = displayTextFor(raw),
            commitText = raw,
            rimeIndex = null,
            isPhrase = true,
        )
}
