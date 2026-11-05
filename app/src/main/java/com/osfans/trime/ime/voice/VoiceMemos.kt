/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.File
import java.util.UUID

/**
 * 手机上的待办。**只收「两头都在通知栏」那一轮**的文字，见
 * [VoiceDelivery.shouldFileAsMemo]。
 *
 * ## 和听写历史的分工
 *
 * [VoiceHistory] 记的是「我什么时候说了什么」，一条不落，带音频。
 * 这里记的是「我临时想起来、得回头做的一件事」，是用户主动挑出来的一小撮。
 * 两者不重叠，删待办不该影响历史，反过来也一样。
 *
 * ## 存储
 *
 * 与 [VoiceHistory] 同款：应用私有目录一个 JSON，先写临时文件再改名，
 * 写到一半被杀不会把整份待办写成半截。字段名与 macOS 端
 * `MemoItem` 逐字对齐（id / text / createdAtMs / completed / source），
 * 云同步接上之后两边直接对得上，不用再翻译一遍。
 *
 * ## id 为什么必须是 UUID
 *
 * 云同步按 id 去重。手机每次推送都带着同一个 id，Mac 那边收到第二次时
 * 才不会把它当成一条新待办又插一遍。
 */
object VoiceMemos {
    /**
     * 一条待办。
     *
     * [source] 固定写 `phone`：Mac 端靠它区分「我在电脑上记的」和
     * 「我在外面用手机记的」。别改成 voice——那个值在 Mac 那边指的是
     * 桌面听写置顶，混用会让待办列表上的来源图标指错。
     */
    data class Memo(
        val id: String,
        val text: String,
        val createdAtMs: Long,
        val completed: Boolean = false,
        val source: String = SOURCE_PHONE,
    )

    /** 与桌面端 `memos.rs` 的 SOURCE_* 对齐；手机只产生这一个值。 */
    const val SOURCE_PHONE = "phone"

    private const val FILE_NAME = "voice_memos.json"

    /**
     * 上限。留着够长的回顾，又不至于让一个永远不清的列表把文件撑大。
     * 超了从最老的开始丢——最新的才是还可能要做的。
     */
    private const val MAX_MEMOS = 300

    private var cache: MutableList<Memo>? = null

    // ── 读 ──────────────────────────────────────────────────────────────

    @Synchronized
    fun list(ctx: Context): List<Memo> {
        ensureLoaded(ctx)
        return cache.orEmpty().toList()
    }

    @Synchronized
    fun size(ctx: Context): Int {
        ensureLoaded(ctx)
        return cache?.size ?: 0
    }

    // ── 写 ──────────────────────────────────────────────────────────────

    /**
     * 收一条待办。**先落盘**，调用方拿到返回值就算记下了。
     *
     * 云同步是后面的事：断网、TOS 没配、飞航模式都不影响这里。
     * 这是「终稿先落盘」的全部意义。
     *
     * @return 新条目；文本为空时返回 null（不产生空待办）。
     */
    @Synchronized
    fun add(
        ctx: Context,
        text: String,
        atMillis: Long = System.currentTimeMillis(),
        id: String = UUID.randomUUID().toString(),
    ): Memo? {
        val body = text.trim()
        if (body.isEmpty()) return null
        ensureLoaded(ctx)
        val items = cache ?: mutableListOf<Memo>().also { cache = it }
        // 同一个 id 再来一次就当更新，不插重复（推送重试会走到这里）。
        items.removeAll { it.id == id }
        val memo = Memo(id = id, text = body, createdAtMs = atMillis)
        items.add(0, memo)
        while (items.size > MAX_MEMOS) items.removeAt(items.size - 1)
        persist(ctx)
        return memo
    }

    /** 删一条。返回是否真的删掉了。 */
    @Synchronized
    fun delete(
        ctx: Context,
        id: String,
    ): Boolean {
        ensureLoaded(ctx)
        val items = cache ?: return false
        val removed = items.removeAll { it.id == id }
        if (removed) persist(ctx)
        return removed
    }

    /**
     * 勾 / 取消完成。
     *
     * 手机上暂时**没有界面用这个**：待办的状态统一回 Mac 上改，
     * 省掉两边逐条比时间戳的整套逻辑。能力留着，是因为哪天手机上
     * 要看「哪些已经做完了」，得有东西撑住。
     */
    @Synchronized
    fun toggle(
        ctx: Context,
        id: String,
    ): Boolean {
        ensureLoaded(ctx)
        val items = cache ?: return false
        val index = items.indexOfFirst { it.id == id }
        if (index < 0) return false
        items[index] = items[index].copy(completed = !items[index].completed)
        persist(ctx)
        return true
    }

    /**
     * 把云端那一份**整体**同步进本地。
     *
     * 和以前那个只追加的版本不同，这里要处理三件事：
     *
     * 1. **云端有、本地没有** → 追加（Mac 上新建的，或别的设备记的）
     * 2. **两边都有** → 用云端那份覆盖本地。状态（completed）是 Mac 在维护的，
     *    手机这边永远只是镜像；不覆盖的话，在 Mac 上勾掉的待办在手机上永远是
     *    未完成——实测就是这个现象。
     * 3. **本地有、云端没有** → 从本地删掉。云端是权威列表，那边删了这边就该消失。
     *    以前不做这一步，于是「Mac 上删掉的待办手机上还在」，而且手机自己删掉的
     *    还会被云端拉回来。
     *
     * 唯一的例外是**还没推上去的新条目**：本地刚记下、这一轮还没推成功时，
     * 它确实不在云端。所以调用方必须保证「先推成功，再调这里」——
     * [VoiceMemosSyncManager] 就是这么做的（推完才 merge）。
     *
     * @return 是否真的变了（没变就不写盘、不刷新界面）。
     */
    @Synchronized
    fun mergeRemote(
        ctx: Context,
        remote: List<Memo>,
    ): Boolean {
        ensureLoaded(ctx)
        val items = cache ?: mutableListOf<Memo>().also { cache = it }
        val byId = remote.associateBy { it.id }
        var changed = false

        // 1 + 2：以云端为准覆盖/追加。文本也一起更新——Mac 那边不会改文本，
        // 但真改了的话手机应该跟着变，而不是留一份旧的。
        val next = mutableListOf<Memo>()
        remote.forEach { incoming ->
            val existing = items.firstOrNull { it.id == incoming.id }
            val merged = if (existing == null) incoming else incoming.copy(source = existing.source)
            if (existing == null || existing != merged) changed = true
            next += merged
        }

        // 3：本地有、云端没有的，删掉。
        val before = items.size
        val kept = items.filter { it.id in byId }
        if (kept.size != before) changed = true

        if (!changed) return false
        items.clear()
        items.addAll(next)
        items.sortByDescending { it.createdAtMs }
        while (items.size > MAX_MEMOS) items.removeAt(items.size - 1)
        persist(ctx)
        return true
    }

    /** 给测试和「清空重来」用。 */
    @Synchronized
    fun clear(ctx: Context) {
        cache = mutableListOf()
        persist(ctx)
    }

    // ── 落盘 ────────────────────────────────────────────────────────────

    private fun ensureLoaded(ctx: Context) {
        if (cache != null) return
        cache =
            runCatching {
                val target = file(ctx)
                if (!target.isFile) return@runCatching mutableListOf<Memo>()
                val raw = target.readText(Charsets.UTF_8)
                // 落盘写的是 `{format, memos:[...]}`（为了和桌面端 / 云端同一个形状），
                // 所以这里要取 `memos`，不能把整个文件当数组解析。
                // 早期版本曾经直接存数组，读的时候顺手兼容一下，别让老数据读不出来。
                val arr =
                    runCatching { JSONObject(raw).optJSONArray("memos") }
                        .getOrNull()
                        ?: JSONArray(raw)
                val items = mutableListOf<Memo>()
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id").trim()
                    val text = obj.optString("text").trim()
                    if (id.isEmpty() || text.isEmpty()) continue
                    items +=
                        Memo(
                            id = id,
                            text = text,
                            createdAtMs = obj.optLong("createdAtMs", 0L),
                            completed = obj.optBoolean("completed", false),
                            source = obj.optString("source").ifBlank { SOURCE_PHONE },
                        )
                }
                items.sortedByDescending { it.createdAtMs }.toMutableList()
            }.onFailure { Timber.w(it, "读取待办失败") }
                .getOrElse { mutableListOf() }
    }

    private fun persist(ctx: Context) {
        runCatching {
            val arr = JSONArray()
            cache.orEmpty().forEach {
                arr.put(
                    JSONObject()
                        .put("id", it.id)
                        .put("text", it.text)
                        .put("createdAtMs", it.createdAtMs)
                        .put("completed", it.completed)
                        .put("source", it.source),
                )
            }
            val body = JSONObject().put("format", "jackvoice-memos-v1").put("memos", arr).toString()
            // 先写临时文件再改名：写到一半被杀不会把整份待办写成半截。
            val target = file(ctx)
            val temp = File(target.parentFile, "$FILE_NAME.tmp")
            temp.writeText(body, Charsets.UTF_8)
            if (!temp.renameTo(target)) {
                target.writeText(body, Charsets.UTF_8)
                temp.delete()
            }
        }.onFailure { Timber.w(it, "写入待办失败") }
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE_NAME)
}
