/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 弱网自动补传队列的纯逻辑模型（无 Android 依赖，直接跑 JVM 单测）。
 *
 * 约束：
 * - 单条最多自动补传 [MAX_AUTO_ATTEMPTS] 次，超过后移出自动队列（用户仍可在历史页手动点「重新转写」）；
 * - 超过 [EXPIRY_MS]（24 小时）的旧条目自动过期，避免几天后突然在后台发请求惊扰用户；
 * - 同一条录音去重且最新优先，保证用户刚刚在高铁隧道里说完的那段第一时间补出来。
 */
internal class VoiceAutoRetryQueue {
    data class Item(
        val entryId: String,
        val shouldFileAsMemo: Boolean = false,
        val enqueuedAtMs: Long,
        val attempts: Int = 0,
        val nextAttemptAtMs: Long = 0L,
    )

    private val items = mutableListOf<Item>()

    fun snapshot(): List<Item> = items.toList()

    fun isEmpty(): Boolean = items.isEmpty()

    fun ids(): Set<String> = items.map { it.entryId }.toSet()

    fun enqueue(
        entryId: String,
        shouldFileAsMemo: Boolean,
        nowMs: Long,
    ): Boolean {
        if (entryId.isBlank()) return false
        val existingIdx = items.indexOfFirst { it.entryId == entryId }
        if (existingIdx >= 0) {
            val old = items[existingIdx]
            items[existingIdx] =
                old.copy(
                    shouldFileAsMemo = old.shouldFileAsMemo || shouldFileAsMemo,
                    nextAttemptAtMs = 0L,
                )
            return true
        }
        items.add(
            0,
            Item(
                entryId = entryId,
                shouldFileAsMemo = shouldFileAsMemo,
                enqueuedAtMs = nowMs,
                attempts = 0,
                nextAttemptAtMs = 0L,
            ),
        )
        while (items.size > MAX_QUEUE_SIZE) {
            items.removeAt(items.size - 1)
        }
        return true
    }

    fun remove(entryId: String): Boolean = items.removeAll { it.entryId == entryId }

    fun clear(): Boolean {
        if (items.isEmpty()) return false
        items.clear()
        return true
    }

    /** 清理已过期或超过最大尝试次数的条目，返回是否有变动。 */
    fun prune(nowMs: Long): Boolean {
        val before = items.size
        items.removeAll { item ->
            nowMs - item.enqueuedAtMs > EXPIRY_MS || item.attempts >= MAX_AUTO_ATTEMPTS
        }
        return items.size != before
    }

    /** 网络刚恢复/切换时，清掉退避冷却，允许立刻重新尝试。 */
    fun resetBackoff() {
        for (i in items.indices) {
            if (items[i].nextAttemptAtMs > 0L) {
                items[i] = items[i].copy(nextAttemptAtMs = 0L)
            }
        }
    }

    /** 挑出最新一条当前已到尝试时间的条目。 */
    fun nextReady(nowMs: Long): Item? = items.firstOrNull { it.nextAttemptAtMs <= nowMs }

    /** 距离下一条可尝试条目还需要等多久；队列空返回 null。 */
    fun millisUntilNextReady(nowMs: Long): Long? {
        if (items.isEmpty()) return null
        val earliest = items.minOf { it.nextAttemptAtMs }
        return (earliest - nowMs).coerceAtLeast(0L)
    }

    /** 记录一次弱网补传失败并计算下次退避；达到次数上限则移出自动队列。 */
    fun recordRetryableFailure(
        entryId: String,
        nowMs: Long,
    ): Boolean {
        val idx = items.indexOfFirst { it.entryId == entryId }
        if (idx < 0) return false
        val current = items[idx]
        val nextAttempts = current.attempts + 1
        if (nextAttempts >= MAX_AUTO_ATTEMPTS) {
            items.removeAt(idx)
            return true
        }
        items[idx] =
            current.copy(
                attempts = nextAttempts,
                nextAttemptAtMs = nowMs + backoffDelayMs(nextAttempts),
            )
        return true
    }

    fun toJson(): String {
        val arr = JSONArray()
        items.forEach {
            arr.put(
                JSONObject()
                    .put("entryId", it.entryId)
                    .put("memo", it.shouldFileAsMemo)
                    .put("enqueuedAt", it.enqueuedAtMs)
                    .put("attempts", it.attempts)
                    .put("nextAt", it.nextAttemptAtMs),
            )
        }
        return arr.toString()
    }

    fun loadJson(
        raw: String,
        nowMs: Long,
    ) {
        items.clear()
        val arr = runCatching { JSONArray(raw) }.getOrNull() ?: return
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("entryId")
            if (id.isBlank()) continue
            val item =
                Item(
                    entryId = id,
                    shouldFileAsMemo = o.optBoolean("memo", false),
                    enqueuedAtMs = o.optLong("enqueuedAt", nowMs),
                    attempts = o.optInt("attempts", 0),
                    nextAttemptAtMs = o.optLong("nextAt", 0L),
                )
            if (items.none { it.entryId == id }) {
                items.add(item)
            }
        }
        prune(nowMs)
    }

    companion object {
        const val MAX_AUTO_ATTEMPTS = 12
        const val MAX_QUEUE_SIZE = 30
        const val EXPIRY_MS = 24L * 60 * 60 * 1000L

        fun backoffDelayMs(attempt: Int): Long =
            when {
                attempt <= 1 -> 5_000L
                attempt == 2 -> 15_000L
                attempt == 3 -> 30_000L
                attempt == 4 -> 60_000L
                attempt == 5 -> 120_000L
                else -> 180_000L
            }
    }
}

/**
 * 弱网 / 高铁隧道离线录音的**联网自动补传调度器**。
 *
 * ## 设计原则
 * 1. **平时零耗电、零常驻**：只有在确实存在「因断网没能转出的云端录音」时才注册
 *    [VoiceNetwork.observeAvailable]；队列一空立刻反注册。
 * 2. **绝不打架**：录音中或用户正在手动重新转写时主动礼让，等空闲再补。
 * 3. **安全交付**：补传成功后先落进 [VoiceHistory]（历史页实时局部刷新），若原本
 *    属于通知栏待办则自动补进 [VoiceMemos]，并回调 [VoiceSession.onAutoRetranscribed]
 *    在面板空闲时给出只读预览卡或发静默回执通知——绝不往用户当前正在聊天的无关输入框硬插字。
 */
object VoiceAutoRetryManager {
    fun interface Listener {
        fun onQueueChanged(pendingIds: Set<String>)
    }

    private const val FILE_NAME = "voice_auto_retry.json"
    private const val NETWORK_DEBOUNCE_MS = 1_500L
    private const val INITIAL_ONLINE_RETRY_MS = 3_500L
    private const val BETWEEN_ITEMS_DELAY_MS = 800L

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val queue = VoiceAutoRetryQueue()
    private val listeners = CopyOnWriteArraySet<Listener>()

    @Volatile
    private var loaded = false

    @Volatile
    private var appCtx: Context? = null

    @Volatile
    private var inFlightEntryId: String? = null

    private var networkObserver: AutoCloseable? = null

    private val triggerRunnable =
        Runnable {
            val ctx = appCtx ?: return@Runnable
            processNext(ctx)
        }

    fun addListener(listener: Listener) {
        listeners += listener
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    /** 应用启动或回前台时恢复持久化队列：有未补完的弱网录音才挂网络监听。 */
    fun init(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        val hasPending =
            synchronized(lock) {
                ensureLoadedLocked(app)
                val changed = queue.prune(System.currentTimeMillis())
                if (changed) persistLocked(app)
                !queue.isEmpty()
            }
        syncObserver(app, hasPending)
        if (hasPending && VoiceNetwork.isOnline(app)) {
            scheduleTrigger(NETWORK_DEBOUNCE_MS)
        }
    }

    /** 将一条刚因弱网/断网失败的云端录音排入联网自动补传队列。 */
    fun enqueue(
        ctx: Context,
        entryId: String,
        shouldFileAsMemo: Boolean = false,
    ) {
        val app = ctx.applicationContext
        appCtx = app
        val ids =
            synchronized(lock) {
                ensureLoadedLocked(app)
                queue.prune(System.currentTimeMillis())
                queue.enqueue(entryId, shouldFileAsMemo, System.currentTimeMillis())
                persistLocked(app)
                queue.ids()
            }
        Timber.i("弱网录音已加入联网自动补传队列：$entryId（memo=$shouldFileAsMemo，队列=${ids.size}）")
        notifyListeners(ids)
        syncObserver(app, hasPending = ids.isNotEmpty())
        if (VoiceNetwork.isOnline(app)) {
            scheduleTrigger(INITIAL_ONLINE_RETRY_MS)
        }
    }

    fun remove(
        ctx: Context,
        entryId: String,
    ) {
        val app = ctx.applicationContext
        appCtx = app
        val ids =
            synchronized(lock) {
                ensureLoadedLocked(app)
                if (!queue.remove(entryId)) return
                persistLocked(app)
                queue.ids()
            }
        notifyListeners(ids)
        syncObserver(app, hasPending = ids.isNotEmpty())
    }

    fun clear(ctx: Context) {
        val app = ctx.applicationContext
        appCtx = app
        val cleared =
            synchronized(lock) {
                ensureLoadedLocked(app)
                val ok = queue.clear()
                if (ok) persistLocked(app)
                ok
            }
        if (cleared) notifyListeners(emptySet())
        syncObserver(app, hasPending = false)
    }

    fun pendingIds(ctx: Context): Set<String> {
        val app = ctx.applicationContext
        return synchronized(lock) {
            ensureLoadedLocked(app)
            if (queue.prune(System.currentTimeMillis())) persistLocked(app)
            queue.ids()
        }
    }

    /** 前台恢复 / 录音结束回到空闲 / 切回云端引擎时轻推一次检查。 */
    fun kick(
        ctx: Context,
        delayMs: Long = NETWORK_DEBOUNCE_MS,
    ) {
        val app = ctx.applicationContext
        appCtx = app
        val hasPending =
            synchronized(lock) {
                ensureLoadedLocked(app)
                !queue.isEmpty()
            }
        syncObserver(app, hasPending)
        if (hasPending && VoiceNetwork.isOnline(app)) {
            scheduleTrigger(delayMs)
        }
    }

    private fun scheduleTrigger(delayMs: Long) {
        main.removeCallbacks(triggerRunnable)
        main.postDelayed(triggerRunnable, delayMs.coerceAtLeast(0L))
    }

    private fun syncObserver(
        app: Context,
        hasPending: Boolean,
    ) {
        if (!hasPending) {
            val obs =
                synchronized(lock) {
                    val o = networkObserver
                    networkObserver = null
                    o
                }
            runCatching { obs?.close() }
            main.removeCallbacks(triggerRunnable)
            return
        }
        val needRegister = synchronized(lock) { networkObserver == null }
        if (!needRegister) return
        val obs =
            VoiceNetwork.observeAvailable(app) {
                Timber.i("系统网络已恢复，准备自动补传弱网录音")
                synchronized(lock) {
                    queue.resetBackoff()
                }
                scheduleTrigger(NETWORK_DEBOUNCE_MS)
            }
        if (obs != null) {
            synchronized(lock) {
                if (networkObserver == null && !queue.isEmpty()) {
                    networkObserver = obs
                } else {
                    runCatching { obs.close() }
                }
            }
        }
    }

    private fun processNext(app: Context) {
        if (inFlightEntryId != null) return
        if (VoiceSession.isCapturing() || VoiceTranscriber.isBusy()) {
            // 正在录音或用户正在手动重转写：绝不抢占，稍后再看。
            scheduleTrigger(5_000L)
            return
        }
        // 用户主动切到本地识别时，不偷偷走云端流量。
        if (VoicePrefs.engine(app) != AsrEngine.Cloud) return
        if (VoicePrefs.apiKey(app).isBlank()) return
        if (!VoiceNetwork.isOnline(app)) return

        val now = System.currentTimeMillis()
        var nextItem: VoiceAutoRetryQueue.Item? = null
        var waitMs: Long? = null
        var changed = false
        var remainingIds: Set<String> = emptySet()

        synchronized(lock) {
            ensureLoadedLocked(app)
            if (queue.prune(now)) changed = true

            // 过滤掉已经被删除、已手动补出文字、或无音频文件的过时任务。
            val staleIds = mutableListOf<String>()
            for (item in queue.snapshot()) {
                val entry = VoiceHistory.find(app, item.entryId)
                if (entry == null || entry.hasText || !entry.hasAudio || entry.status == VoiceHistory.Status.Completed) {
                    staleIds += item.entryId
                }
            }
            staleIds.forEach {
                if (queue.remove(it)) changed = true
            }

            nextItem = queue.nextReady(now)
            if (nextItem == null) {
                waitMs = queue.millisUntilNextReady(now)
            }
            if (changed) persistLocked(app)
            remainingIds = queue.ids()
        }

        if (changed) notifyListeners(remainingIds)
        syncObserver(app, hasPending = remainingIds.isNotEmpty())

        val target = nextItem
        if (target == null) {
            val delay = waitMs
            if (delay != null) {
                scheduleTrigger(delay.coerceAtLeast(1_000L))
            }
            return
        }

        inFlightEntryId = target.entryId
        Timber.i("开始联网自动补传录音：${target.entryId}（第 ${target.attempts + 1} 次）")
        val started =
            VoiceTranscriber.transcribe(
                ctx = app,
                entryId = target.entryId,
                forceEngine = AsrEngine.Cloud,
                callback =
                    object : VoiceTranscriber.Callback {
                        override fun onDone(
                            entryId: String,
                            text: String,
                        ) {
                            main.post {
                                inFlightEntryId = null
                                val entry = VoiceHistory.find(app, entryId)
                                if (entry != null) {
                                    VoiceHistory.markCompleted(app, entryId, text, 0L)
                                }
                                remove(app, entryId)
                                var filedAsMemo = false
                                if (target.shouldFileAsMemo && text.isNotBlank()) {
                                    val saved = runCatching { VoiceMemos.add(app, text) }.getOrNull()
                                    if (saved != null) {
                                        filedAsMemo = true
                                        VoiceSession.markEntryFiledAsMemo(entryId)
                                        runCatching { VoiceMemosSyncManager.onLocalChange(app) }
                                    }
                                }
                                Timber.i("联网自动补传成功：$entryId（${text.length} 字，memo=$filedAsMemo）")
                                VoiceSession.onAutoRetranscribed(app, entryId, text, filedAsMemo)
                                kick(app, delayMs = BETWEEN_ITEMS_DELAY_MS)
                            }
                        }

                        override fun onFailed(
                            entryId: String,
                            message: String,
                            retryable: Boolean,
                        ) {
                            main.post {
                                inFlightEntryId = null
                                Timber.w("联网自动补传失败：$entryId -> $message")
                                if (VoiceFailure.isAuth(message)) {
                                    VoiceHistory.markFailed(app, entryId, VoiceHistory.Status.Failed, message)
                                    clear(app)
                                    return@post
                                }
                                val status = VoiceHistory.statusAfterRetryFailure(message, retryable)
                                val entry = VoiceHistory.find(app, entryId)
                                if (entry != null && !entry.preservesTextOnRetryFailure) {
                                    VoiceHistory.markFailed(app, entryId, status, message)
                                }
                                if (status == VoiceHistory.Status.Empty) {
                                    // 服务端明确说没人说话：移出自动队列（用户仍可在历史页手动重转）。
                                    remove(app, entryId)
                                    kick(app, delayMs = BETWEEN_ITEMS_DELAY_MS)
                                    return@post
                                }
                                val nowAfter = System.currentTimeMillis()
                                val idsAfter: Set<String>
                                val nextWait: Long?
                                synchronized(lock) {
                                    queue.recordRetryableFailure(entryId, nowAfter)
                                    persistLocked(app)
                                    idsAfter = queue.ids()
                                    nextWait = queue.millisUntilNextReady(nowAfter)
                                }
                                notifyListeners(idsAfter)
                                syncObserver(app, hasPending = idsAfter.isNotEmpty())
                                if (nextWait != null && VoiceNetwork.isOnline(app)) {
                                    scheduleTrigger(nextWait.coerceAtLeast(2_000L))
                                }
                            }
                        }
                    },
            )
        if (!started) {
            inFlightEntryId = null
            scheduleTrigger(5_000L)
        }
    }

    private fun notifyListeners(ids: Set<String>) {
        val emit = {
            listeners.forEach { l -> runCatching { l.onQueueChanged(ids) } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) emit() else main.post(emit)
    }

    private fun ensureLoadedLocked(ctx: Context) {
        if (loaded) return
        loaded = true
        val f = file(ctx)
        if (!f.isFile) return
        runCatching { queue.loadJson(f.readText(), System.currentTimeMillis()) }
            .onFailure { Timber.w(it, "读取自动补传队列失败") }
    }

    private fun persistLocked(ctx: Context) {
        runCatching {
            val target = file(ctx)
            val temp = File(target.parentFile, "$FILE_NAME.tmp")
            temp.writeText(queue.toJson())
            if (!temp.renameTo(target)) {
                target.writeText(queue.toJson())
                temp.delete()
            }
        }.onFailure { Timber.w(it, "写入自动补传队列失败") }
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)
}
