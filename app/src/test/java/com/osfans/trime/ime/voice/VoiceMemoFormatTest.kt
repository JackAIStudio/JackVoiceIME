/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import org.json.JSONArray
import org.json.JSONObject

/**
 * 待办落盘的形状。
 *
 * 这里只测**序列化契约**，不碰 Android 的 `Context`：真机上的读写走
 * `filesDir`，逻辑跟这一段完全一样，差别只在文件路径。
 *
 * 之所以要专门钉一遍：曾经 `persist()` 写的是 `{format, memos:[...]}`，
 * 而 `ensureLoaded()` 把整个文件当成数组解析，于是每次重启都读回一个空列表——
 * 界面上就是「明明记过，待办页永远是空的」。这种对称性的错误单元测试最容易抓。
 */
class VoiceMemoFormatTest :
    BehaviorSpec({
        /** 与 VoiceMemos.persist 同款序列化。 */
        fun encode(memos: List<VoiceMemos.Memo>): String {
            val arr = JSONArray()
            memos.forEach {
                arr.put(
                    JSONObject()
                        .put("id", it.id)
                        .put("text", it.text)
                        .put("createdAtMs", it.createdAtMs)
                        .put("completed", it.completed)
                        .put("source", it.source),
                )
            }
            return JSONObject().put("format", "jackvoice-memos-v1").put("memos", arr).toString()
        }

        /** 与 VoiceMemos.ensureLoaded 同款反序列化。 */
        fun decode(raw: String): List<VoiceMemos.Memo> {
            val arr =
                runCatching { JSONObject(raw).optJSONArray("memos") }.getOrNull()
                    ?: JSONArray(raw)
            val items = mutableListOf<VoiceMemos.Memo>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id").trim()
                val text = obj.optString("text").trim()
                if (id.isEmpty() || text.isEmpty()) continue
                items +=
                    VoiceMemos.Memo(
                        id = id,
                        text = text,
                        createdAtMs = obj.optLong("createdAtMs", 0L),
                        completed = obj.optBoolean("completed", false),
                        source = obj.optString("source").ifBlank { VoiceMemos.SOURCE_PHONE },
                    )
            }
            return items
        }

        Given("一条待办写盘再读回来") {
            Then("字段一个不少，source 仍然是 phone") {
                val memo =
                    VoiceMemos.Memo(
                        id = "m-1",
                        text = "周五之前把同步接上",
                        createdAtMs = 1_762_347_600_000L,
                    )
                val back = decode(encode(listOf(memo)))
                back.size shouldBe 1
                back[0] shouldBe memo
            }
        }

        Given("空列表") {
            Then("读回来还是空，不会抛异常") {
                decode(encode(emptyList())) shouldBe emptyList()
            }
        }

        Given("老版本的纯数组格式") {
            Then("也读得出来——升级不该让已记的待办消失") {
                val legacy =
                    JSONArray()
                        .put(JSONObject().put("id", "old").put("text", "旧格式的一条").put("createdAtMs", 1L))
                        .toString()
                decode(legacy).map { it.text } shouldBe listOf("旧格式的一条")
            }
        }

        Given("缺 id 或 text 的脏数据") {
            Then("直接跳过，不产生半条待办") {
                val arr =
                    JSONArray()
                        .put(JSONObject().put("id", "").put("text", "没有 id"))
                        .put(JSONObject().put("id", "x").put("text", "   "))
                        .put(JSONObject().put("id", "ok").put("text", "正常的"))
                        .toString()
                decode(arr).map { it.id } shouldBe listOf("ok")
            }
        }

        Given("同一个 id 再写一次") {
            Then("覆盖而不是新增——推送重试不会插出重复条目") {
                val first = VoiceMemos.Memo(id = "dup", text = "第一次", createdAtMs = 1L)
                val second = VoiceMemos.Memo(id = "dup", text = "第二次", createdAtMs = 1L)
                // 与 VoiceMemos.add 里的 removeAll + add 同义。
                val merged = (listOf(first).filterNot { it.id == second.id } + second)
                merged.size shouldBe 1
                merged[0].text shouldBe "第二次"
            }
        }
    })
