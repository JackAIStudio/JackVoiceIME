/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ui.jackvoice

import android.content.Context
import android.content.res.ColorStateList
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.osfans.trime.R
import com.osfans.trime.ime.voice.VoiceCenterStatus
import com.osfans.trime.ime.voice.VoiceHistory

/**
 * 基于 [RecyclerView] 的历史记录页。
 *
 * 彻底解决「点击历史记录打开慢、播放卡顿、操作后丢滚动位置」的四个病根：
 * 1. **按屏复用 ViewHolder**：哪怕存满 500 条记录，首屏也只建可见的那 5–8 张卡片，毫秒级打开；
 * 2. **DiffUtil 原地局部刷新**：删除、重转、自动补传完成都不重建整页，完全保住滚动位置；
 * 3. **O(1) 播放与重转进度局部更新**：每 120ms 播音回调只刷新最多 2 张卡片，不再扫全量列表或查表；
 * 4. **每条带录音的记录都支持「重新转写」**：不仅是失败条目，已有文字的记录和曾判空的记录同样可随时重转。
 */
internal class HistoryPageView(
    context: Context,
) : FrameLayout(context) {
    var onPlayToggle: ((VoiceHistory.Entry) -> Unit)? = null
    var onRetranscribe: ((VoiceHistory.Entry) -> Unit)? = null
    var onCancelRetranscribe: (() -> Unit)? = null
    var onCopy: ((String) -> Unit)? = null
    var onDelete: ((VoiceHistory.Entry) -> Unit)? = null

    private val adapter = HistoryAdapter()
    private val recyclerView =
        RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@HistoryPageView.adapter
            clipToPadding = false
            setPadding(0, 0, 0, Jv.dp(context, 28))
            setHasFixedSize(false)
            // 关闭默认 change 淡入淡出动画，避免播放/重转进度每 120ms 更新时卡片闪烁。
            (itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        }

    init {
        setBackgroundColor(Jv.BG)
        addView(
            recyclerView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )
    }

    /** 提交最新历史列表数据；使用 DiffUtil 原地增量更新，保留滚动位置。 */
    fun submit(
        entries: List<VoiceHistory.Entry>,
        autoRetryIds: Set<String>,
        totalAudioBytes: Long?,
        playingEntryId: String?,
        playingProgress: Float,
        retryingEntryId: String?,
        retryingProgress: Float,
    ) {
        val rows = HistoryListModel.buildRows(entries, autoRetryIds, totalAudioBytes)
        adapter.submitRows(
            newRows = rows,
            playingId = playingEntryId,
            playingProgress = playingProgress,
            retryingId = retryingEntryId,
            retryingProgress = retryingProgress,
        )
    }

    /** 仅异步更新底部录音总占用体积，不动其余卡片。 */
    fun updateTotalAudioBytes(bytes: Long) {
        adapter.updateFooterBytes(bytes)
    }

    /** O(1) 定向刷新播放进度（最多触达旧/新两条卡片）。 */
    fun updatePlayback(
        playingEntryId: String?,
        progress: Float,
    ) {
        adapter.updatePlayback(playingEntryId, progress)
    }

    /** O(1) 定向刷新重新转写状态与进度（最多触达旧/新两条卡片）。 */
    fun updateRetrying(
        retryingEntryId: String?,
        progress: Float,
    ) {
        adapter.updateRetrying(retryingEntryId, progress)
    }

    private inner class HistoryAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var rows: List<HistoryRow> = emptyList()
        private val positionByEntryId = HashMap<String, Int>()

        private var playingEntryId: String? = null
        private var playingProgress: Float = 0f

        private var retryingEntryId: String? = null
        private var retryingProgress: Float = 0f

        fun submitRows(
            newRows: List<HistoryRow>,
            playingId: String?,
            playingProgress: Float,
            retryingId: String?,
            retryingProgress: Float,
        ) {
            val oldRows = rows
            val oldPlaying = playingEntryId
            val oldRetrying = retryingEntryId
            this.playingEntryId = playingId
            this.playingProgress = playingProgress
            this.retryingEntryId = retryingId
            this.retryingProgress = retryingProgress

            val diff =
                DiffUtil.calculateDiff(
                    object : DiffUtil.Callback() {
                        override fun getOldListSize(): Int = oldRows.size

                        override fun getNewListSize(): Int = newRows.size

                        override fun areItemsTheSame(
                            oldItemPosition: Int,
                            newItemPosition: Int,
                        ): Boolean = oldRows[oldItemPosition].stableKey == newRows[newItemPosition].stableKey

                        override fun areContentsTheSame(
                            oldItemPosition: Int,
                            newItemPosition: Int,
                        ): Boolean = oldRows[oldItemPosition] == newRows[newItemPosition]
                    },
                    false,
                )
            rows = newRows
            rebuildEntryIndex()
            diff.dispatchUpdatesTo(this)

            // 如果播放态或重转态与提交前不同，定向补刷对应条目。
            if (oldPlaying != playingId) {
                oldPlaying?.let { id -> positionByEntryId[id]?.let { notifyItemChanged(it, PAYLOAD_PLAYBACK) } }
                playingId?.let { id -> positionByEntryId[id]?.let { notifyItemChanged(it, PAYLOAD_PLAYBACK) } }
            }
            if (oldRetrying != retryingId) {
                oldRetrying?.let { id -> positionByEntryId[id]?.let { notifyItemChanged(it, PAYLOAD_RETRY_STATE) } }
                retryingId?.let { id -> positionByEntryId[id]?.let { notifyItemChanged(it, PAYLOAD_RETRY_STATE) } }
            }
        }

        fun updateFooterBytes(bytes: Long) {
            val idx = rows.indexOfLast { it is HistoryRow.Footer }
            if (idx < 0) return
            val current = rows[idx] as HistoryRow.Footer
            if (current.totalAudioBytes == bytes) return
            val updated = rows.toMutableList()
            updated[idx] = current.copy(totalAudioBytes = bytes)
            rows = updated
            notifyItemChanged(idx)
        }

        fun updatePlayback(
            newPlayingId: String?,
            newProgress: Float,
        ) {
            val prevId = playingEntryId
            playingEntryId = newPlayingId
            playingProgress = newProgress.coerceIn(0f, 1f)
            if (prevId != null && prevId != newPlayingId) {
                positionByEntryId[prevId]?.let { notifyItemChanged(it, PAYLOAD_PLAYBACK) }
            }
            if (newPlayingId != null) {
                positionByEntryId[newPlayingId]?.let { notifyItemChanged(it, PAYLOAD_PLAYBACK) }
            }
        }

        fun updateRetrying(
            newRetryingId: String?,
            newProgress: Float,
        ) {
            val prevId = retryingEntryId
            retryingEntryId = newRetryingId
            retryingProgress = newProgress.coerceIn(0f, 1f)
            if (prevId != null && prevId != newRetryingId) {
                positionByEntryId[prevId]?.let { notifyItemChanged(it, PAYLOAD_RETRY_STATE) }
            }
            if (newRetryingId != null) {
                positionByEntryId[newRetryingId]?.let { notifyItemChanged(it, PAYLOAD_RETRY_STATE) }
            }
        }

        private fun rebuildEntryIndex() {
            positionByEntryId.clear()
            rows.forEachIndexed { index, row ->
                if (row is HistoryRow.EntryItem) {
                    positionByEntryId[row.entry.id] = index
                }
            }
        }

        override fun getItemCount(): Int = rows.size

        override fun getItemViewType(position: Int): Int =
            when (rows[position]) {
                is HistoryRow.Title -> TYPE_TITLE
                is HistoryRow.PendingNotice -> TYPE_PENDING_NOTICE
                is HistoryRow.Empty -> TYPE_EMPTY
                is HistoryRow.DayHeader -> TYPE_DAY_HEADER
                is HistoryRow.EntryItem -> TYPE_ENTRY
                is HistoryRow.Footer -> TYPE_FOOTER
            }

        override fun onCreateViewHolder(
            parent: ViewGroup,
            viewType: Int,
        ): RecyclerView.ViewHolder {
            val ctx = parent.context
            return when (viewType) {
                TYPE_TITLE -> SimpleViewHolder(Jv.pageTitle(ctx, "历史记录").matchWidth())
                TYPE_PENDING_NOTICE -> PendingNoticeViewHolder(ctx)
                TYPE_EMPTY -> EmptyViewHolder(ctx)
                TYPE_DAY_HEADER -> DayHeaderViewHolder(ctx)
                TYPE_ENTRY -> EntryViewHolder(ctx)
                TYPE_FOOTER -> FooterViewHolder(ctx)
                else -> error("Unknown viewType: $viewType")
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
        ) {
            when (val row = rows[position]) {
                is HistoryRow.Title -> Unit
                is HistoryRow.PendingNotice -> (holder as PendingNoticeViewHolder).bind(row)
                is HistoryRow.Empty -> Unit
                is HistoryRow.DayHeader -> (holder as DayHeaderViewHolder).bind(row)
                is HistoryRow.EntryItem ->
                    (holder as EntryViewHolder).bindFull(
                        item = row,
                        isPlaying = row.entry.id == playingEntryId,
                        playProgress = playingProgress,
                        isRetrying = row.entry.id == retryingEntryId,
                        retryProgress = retryingProgress,
                    )

                is HistoryRow.Footer -> (holder as FooterViewHolder).bind(row)
            }
        }

        override fun onBindViewHolder(
            holder: RecyclerView.ViewHolder,
            position: Int,
            payloads: MutableList<Any>,
        ) {
            if (payloads.isEmpty()) {
                onBindViewHolder(holder, position)
                return
            }
            val row = rows[position]
            if (row is HistoryRow.EntryItem && holder is EntryViewHolder) {
                if (PAYLOAD_PLAYBACK in payloads) {
                    holder.bindPlayback(
                        entry = row.entry,
                        isPlaying = row.entry.id == playingEntryId,
                        progress = playingProgress,
                    )
                }
                if (PAYLOAD_RETRY_STATE in payloads) {
                    holder.bindActions(
                        entry = row.entry,
                        isRetrying = row.entry.id == retryingEntryId,
                        retryProgress = retryingProgress,
                    )
                }
                return
            }
            onBindViewHolder(holder, position)
        }
    }

    private class SimpleViewHolder(
        view: View,
    ) : RecyclerView.ViewHolder(view)

    private class PendingNoticeViewHolder(
        ctx: Context,
    ) : RecyclerView.ViewHolder(
            Jv.card(ctx, Jv.CARD, 16).apply {
                layoutParams = recyclerCardLayoutParams(ctx, topDp = 8)
            },
        ) {
        private val titleView =
            Jv.text(ctx, "", 16f, Jv.TEXT, bold = true).apply {
                setPadding(Jv.dp(ctx, 18), Jv.dp(ctx, 16), Jv.dp(ctx, 18), 0)
            }
        private val subtitleView =
            Jv.text(ctx, "", 13f, Jv.TEXT2).apply {
                setPadding(Jv.dp(ctx, 18), Jv.dp(ctx, 6), Jv.dp(ctx, 18), Jv.dp(ctx, 16))
            }

        init {
            val card = itemView as LinearLayout
            card.addView(titleView)
            card.addView(subtitleView)
        }

        fun bind(row: HistoryRow.PendingNotice) {
            titleView.text = "${row.pendingCount} 段录音还没转成文字"
            subtitleView.text = HistoryListModel.pendingNoticeSubtitle(row.autoRetryCount)
        }
    }

    private class EmptyViewHolder(
        ctx: Context,
    ) : RecyclerView.ViewHolder(
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                addView(Jv.sectionLabel(ctx, "还没有记录"))
                val empty = Jv.card(ctx)
                empty.addView(
                    Jv.text(ctx, "说一句试试——文字上屏后就会出现在这里，原始录音也一起留着。", 14f, Jv.TEXT2).apply {
                        setPadding(Jv.dp(ctx, 18), Jv.dp(ctx, 18), Jv.dp(ctx, 18), Jv.dp(ctx, 18))
                    },
                )
                addView(empty)
            },
        )

    private class DayHeaderViewHolder(
        ctx: Context,
    ) : RecyclerView.ViewHolder(Jv.sectionLabel(ctx, "").matchWidth()) {
        fun bind(row: HistoryRow.DayHeader) {
            (itemView as TextView).text = row.label
        }
    }

    private class FooterViewHolder(
        ctx: Context,
    ) : RecyclerView.ViewHolder(
            Jv.text(ctx, "", 12f, Jv.TEXT2).apply {
                setPadding(Jv.dp(ctx, 20), Jv.dp(ctx, 14), Jv.dp(ctx, 20), 0)
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            },
        ) {
        fun bind(row: HistoryRow.Footer) {
            (itemView as TextView).text = HistoryListModel.footerText(row)
        }
    }

    /**
     * 单条历史记录卡片 ViewHolder。
     *
     * 所有子控件在构造时一次性创建并缓存引用，滚动复用和局部刷新期间零 `new View`。
     */
    private inner class EntryViewHolder(
        ctx: Context,
    ) : RecyclerView.ViewHolder(
            Jv.card(ctx, Jv.CARD, 16).apply {
                layoutParams = recyclerCardLayoutParams(ctx, topDp = 8)
            },
        ) {
        private var boundEntry: VoiceHistory.Entry? = null

        private val timeView = Jv.text(ctx, "", 13f, Jv.TEXT2)
        private val durationView =
            Jv.text(ctx, "", 13f, Jv.TEXT2).apply {
                setPadding(0, 0, Jv.dp(ctx, 10), 0)
            }
        private val playIcon =
            ImageView(ctx).apply {
                setImageResource(R.drawable.ic_baseline_play_arrow_24)
                setColorFilter(Jv.TEXT2)
                scaleType = ImageView.ScaleType.FIT_CENTER
                val p = Jv.dp(ctx, 8)
                setPadding(p, p, p, p)
                contentDescription = "试听这段录音"
            }
        private val playProgressBar =
            ProgressBar(ctx, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000
                progress = 0
                visibility = View.GONE
                progressTintList = ColorStateList.valueOf(Jv.ACCENT)
            }
        private val playBox =
            FrameLayout(ctx).apply {
                background = Jv.round(Jv.CARD_STRONG, Jv.dp(ctx, 17))
                val size = Jv.dp(ctx, 34)
                addView(playIcon, FrameLayout.LayoutParams(size, size))
                addView(
                    playProgressBar,
                    FrameLayout.LayoutParams(size, Jv.dp(ctx, 3), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                        bottomMargin = Jv.dp(ctx, 4)
                    },
                )
                setOnClickListener { boundEntry?.let { e -> onPlayToggle?.invoke(e) } }
            }

        private val bodyView =
            Jv.text(ctx, "", 16f, Jv.TEXT).apply {
                val pad16 = Jv.dp(ctx, 16)
                setPadding(pad16, Jv.dp(ctx, 8), pad16, 0)
                setLineSpacing(Jv.dp(ctx, 5).toFloat(), 1f)
            }
        private val subHintView =
            Jv.text(ctx, "", 13f, Jv.ACCENT).apply {
                val pad16 = Jv.dp(ctx, 16)
                setPadding(pad16, Jv.dp(ctx, 6), pad16, 0)
                visibility = View.GONE
            }

        private val retryingTextView =
            Jv.text(ctx, "", 14f, Jv.ACCENT).apply {
                setPadding(Jv.dp(ctx, 10), Jv.dp(ctx, 8), Jv.dp(ctx, 4), Jv.dp(ctx, 8))
                visibility = View.GONE
            }
        private val cancelRetryButton =
            actionButton(ctx, "取消", Jv.TEXT2) {
                onCancelRetranscribe?.invoke()
            }.apply { visibility = View.GONE }

        private val copyButton =
            actionButton(ctx, "复制", Jv.TEXT2) {
                boundEntry?.text?.takeIf { it.isNotBlank() }?.let { onCopy?.invoke(it) }
            }
        private val retranscribeButton =
            actionButton(ctx, "重新转写", Jv.ACCENT) {
                boundEntry?.let { e -> onRetranscribe?.invoke(e) }
            }
        private val deleteButton =
            actionButton(ctx, "删除", Jv.TEXT2) {
                boundEntry?.let { e -> onDelete?.invoke(e) }
            }

        init {
            val card = itemView as LinearLayout
            val pad16 = Jv.dp(ctx, 16)

            val header =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(pad16, Jv.dp(ctx, 14), pad16, 0)
                }
            header.addView(timeView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            header.addView(durationView)
            header.addView(playBox, LinearLayout.LayoutParams(Jv.dp(ctx, 34), Jv.dp(ctx, 34)))
            card.addView(header)

            card.addView(bodyView)
            card.addView(subHintView)

            val actions =
                LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(pad16, Jv.dp(ctx, 8), pad16, Jv.dp(ctx, 12))
                }
            actions.addView(retryingTextView)
            actions.addView(cancelRetryButton)
            actions.addView(copyButton)
            actions.addView(retranscribeButton)
            actions.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
            actions.addView(deleteButton)
            card.addView(actions)
        }

        fun bindFull(
            item: HistoryRow.EntryItem,
            isPlaying: Boolean,
            playProgress: Float,
            isRetrying: Boolean,
            retryProgress: Float,
        ) {
            val e = item.entry
            boundEntry = e

            timeView.text = HistoryListModel.formatClockTime(e.atMillis)
            bindPlayback(e, isPlaying, playProgress)

            if (e.hasText) {
                bodyView.text = e.text
                bodyView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                subHintView.visibility = View.GONE
            } else {
                bodyView.text = HistoryListModel.entryStatusLine(e, item.autoRetryQueued)
                bodyView.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                val hint = HistoryListModel.entrySubHint(e, item.autoRetryQueued)
                if (hint != null) {
                    subHintView.text = hint
                    subHintView.visibility = View.VISIBLE
                } else {
                    subHintView.visibility = View.GONE
                }
            }

            bindActions(e, isRetrying, retryProgress)
        }

        fun bindPlayback(
            entry: VoiceHistory.Entry,
            isPlaying: Boolean,
            progress: Float,
        ) {
            if (entry.hasAudio) {
                playBox.visibility = View.VISIBLE
                durationView.setPadding(0, 0, Jv.dp(itemView.context, 10), 0)
                playIcon.setImageResource(
                    if (isPlaying) R.drawable.ic_baseline_pause_24 else R.drawable.ic_baseline_play_arrow_24,
                )
                playIcon.setColorFilter(if (isPlaying) Jv.ACCENT else Jv.TEXT2)
                playProgressBar.progress = (progress * 1000f).toInt()
                playProgressBar.visibility = if (isPlaying) View.VISIBLE else View.GONE
                durationView.text =
                    if (isPlaying) {
                        HistoryListModel.formatPlaybackTime(entry.durationMs, progress)
                    } else {
                        HistoryListModel.formatDuration(entry.durationMs)
                    }
                durationView.visibility = if (durationView.text.isNotEmpty()) View.VISIBLE else View.GONE
            } else {
                playBox.visibility = View.GONE
                playProgressBar.visibility = View.GONE
                durationView.setPadding(0, 0, 0, 0)
                val dur = HistoryListModel.formatDuration(entry.durationMs)
                durationView.text = dur
                durationView.visibility = if (dur.isNotEmpty()) View.VISIBLE else View.GONE
            }
        }

        fun bindActions(
            entry: VoiceHistory.Entry,
            isRetrying: Boolean,
            retryProgress: Float,
        ) {
            if (isRetrying) {
                retryingTextView.text = VoiceCenterStatus.retryingLabel(retryProgress)
                retryingTextView.visibility = View.VISIBLE
                cancelRetryButton.visibility = View.VISIBLE
                retranscribeButton.visibility = View.GONE
                // 已有文字的条目在重转期间仍允许复制原文，不剥夺操作。
                copyButton.visibility = if (entry.hasText) View.VISIBLE else View.GONE
                return
            }
            retryingTextView.visibility = View.GONE
            cancelRetryButton.visibility = View.GONE
            copyButton.visibility = if (entry.hasText) View.VISIBLE else View.GONE
            if (entry.canRetranscribe) {
                retranscribeButton.visibility = View.VISIBLE
                // 失败待补救条目用强调色突出主操作；已有文字或曾判空条目用柔和次级色，不喧宾夺主。
                retranscribeButton.setTextColor(if (entry.canRetry) Jv.ACCENT else Jv.TEXT2)
            } else {
                retranscribeButton.visibility = View.GONE
            }
        }

        private fun actionButton(
            ctx: Context,
            label: String,
            color: Int,
            onClick: () -> Unit,
        ): TextView =
            Jv.text(ctx, label, 14f, color).apply {
                setPadding(Jv.dp(ctx, 10), Jv.dp(ctx, 6), Jv.dp(ctx, 10), Jv.dp(ctx, 6))
                isClickable = true
                setOnClickListener { onClick() }
            }
    }

    companion object {
        private const val TYPE_TITLE = 0
        private const val TYPE_PENDING_NOTICE = 1
        private const val TYPE_EMPTY = 2
        private const val TYPE_DAY_HEADER = 3
        private const val TYPE_ENTRY = 4
        private const val TYPE_FOOTER = 5

        private const val PAYLOAD_PLAYBACK = "playback"
        private const val PAYLOAD_RETRY_STATE = "retry_state"

        private fun View.matchWidth(): View =
            apply {
                layoutParams =
                    RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
            }

        private fun recyclerCardLayoutParams(
            ctx: Context,
            topDp: Int,
        ): RecyclerView.LayoutParams =
            RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = Jv.dp(ctx, 16)
                marginEnd = Jv.dp(ctx, 16)
                topMargin = Jv.dp(ctx, topDp)
            }
    }
}
