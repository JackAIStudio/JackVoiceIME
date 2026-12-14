/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import com.osfans.trime.ime.voice.MicStatus
import com.osfans.trime.ime.voice.VoiceHistory
import com.osfans.trime.ime.voice.VoiceOrigin
import com.osfans.trime.ime.voice.VoiceState
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.util.Calendar

class LiveDictationSupportTest :
    BehaviorSpec({
        fun cal(
            year: Int,
            month: Int,
            day: Int,
            hour: Int,
            minute: Int,
        ): Long =
            Calendar.getInstance().apply {
                set(year, month - 1, day, hour, minute, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis

        fun entry(
            id: String,
            text: String,
            atMillis: Long,
            status: VoiceHistory.Status = VoiceHistory.Status.Completed,
        ) = VoiceHistory.Entry(
            id = id,
            text = text,
            atMillis = atMillis,
            durationMs = 5_000L,
            status = status,
        )

        Given("录音走秒格式化") {
            Then("零和负数都显示 0:00") {
                LiveDictationFormat.formatClock(-500L) shouldBe "0:00"
                LiveDictationFormat.formatClock(0L) shouldBe "0:00"
            }

            Then("一小时内显示 分:秒") {
                LiveDictationFormat.formatClock(8_400L) shouldBe "0:08"
                LiveDictationFormat.formatClock(65_000L) shouldBe "1:05"
                LiveDictationFormat.formatClock(754_000L) shouldBe "12:34"
            }

            Then("满一小时带小时位") {
                LiveDictationFormat.formatClock(3_723_000L) shouldBe "1:02:03"
            }
        }

        Given("气泡简短时长格式化") {
            Then("无时长为空，不足一分钟用秒，满一分钟用分秒") {
                LiveDictationFormat.formatDurationBrief(0L) shouldBe ""
                LiveDictationFormat.formatDurationBrief(300L) shouldBe "1s"
                LiveDictationFormat.formatDurationBrief(12_000L) shouldBe "12s"
                LiveDictationFormat.formatDurationBrief(65_000L) shouldBe "1:05"
            }
        }

        Given("实时文字流历史筛选") {
            val now = cal(2026, 12, 13, 14, 0)
            val entries =
                listOf(
                    entry("failed", "", cal(2026, 12, 13, 13, 55), VoiceHistory.Status.Failed),
                    entry("empty", "   ", cal(2026, 12, 13, 13, 54), VoiceHistory.Status.Completed),
                    entry("t2", "今天第二句", cal(2026, 12, 13, 13, 50)),
                    entry("t1", "今天第一句", cal(2026, 12, 13, 13, 40)),
                    entry("y2", "昨天第二句", cal(2026, 12, 12, 21, 0)),
                    entry("y1", "昨天第一句", cal(2026, 12, 12, 18, 0)),
                )

            Then("过滤失败和空白，按旧到新排列，并按 minCount 向前补齐") {
                val selected = LiveDictationFormat.selectRecentStream(entries, nowMillis = now, minCount = 3, maxCount = 10)
                selected.map { it.id } shouldBe listOf("y2", "t1", "t2")
            }

            Then("今天超过 minCount 时展示今天全部但不超 maxCount") {
                val manyToday =
                    (1..12).map { i ->
                        entry("id-$i", "句子 $i", cal(2026, 12, 13, 9, i))
                    }
                val selected = LiveDictationFormat.selectRecentStream(manyToday, nowMillis = now, minCount = 4, maxCount = 10)
                selected.size shouldBe 10
                selected.first().id shouldBe "id-3"
                selected.last().id shouldBe "id-12"
            }
        }

        Given("时间分隔判断与格式") {
            val now = cal(2026, 12, 13, 14, 0)

            Then("首条与间隔满 5 分钟显示分隔") {
                LiveDictationFormat.shouldShowTimeDivider(null, now) shouldBe true
                LiveDictationFormat.shouldShowTimeDivider(now - 4 * 60 * 1000L, now) shouldBe false
                LiveDictationFormat.shouldShowTimeDivider(now - 5 * 60 * 1000L, now) shouldBe true
            }

            Then("今天 / 昨天 / 同年 / 跨年文案准确") {
                LiveDictationFormat.formatTimeDivider(cal(2026, 12, 13, 13, 41), now) shouldBe "13:41"
                LiveDictationFormat.formatTimeDivider(cal(2026, 12, 12, 21, 15), now) shouldBe "昨天 21:15"
                LiveDictationFormat.formatTimeDivider(cal(2026, 12, 10, 9, 5), now) shouldBe "12月10日 09:05"
                LiveDictationFormat.formatTimeDivider(cal(2025, 11, 8, 8, 30), now) shouldBe "2025年11月8日 08:30"
            }
        }

        Given("实时状态文案决策") {
            Then("录音中且从通知栏发起时提示完成后进待办") {
                val s =
                    LiveDictationFormat.resolveStatus(
                        state = VoiceState.Recording,
                        origin = VoiceOrigin.Notification,
                        micBlocked = null,
                        asrDegraded = false,
                        asrNotice = "",
                        partialChars = 0,
                    )
                s.title shouldBe "正在聆听"
                s.badge shouldBe "通知栏发起 · 说完进待办"
                s.bottomHint shouldContain "待办"
            }

            Then("麦克风被拦优先于离线降级") {
                val s =
                    LiveDictationFormat.resolveStatus(
                        state = VoiceState.Recording,
                        origin = VoiceOrigin.App,
                        micBlocked = MicStatus.Reason.MicMuted,
                        asrDegraded = true,
                        asrNotice = "网络没连上",
                        partialChars = 0,
                    )
                s.title shouldBe "暂时收不到声音"
                s.placeholder shouldBe MicStatus.Reason.MicMuted.message
            }

            Then("整理文字中展示已收字数与不丢字提示") {
                val s =
                    LiveDictationFormat.resolveStatus(
                        state = VoiceState.Thinking,
                        origin = VoiceOrigin.App,
                        micBlocked = null,
                        asrDegraded = false,
                        asrNotice = "",
                        partialChars = 18,
                    )
                s.title shouldContain "18 字"
                s.bottomHint shouldContain "18 字"
            }
        }
    })
