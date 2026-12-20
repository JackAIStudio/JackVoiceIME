/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import com.osfans.trime.ime.voice.VoiceHistory
import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.util.Calendar

class HistoryListModelTest :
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
            text: String = "测试正文",
            atMillis: Long,
            durationMs: Long = 5_000L,
            hasAudio: Boolean = true,
            status: VoiceHistory.Status = VoiceHistory.Status.Completed,
        ) = VoiceHistory.Entry(
            id = id,
            text = text,
            atMillis = atMillis,
            durationMs = durationMs,
            fileName = if (hasAudio) "$id.wav" else null,
            status = status,
        )

        Given("空历史记录") {
            Then("只生成标题和空态卡片，不产生 Footer") {
                val rows = HistoryListModel.buildRows(emptyList())
                rows shouldBe listOf(HistoryRow.Title, HistoryRow.Empty)
            }
        }

        Given("多天、多状态历史记录") {
            val entries =
                listOf(
                    entry("e1", text = "", atMillis = cal(2026, 12, 20, 18, 30), status = VoiceHistory.Status.NoNetwork),
                    entry("e2", text = "高铁上说的第二句", atMillis = cal(2026, 12, 20, 14, 15), status = VoiceHistory.Status.Completed),
                    entry("e3", text = "", atMillis = cal(2026, 12, 19, 9, 5), status = VoiceHistory.Status.Empty),
                    entry("e4", text = "", atMillis = cal(2026, 12, 19, 8, 0), status = VoiceHistory.Status.Failed, hasAudio = false),
                )

            Then("按天分组、只统计可补救待转数、并标记自动补传队列中的条目") {
                val rows =
                    HistoryListModel.buildRows(
                        entries = entries,
                        autoRetryIds = setOf("e1"),
                        totalAudioBytes = null,
                    )

                rows[0] shouldBe HistoryRow.Title
                rows[1] shouldBe HistoryRow.PendingNotice(pendingCount = 1, autoRetryCount = 1)
                rows[2] shouldBe HistoryRow.DayHeader("2026-12-20", "2026 年 12 月 20 日")
                (rows[3] as HistoryRow.EntryItem).autoRetryQueued shouldBe true
                (rows[4] as HistoryRow.EntryItem).entry.canRetranscribe shouldBe true
                rows[5] shouldBe HistoryRow.DayHeader("2026-12-19", "2026 年 12 月 19 日")
                (rows[6] as HistoryRow.EntryItem).entry.canRetranscribe shouldBe true
                (rows[7] as HistoryRow.EntryItem).entry.canRetranscribe shouldBe false
                rows[8] shouldBe HistoryRow.Footer(totalCount = 4, recordedCount = 3, totalAudioBytes = null)
            }

            Then("异步体积到达前后 Footer 文案准确切换") {
                val withoutBytes = HistoryListModel.footerText(HistoryRow.Footer(10, 8, null))
                withoutBytes shouldBe "全部记录都存在本机，共 10 条，其中 8 条带录音。"

                val withBytes = HistoryListModel.footerText(HistoryRow.Footer(10, 8, 5L * 1024 * 1024))
                withBytes shouldContain "5.0 MB"
            }

            Then("待补救副标题准确提示自动补传条数") {
                HistoryListModel.pendingNoticeSubtitle(2) shouldContain "其中 2 段联网后会自动补转"
                HistoryListModel.pendingNoticeSubtitle(0) shouldBe "声音都在这台手机里，点「重新转写」就能再识别一次。"
            }
        }

        Given("满额 500 条历史记录") {
            Then("扁平模型构建稳定且所有条目可精准定位") {
                val base = cal(2026, 12, 20, 20, 0)
                val entries =
                    (0 until 500).map { i ->
                        entry("id-$i", text = "第 $i 条记录", atMillis = base - i * 3_600_000L)
                    }
                val rows = HistoryListModel.buildRows(entries, totalAudioBytes = 20L * 1024 * 1024)
                val entryItems = rows.filterIsInstance<HistoryRow.EntryItem>()
                entryItems.size shouldBe 500
                rows.first() shouldBe HistoryRow.Title
                rows.last() shouldBe HistoryRow.Footer(500, 500, 20L * 1024 * 1024)
            }
        }
    })
