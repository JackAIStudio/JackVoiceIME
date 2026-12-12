/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * 常用短语存储（微信号、官网、手机号、邮箱等）。
 *
 * 独立于 [VoiceDictionary] 的云同步快照，避免影响既有桌面端词库格式；
 * 在主界面「词典 → 常用短语」编辑后，下一次按键立刻生效，无需重新部署 Rime。
 */
object QuickPhrases {
    private const val KEY_QUICK_PHRASES = "voice_quick_phrases_v1"

    @Volatile
    private var lastRaw: String? = null

    @Volatile
    private var cached: List<QuickPhrase> = emptyList()

    fun list(ctx: Context): List<QuickPhrase> {
        val raw = PreferenceManager.getDefaultSharedPreferences(ctx).getString(KEY_QUICK_PHRASES, null)
        if (raw == lastRaw) return cached
        val parsed = decode(raw)
        cached = parsed
        lastRaw = raw
        return parsed
    }

    /** 新增或覆盖同触发词的短语；触发词不合法或内容为空时返回 false。 */
    fun addOrUpdate(
        ctx: Context,
        trigger: String,
        content: String,
    ): Boolean {
        val t = QuickPhraseMatcher.normalizeTrigger(trigger)
        val c = content.trim()
        if (t.isEmpty() || c.isEmpty()) return false
        val current = list(ctx).toMutableList()
        val idx = current.indexOfFirst { it.trigger == t }
        if (idx >= 0) {
            current[idx] = QuickPhrase(t, c)
        } else {
            current += QuickPhrase(t, c)
        }
        save(ctx, current)
        return true
    }

    /** 编辑短语：如果触发词改了，先把旧触发词删掉再保存新的。 */
    fun update(
        ctx: Context,
        originalTrigger: String,
        trigger: String,
        content: String,
    ): Boolean {
        val newT = QuickPhraseMatcher.normalizeTrigger(trigger)
        val newC = content.trim()
        if (newT.isEmpty() || newC.isEmpty()) return false
        val oldT = QuickPhraseMatcher.normalizeTrigger(originalTrigger)
        val current = list(ctx).toMutableList()
        val oldIdx = current.indexOfFirst { it.trigger == oldT }
        if (oldT != newT) {
            // 如果新触发词已存在，合并覆盖到原位；否则原地替换，保持列表顺序稳定。
            current.removeAll { it.trigger == newT }
            val updatedOldIdx = current.indexOfFirst { it.trigger == oldT }
            if (updatedOldIdx >= 0) {
                current[updatedOldIdx] = QuickPhrase(newT, newC)
            } else {
                current += QuickPhrase(newT, newC)
            }
        } else if (oldIdx >= 0) {
            current[oldIdx] = QuickPhrase(newT, newC)
        } else {
            current += QuickPhrase(newT, newC)
        }
        save(ctx, current)
        return true
    }

    fun remove(
        ctx: Context,
        trigger: String,
    ): Boolean {
        val t = QuickPhraseMatcher.normalizeTrigger(trigger)
        if (t.isEmpty()) return false
        val current = list(ctx)
        val next = current.filterNot { it.trigger == t }
        if (next.size == current.size) return false
        save(ctx, next)
        return true
    }

    /** 当前输入命中的常用短语，供拼音与英文候选栏直接调用。 */
    fun match(
        ctx: Context,
        rawInput: String,
    ): List<QuickPhrase> = QuickPhraseMatcher.match(rawInput, list(ctx))

    private fun save(
        ctx: Context,
        phrases: List<QuickPhrase>,
    ) {
        val encoded = encode(phrases)
        PreferenceManager.getDefaultSharedPreferences(ctx).edit {
            putString(KEY_QUICK_PHRASES, encoded)
        }
        cached = phrases
        lastRaw = encoded
    }

    internal fun encode(phrases: List<QuickPhrase>): String {
        val arr = JSONArray()
        for (p in phrases) {
            arr.put(
                JSONObject()
                    .put("trigger", p.trigger)
                    .put("content", p.content),
            )
        }
        return arr.toString()
    }

    internal fun decode(raw: String?): List<QuickPhrase> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            val seen = HashSet<String>()
            val out = ArrayList<QuickPhrase>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val t = QuickPhraseMatcher.normalizeTrigger(obj.optString("trigger"))
                val c = obj.optString("content").trim()
                if (t.isNotEmpty() && c.isNotEmpty() && seen.add(t)) {
                    out += QuickPhrase(t, c)
                }
            }
            out
        }.getOrDefault(emptyList())
    }
}
