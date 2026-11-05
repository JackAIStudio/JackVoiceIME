/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import com.volcengine.tos.TOSV2
import com.volcengine.tos.TOSV2ClientBuilder
import com.volcengine.tos.TosServerException
import com.volcengine.tos.model.`object`.GetObjectV2Input
import com.volcengine.tos.model.`object`.PutObjectInput
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 待办推到 TOS，给 Mac 端拉。
 *
 * ## 和词库同步是两个对象
 *
 * 词库走 `glossary.json`，那边有一套 `format` + `etag` + 冲突合并的规矩，
 * 服务的是「两端都可能改同一批条目」的场景。待办不一样：**手机只负责新建**，
 * 勾完成和删除都在 Mac 上做。语义差这么多，塞进同一个对象只会让两套逻辑互相污染。
 *
 * 所以另起一个 `memos.json`，桶和凭据沿用词库那套（`jackvoice-glossary`）。
 *
 * ## 合并规则：并集，按 id
 *
 * 手机推的时候**不覆盖云端**，而是「拉下来 → 并上自己本地的 → 推回去」：
 *
 * - 云端有、本地没有的（Mac 那边新建的，或别的设备建的）→ 留在结果里，不删；
 * - 本地有、云端没有的 → 追加进去；
 * - 两边都有的 id → **以云端那份为准**。因为状态（completed）是 Mac 在维护，
 *   手机这边永远是初始值，拿本地的覆盖回去会把 Mac 勾好的又变回未完成。
 *
 * 这条「同 id 云端优先」是整个协议里最容易写错的一处：反了就会出现
 * 「在 Mac 上勾掉，下次手机一同步又活过来」。
 */
object VoiceMemosSyncClient {
    /** 云端对象。桶与词库共用，key 分开。 */
    const val KEY = "memos.json"

    /** 格式标识。Mac 端认这个值，不认就当不是我们的文件。 */
    const val FORMAT = "jackvoice-memos-v1"

    data class Config(
        val accessKeyId: String,
        val secretAccessKey: String,
        val bucket: String = "jackvoice-glossary",
        val region: String = "cn-beijing",
        val endpoint: String = "tos-cn-beijing.volces.com",
    ) {
        val usable: Boolean get() = accessKeyId.isNotBlank() && secretAccessKey.isNotBlank()
    }

    /** 云端那一份：合并后的完整列表 + 它的 etag（下次推要用）。 */
    data class Remote(
        val memos: List<VoiceMemos.Memo>,
        val etag: String,
    )

    class ConflictException : IllegalStateException("云端待办已被另一台设备更新")

    /**
     * 拉云端。对象不存在时返回 null（第一次用，很正常）。
     *
     * 解析不出来时**不抛**，当成「云端还没有」处理：宁可少一次合并，
     * 也不能因为一份坏 JSON 把手机上已经记下的待办卡住。
     */
    fun pull(config: Config): Remote? {
        val client = client(config)
        val output =
            try {
                client.getObject(
                    GetObjectV2Input().setBucket(config.bucket).setKey(KEY),
                )
            } catch (e: TosServerException) {
                if (e.statusCode == 404 || e.code == "NoSuchKey") return null
                throw e
            }
        val bytes = output.content.use { it.readBytes() }
        val root = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrNull()
        if (root == null) {
            Timber.w("云端 memos.json 不是合法 JSON，按「还没有」处理")
            return null
        }
        val arr = root.optJSONArray("memos") ?: JSONArray()
        val memos = mutableListOf<VoiceMemos.Memo>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id").trim()
            val text = obj.optString("text").trim()
            if (id.isEmpty() || text.isEmpty()) continue
            memos +=
                VoiceMemos.Memo(
                    id = id,
                    text = text,
                    createdAtMs = obj.optLong("createdAtMs", 0L),
                    completed = obj.optBoolean("completed", false),
                    source = obj.optString("source").ifBlank { VoiceMemos.SOURCE_PHONE },
                )
        }
        return Remote(memos, output.etag.orEmpty())
    }

    /**
     * 推上去。
     *
     * @param baseEtag 上次拉到的 etag。非空走 `If-Match`（乐观锁），
     *                 空走 `If-None-Match: *`（只允许新建）。
     *                 两种都会在别人抢先写过时抛 [ConflictException]，调用方重拉重试。
     */
    fun push(
        config: Config,
        memos: List<VoiceMemos.Memo>,
        baseEtag: String?,
    ) {
        val body = encode(memos)
        val bytes = body.toByteArray(Charsets.UTF_8)
        val client = client(config)
        try {
            val input =
                PutObjectInput()
                    .setBucket(config.bucket)
                    .setKey(KEY)
                    .setContent(bytes.inputStream())
                    .setContentLength(bytes.size.toLong())
            if (baseEtag.isNullOrBlank()) {
                input.setForbidOverwrite(true)
            } else {
                input.setIfMatch(baseEtag)
            }
            client.putObject(input)
        } catch (e: TosServerException) {
            if (e.statusCode == 412 || e.statusCode == 409 ||
                e.code == "PreconditionFailed" || e.code == "FileAlreadyExists"
            ) {
                throw ConflictException()
            }
            throw e
        }
    }

    /** 序列化成云端形状。与 [VoiceMemos.persist] 的本地格式一致，少一层 `format` 以外的差异。 */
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
        return JSONObject()
            .put("format", FORMAT)
            .put("version", 1)
            .put("memos", arr)
            .toString()
    }

    /**
     * 合并：云端优先，本地补新。
     *
     * @param local 这台手机上的全部待办
     * @param remote 云端拉下来的
     * @return 合并结果（按时间倒序）
     */
    fun merge(
        local: List<VoiceMemos.Memo>,
        remote: List<VoiceMemos.Memo>,
    ): List<VoiceMemos.Memo> {
        val byId = LinkedHashMap<String, VoiceMemos.Memo>()
        // 先放本地的，再用云端的覆盖同 id —— 顺序就是优先级。
        local.forEach { byId[it.id] = it }
        remote.forEach { byId[it.id] = it }
        return byId.values.sortedByDescending { it.createdAtMs }
    }

    private fun client(config: Config): TOSV2 =
        TOSV2ClientBuilder().build(
            config.region.trim(),
            config.endpoint.trim(),
            config.accessKeyId.trim(),
            config.secretAccessKey.trim(),
        )
}
