/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 待办自动同步：**本地永远先落盘，云端是后话**。
 *
 * 和词库同步最大的区别是「丢一条的代价」不一样：热词漏同步，下一次听写少认一个词；
 * 待办漏同步，用户在外面想起来的那件事就没了。所以这里的顺序是死的——
 * `VoiceMemos.add()` 先把 JSON 写进应用私有目录，[onLocalChange] 才异步去推。
 * 推失败只在设置页留一句状态，不影响已经记下的内容，下次联网自动补。
 *
 * ## 不做「删除同步」
 *
 * 手机只负责新建。删除和勾完成都在 Mac 上做，所以这里推的是**并集**：
 * 云端比本地多的条目（Mac 建的、别的设备建的）原样保留，本地新条目补进去。
 * 见 [VoiceMemosSyncClient.merge] 里那条「同 id 云端优先」。
 *
 * 这意味着在手机上删掉一条，下次同步会从云端回来。这是**故意的**：
 * 手机端删一条的意图多半是「这条不想看了」，而不是「这件事不存在了」；
 * 真要销掉它，回 Mac 删。界面上删除按钮的文案也照这个口径写。
 */
object VoiceMemosSyncManager {
    data class Report(
        val uploaded: Int,
        val downloaded: Int,
        val syncedAt: Long,
        val error: String? = null,
        val skipped: Boolean = false,
    )

    /** 一次同步最多重试几次（每次都重拉一遍再推，避免覆盖别人的写入）。 */
    private const val MAX_ATTEMPTS = 3

    /** 连续录音时的合并窗口：一次说完再推，别每句都打一次网络。 */
    private const val DEBOUNCE_MS = 1_500L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncMutex = Mutex()

    private var worker: Job? = null

    @Volatile
    private var pending = false

    /** 最近一次同步结果，设置页和待办页读它显示状态。 */
    @Volatile
    var lastReport: Report? = null
        private set

    /** 本地记了一条新的：稍等一下再推，把连着说的几句合成一次。 */
    fun onLocalChange(ctx: Context) {
        if (!configured(ctx)) return
        schedule(ctx.applicationContext, delayMs = DEBOUNCE_MS)
    }

    /** 主界面回到前台：拉一次，把 Mac 上新建的、勾过状态的带回来。 */
    fun onForeground(ctx: Context) {
        if (!configured(ctx)) return
        schedule(ctx.applicationContext, delayMs = 0)
    }

    /** 待办页打开：同上，但立即。 */
    fun onMemosShown(ctx: Context) {
        if (!configured(ctx)) return
        schedule(ctx.applicationContext, delayMs = 0)
    }

    /** 手动「立即同步」。 */
    suspend fun syncNow(ctx: Context): Report = withContext(Dispatchers.IO) {
        syncMutex.withLock { runSync(ctx.applicationContext) }
    }

    /** 够不够同步的条件：填了 TOS 密钥。桶和区域沿用词库那套。 */
    fun configured(ctx: Context): Boolean =
        VoicePrefs.tosAccessKey(ctx).isNotBlank() && VoicePrefs.tosSecretKey(ctx).isNotBlank()

    /** 一行状态，给待办页底部用。 */
    fun summary(ctx: Context): String {
        if (!configured(ctx)) return "未配置 TOS，待办只存在这台手机里"
        val report = lastReport
        val error = report?.error
        if (!error.isNullOrBlank()) return "上次同步失败：${error.take(40)}"
        val at = report?.syncedAt ?: 0L
        if (at <= 0L) return "已配置 TOS，等待首次同步"
        val seconds = (System.currentTimeMillis() - at) / 1000
        val whenText =
            when {
                seconds < 60 -> "刚刚"
                seconds < 3600 -> "${seconds / 60} 分钟前"
                seconds < 86_400 -> "${seconds / 3600} 小时前"
                else -> "${seconds / 86_400} 天前"
            }
        return "已同步 · $whenText"
    }

    private fun schedule(
        ctx: Context,
        delayMs: Long,
    ) {
        pending = true
        if (worker?.isActive == true) return
        worker =
            scope.launch {
                delay(delayMs)
                while (pending) {
                    pending = false
                    syncMutex.withLock {
                        runCatching { runSync(ctx) }
                            .onFailure { Timber.w(it, "待办同步失败") }
                    }
                }
            }
    }

    private fun configOrNull(ctx: Context): VoiceMemosSyncClient.Config? {
        val ak = VoicePrefs.tosAccessKey(ctx)
        val sk = VoicePrefs.tosSecretKey(ctx)
        if (ak.isBlank() || sk.isBlank()) return null
        return VoiceMemosSyncClient.Config(
            accessKeyId = ak,
            secretAccessKey = sk,
            bucket = VoicePrefs.tosBucket(ctx),
            region = VoicePrefs.tosRegion(ctx),
            endpoint = VoicePrefs.tosEndpoint(ctx),
        )
    }

    /**
     * 拉 → 合并 → 推。
     *
     * 每一轮都**重新拉**：推的时候带的是这一轮的 etag，别人抢先写过就会 412，
     * 重来一次就能把对方的改动并进来。不做「本地缓存 etag 直接推」那种优化——
     * 省一次请求，换来的是偶尔把 Mac 上刚勾的完成状态覆盖掉。
     */
    private fun runSync(ctx: Context): Report {
        val config = configOrNull(ctx) ?: return skip()
        var lastError: String? = null

        repeat(MAX_ATTEMPTS) {
            val local = VoiceMemos.list(ctx)
            val remote =
                try {
                    VoiceMemosSyncClient.pull(config)
                } catch (e: Exception) {
                    return fail(e.message ?: e.toString())
                }

            val remoteMemos = remote?.memos.orEmpty()
            val merged =
                VoiceMemosSyncClient.merge(
                    local = local,
                    remote = remoteMemos,
                )
            val localIds = local.mapTo(HashSet()) { it.id }
            val remoteIds = remoteMemos.mapTo(HashSet()) { it.id }

            // 云端已经有同样的内容：不必再写一遍（省一次 PUT，也少一次冲突机会）。
            // 但**本地仍然要按云端那份整体对齐**——勾完成、删除都是 Mac 在做，
            // 手机这边只是镜像。以前这里只把「云端多出来的」并进来，于是
            // Mac 上勾掉的、删掉的，手机上永远看不到。
            val needsPush = merged.any { it.id !in remoteIds }

            if (!needsPush) {
                val changed = VoiceMemos.mergeRemote(ctx, remoteMemos)
                return report(
                    uploaded = 0,
                    downloaded = if (changed) remoteMemos.count { it.id !in localIds } else 0,
                    error = null,
                )
            }

            try {
                VoiceMemosSyncClient.push(config, merged, remote?.etag)
                // 推成功之后才对齐本地：推失败时本地一个字都不动。
                val changed = VoiceMemos.mergeRemote(ctx, merged)
                return report(
                    uploaded = merged.count { it.id !in remoteIds },
                    downloaded = if (changed) merged.count { it.id !in localIds } else 0,
                    error = null,
                )
            } catch (e: VoiceMemosSyncClient.ConflictException) {
                lastError = "云端刚被另一台设备更新，正在重试"
                Timber.i("待办同步遇到 ETag 冲突，重拉重试")
            } catch (e: Exception) {
                return fail(e.message ?: e.toString())
            }
        }
        return fail(lastError ?: "推送重试次数过多")
    }

    private fun report(
        uploaded: Int,
        downloaded: Int,
        error: String?,
    ): Report {
        val r =
            Report(
                uploaded = uploaded,
                downloaded = downloaded,
                syncedAt = System.currentTimeMillis(),
                error = error,
            )
        lastReport = r
        return r
    }

    private fun fail(message: String): Report = report(uploaded = 0, downloaded = 0, error = message)

    private fun skip(): Report {
        val r = Report(uploaded = 0, downloaded = 0, syncedAt = 0L, skipped = true)
        lastReport = r
        return r
    }
}
