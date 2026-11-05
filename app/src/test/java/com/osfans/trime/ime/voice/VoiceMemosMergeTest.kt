/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

/**
 * 待办同步的合并规则。
 *
 * 这条规则最容易写反，而且写反了**不会报错**——只会让「在 Mac 上勾掉的待办
 * 下次同步又变回未完成」。所以单独钉一遍。
 */
class VoiceMemosMergeTest :
    BehaviorSpec({
        fun memo(
            id: String,
            text: String,
            at: Long,
            completed: Boolean = false,
        ) = VoiceMemos.Memo(id = id, text = text, createdAtMs = at, completed = completed)

        Given("本地和云端有同一个 id") {
            Then("以云端为准——状态是 Mac 在维护的") {
                val local = memo("a", "手机上记的", 10, completed = false)
                val remote = memo("a", "手机上记的", 10, completed = true)
                val merged = VoiceMemosSyncClient.merge(listOf(local), listOf(remote))
                merged.size shouldBe 1
                // 反了就会出现「在 Mac 上勾掉，手机一同步又活过来」。
                merged[0].completed shouldBe true
            }
        }

        Given("云端有本地没有的") {
            Then("并进来——那是 Mac 上记的，或者别的设备记的") {
                val local = memo("a", "手机的", 10)
                val remote = memo("b", "Mac 的", 20)
                val merged = VoiceMemosSyncClient.merge(listOf(local), listOf(remote))
                merged.size shouldBe 2
                merged.map { it.id }.toSet() shouldBe setOf("a", "b")
            }
        }

        Given("本地有云端没有的") {
            Then("也留着——这一轮之后会被推上去") {
                val local = memo("new", "刚记的", 30)
                val merged = VoiceMemosSyncClient.merge(listOf(local), emptyList())
                merged.size shouldBe 1
                merged[0].id shouldBe "new"
            }
        }

        Given("两边都空") {
            Then("结果也是空") {
                VoiceMemosSyncClient.merge(emptyList(), emptyList()) shouldBe emptyList()
            }
        }

        Given("合并结果排序") {
            Then("按时间倒序，最新的在最前面") {
                val local = listOf(memo("old", "旧的", 10))
                val remote = listOf(memo("new", "新的", 99))
                val merged = VoiceMemosSyncClient.merge(local, remote)
                merged.map { it.id } shouldBe listOf("new", "old")
            }
        }

        Given("序列化成云端形状") {
            Then("带 format 标识，字段与 Mac 端逐字对齐") {
                val json =
                    VoiceMemosSyncClient.encode(
                        listOf(memo("a", "买牛奶", 10)),
                    )
                json.contains("\"format\":\"${VoiceMemosSyncClient.FORMAT}\"") shouldBe true
                json.contains("\"id\":\"a\"") shouldBe true
                json.contains("\"createdAtMs\":10") shouldBe true
                json.contains("\"source\":\"${VoiceMemos.SOURCE_PHONE}\"") shouldBe true
            }
        }
    })
