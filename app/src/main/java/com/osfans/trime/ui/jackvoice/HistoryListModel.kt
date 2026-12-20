/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import com.osfans.trime.ime.voice.VoiceFailure
import com.osfans.trime.ime.voice.VoiceHistory
import java.util.Calendar
import java.util.Locale

/**
 * 历史记录页的扁平列表模型与纯文案/格式化工具。
 *
 * 刻意不碰 Android View，便于 JVM 单元测试直接校验日期分组、待补救统计、
 * 异步体积文案以及「每条带录音都可重新转写」等核心规则。
 */
internal sealed class HistoryRow(
    val stableKey: String,
) {
    data object Title : HistoryRow("title")

    data class PendingNotice(
        val pendingCount: Int,
        val autoRetryCount: Int,
    ) : HistoryRow("pending_notice")

    data object Empty : HistoryRow("empty")

    data class DayHeader(
        val dayKey: String,
        val label: String,
    ) : HistoryRow("day:$dayKey")

    data class EntryItem(
        val entry: VoiceHistory.Entry,
        val autoRetryQueued: Boolean,
    ) : HistoryRow("entry:${entry.id}")

    data class Footer(
        val totalCount: Int,
        val recordedCount: Int,
        /** null 表示后台仍在异步统计磁盘占用，算完后仅局部刷新 Footer。 */
        val totalAudioBytes: Long?,
    ) : HistoryRow("footer")
}

internal object HistoryListModel {
    /**
     * 把历史条目组装为 RecyclerView 扁平数据列表。
     *
     * 一次线性遍历完成按天分组和计数，500 条以内耗时在亚毫秒级。
     */
    fun buildRows(
        entries: List<VoiceHistory.Entry>,
        autoRetryIds: Set<String> = emptySet(),
        totalAudioBytes: Long? = null,
    ): List<HistoryRow> {
        val rows = ArrayList<HistoryRow>(entries.size + 16)
        rows.add(HistoryRow.Title)

        var pending = 0
        var recorded = 0
        var queuedAutoRetry = 0
        for (e in entries) {
            if (e.canRetry) {
                pending++
                if (e.id in autoRetryIds) queuedAutoRetry++
            }
            if (e.hasAudio) recorded++
        }

        if (pending > 0) {
            rows.add(HistoryRow.PendingNotice(pendingCount = pending, autoRetryCount = queuedAutoRetry))
        }

        if (entries.isEmpty()) {
            rows.add(HistoryRow.Empty)
            return rows
        }

        val cal = Calendar.getInstance()
        var lastDayKey = ""
        for (e in entries) {
            cal.timeInMillis = e.atMillis
            val year = cal.get(Calendar.YEAR)
            val month = cal.get(Calendar.MONTH) + 1
            val day = cal.get(Calendar.DAY_OF_MONTH)
            val key = "$year-$month-$day"
            if (key != lastDayKey) {
                lastDayKey = key
                rows.add(HistoryRow.DayHeader(dayKey = key, label = "$year 年 $month 月 $day 日"))
            }
            rows.add(
                HistoryRow.EntryItem(
                    entry = e,
                    autoRetryQueued = !e.hasText && e.id in autoRetryIds,
                ),
            )
        }

        rows.add(
            HistoryRow.Footer(
                totalCount = entries.size,
                recordedCount = recorded,
                totalAudioBytes = totalAudioBytes,
            ),
        )
        return rows
    }

    fun pendingNoticeSubtitle(autoRetryCount: Int): String =
        if (autoRetryCount > 0) {
            "声音都在这台手机里，其中 $autoRetryCount 段联网后会自动补转，也可随时点「重新转写」。"
        } else {
            "声音都在这台手机里，点「重新转写」就能再识别一次。"
        }

    fun footerText(footer: HistoryRow.Footer): String {
        val sizePart =
            footer.totalAudioBytes?.let { "，占用 ${formatMb(it)}" } ?: ""
        return "全部记录都存在本机，共 ${footer.totalCount} 条，其中 ${footer.recordedCount} 条带录音$sizePart。"
    }

    fun entryStatusLine(
        entry: VoiceHistory.Entry,
        autoRetryQueued: Boolean,
    ): String =
        when (entry.status) {
            VoiceHistory.Status.Transcribing -> "正在识别…"
            VoiceHistory.Status.Empty -> "这段里没听到人声"
            VoiceHistory.Status.NoNetwork -> if (autoRetryQueued) "当时网络没连上（等待联网自动转写）" else "当时网络没连上"
            VoiceHistory.Status.Recording -> "上次听写被中断了"
            else -> VoiceFailure.describeForHistory(entry.error)
        }

    fun entrySubHint(
        entry: VoiceHistory.Entry,
        autoRetryQueued: Boolean,
    ): String? =
        when {
            entry.hasText -> null
            autoRetryQueued -> "录音已安全保存在本机，网络恢复后会自动补转"
            entry.canRetry -> "声音还在，可以再识别一次"
            else -> null
        }

    fun formatDuration(ms: Long): String {
        if (ms <= 0L) return ""
        val total = (ms / 1000L).coerceAtLeast(1L).toInt()
        return if (total >= 60) {
            "${total / 60}:${String.format(Locale.CHINA, "%02d", total % 60)}"
        } else {
            "${total}s"
        }
    }

    fun formatPlaybackTime(
        durationMs: Long,
        progress: Float,
    ): String {
        val sec = ((durationMs.coerceAtLeast(0L) * progress.coerceIn(0f, 1f)) / 1000f).toInt()
        return String.format(Locale.CHINA, "%d:%02d", sec / 60, sec % 60)
    }

    fun formatClockTime(atMillis: Long): String {
        val cal = Calendar.getInstance().apply { timeInMillis = atMillis }
        return String.format(Locale.CHINA, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
    }

    fun formatMb(bytes: Long): String =
        when {
            bytes >= 1024L * 1024 * 1024 -> String.format(Locale.CHINA, "%.1f GB", bytes / 1024.0 / 1024 / 1024)
            bytes >= 1024L * 1024 -> String.format(Locale.CHINA, "%.1f MB", bytes / 1024.0 / 1024)
            else -> String.format(Locale.CHINA, "%.0f KB", bytes / 1024.0)
        }
}
