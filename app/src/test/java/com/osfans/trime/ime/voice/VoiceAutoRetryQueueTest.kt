/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

class VoiceAutoRetryQueueTest :
    BehaviorSpec({
        Given("弱网自动补传队列") {
            Then("最新入队的排在最前，重复入队去重并保留待办标记") {
                val q = VoiceAutoRetryQueue()
                q.enqueue("e1", shouldFileAsMemo = false, nowMs = 1_000L)
                q.enqueue("e2", shouldFileAsMemo = false, nowMs = 2_000L)
                q.enqueue("e1", shouldFileAsMemo = true, nowMs = 3_000L)

                q.snapshot().map { it.entryId } shouldBe listOf("e2", "e1")
                q.snapshot().first { it.entryId == "e1" }.shouldFileAsMemo shouldBe true
            }

            Then("网络失败后按指数退避，网络恢复调用 resetBackoff 立刻可重试") {
                val q = VoiceAutoRetryQueue()
                val t0 = 10_000L
                q.enqueue("e1", shouldFileAsMemo = false, nowMs = t0)
                q.nextReady(t0)?.entryId shouldBe "e1"

                q.recordRetryableFailure("e1", nowMs = t0)
                q.nextReady(t0 + 1_000L) shouldBe null
                q.millisUntilNextReady(t0 + 1_000L) shouldBe 4_000L
                q.nextReady(t0 + 5_000L)?.entryId shouldBe "e1"

                q.recordRetryableFailure("e1", nowMs = t0 + 5_000L)
                q.nextReady(t0 + 10_000L) shouldBe null
                // 网络恢复事件重置冷却后应立即就绪
                q.resetBackoff()
                q.nextReady(t0 + 10_000L)?.entryId shouldBe "e1"
            }

            Then("达到最大自动重试次数后移出自动队列，避免死循环") {
                val q = VoiceAutoRetryQueue()
                var now = 1_000L
                q.enqueue("e1", shouldFileAsMemo = false, nowMs = now)
                repeat(VoiceAutoRetryQueue.MAX_AUTO_ATTEMPTS) {
                    q.recordRetryableFailure("e1", nowMs = now)
                    now += 100_000L
                }
                q.isEmpty() shouldBe true
            }

            Then("超过 24 小时的条目会被自动清理，并支持 JSON 持久化往返") {
                val q = VoiceAutoRetryQueue()
                q.enqueue("old", shouldFileAsMemo = false, nowMs = 1_000L)
                q.enqueue("fresh", shouldFileAsMemo = true, nowMs = 1_000L + VoiceAutoRetryQueue.EXPIRY_MS)
                val json = q.toJson()

                val restored = VoiceAutoRetryQueue()
                restored.loadJson(json, nowMs = 2_000L + VoiceAutoRetryQueue.EXPIRY_MS)
                restored.snapshot().map { it.entryId } shouldBe listOf("fresh")
                restored.snapshot().first().shouldFileAsMemo shouldBe true
            }
        }
    })
