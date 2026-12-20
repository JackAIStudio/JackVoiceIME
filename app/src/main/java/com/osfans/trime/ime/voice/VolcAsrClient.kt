/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 豆包（火山引擎）双向流式识别客户端。
 *
 * 端点、请求头与桌面版一致；热词优先走云端热词表，未配置表 ID 时
 * 按请求级直传（归一化 + 100 字符预算）。
 *
 * ## 弱网与线程安全约定
 *
 * 1. **进程复用单个 [sharedClient]**：开启 `pingInterval(15s)` 与 `retryOnConnectionFailure(true)`，
 *    既能穿透移动蜂窝 / 高铁 NAT 保活并快速发现僵尸半开连接，又能复用连接池与 DNS 缓存，
 *    重连速度显著快于每次新建 `OkHttpClient`。
 * 2. **`WebSocket.queueSize()` 单位是字节（bytes），不是帧数**：
 *    以前误把 `MAX_QUEUED_FRAMES = 64L` 当帧数上限，实际上只要有 1 帧（约 2KB）在途就会超限，
 *    弱网高 RTT 下后续音频帧被静默丢弃。现在统一按字节背压（[MAX_QUEUED_BYTES] = 512KB）。
 * 3. **全锁保护状态，锁外回调监听**：`feed()`、`stop()`、`onOpen()`、`cancel()` 来自不同线程，
 *    统一用 [lock] 护住 `ws/seq/audioReady/stopPending/prebuffer`，回调一律在锁外触发避免死锁。
 */
class VolcAsrClient(
    private val config: Config,
    private val listener: Listener,
) {
    data class Config(
        val apiKey: String,
        val resourceId: String = VolcProtocol.DEFAULT_RESOURCE_ID,
        val hotwords: List<String> = emptyList(),
        /** 云端热词表 ID；非空时优先整表生效，忽略 [hotwords]。 */
        val boostingTableId: String = "",
        val uid: String = "jackvoice",
        /** 二遍终稿：停止后服务端再给一次更准的非流式结果 */
        val enableNonstream: Boolean = true,
    )

    interface Listener {
        /** 实时（一遍）结果 */
        fun onPartial(text: String)

        /** 终稿（二遍）结果（纯静音时可能为空串，调用方自行处理） */
        fun onFinal(text: String)

        fun onError(message: String)

        fun onClosed()

        /** 连接已建立、FullClientRequest 已发出，可以开始按背压灌音频。 */
        fun onOpen() {}
    }

    private enum class SendOutcome { Sent, Backpressure, Broken }

    companion object {
        private const val TAG = "JackVoice"

        /** 建连握手期间的本地预缓冲上限（约 60 秒 100ms 块）；外层仍有 WAV 持久化兜底。 */
        private const val MAX_PREBUFFER_CHUNKS = 600

        /**
         * OkHttp `WebSocket.queueSize()` 的待发送字节上限（512 KB）。
         * 超过此值返回 false 通知上层暂停推帧，绝不丢弃音频。
         */
        const val MAX_QUEUED_BYTES = 512 * 1024L

        private val sharedClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS) // 长连接不设读超时，由心跳与上层看门狗探测
                .writeTimeout(15, TimeUnit.SECONDS)
                .pingInterval(15, TimeUnit.SECONDS) // 高铁/蜂窝 NAT 保活与僵尸连接探测
                .retryOnConnectionFailure(true)
                .build()
        }
    }

    private val lock = Any()
    private var ws: WebSocket? = null
    private var seq = 1
    private var audioReady = false
    private var stopPending = false
    private val prebuffer = ArrayDeque<ByteArray>()

    /** 发末包的时刻，用来算「停止 → 服务端回帧」的耗时。诊断用。 */
    @Volatile
    private var stopAt = 0L

    /** 最后一版流式结果，只用于和终稿比对（不落正文）。诊断用。 */
    @Volatile
    private var lastPartial = ""

    @Volatile
    private var closed = false

    /** 连接已握手成功且尚未关闭，可以直接喂音频。 */
    val isReady: Boolean
        get() = synchronized(lock) { audioReady && !closed && ws != null }

    fun start() {
        val request =
            Request.Builder()
                .url(VolcProtocol.WS_ENDPOINT)
                .addHeader("X-Api-Key", config.apiKey)
                .addHeader("X-Api-Resource-Id", config.resourceId)
                .addHeader("X-Api-Request-Id", UUID.randomUUID().toString().lowercase())
                .addHeader("X-Api-Connect-Id", UUID.randomUUID().toString().lowercase())
                .addHeader("X-Api-Sequence", "-1")
                .build()

        val socket =
            sharedClient.newWebSocket(
                request,
                object : WebSocketListener() {
                    override fun onOpen(
                        webSocket: WebSocket,
                        response: Response,
                    ) {
                        var shouldNotifyOpen = false
                        var brokenError: String? = null
                        synchronized(lock) {
                            if (closed || ws !== webSocket) {
                                runCatching { webSocket.cancel() }
                                return
                            }
                            Log.i(TAG, "火山连接已建立")
                            val json =
                                VolcProtocol.buildFullClientRequestJson(
                                    hotwords = config.hotwords,
                                    boostingTableId = config.boostingTableId,
                                    uid = config.uid,
                                    enableNonstream = config.enableNonstream,
                                )
                            val payload = VolcProtocol.gzip(json.toByteArray(Charsets.UTF_8))
                            val frame =
                                VolcProtocol.buildFrame(
                                    VolcProtocol.MSG_FULL_CLIENT_REQ,
                                    seq,
                                    VolcProtocol.SERIALIZATION_JSON,
                                    VolcProtocol.COMPRESSION_GZIP,
                                    payload,
                                )
                            val sent = runCatching { webSocket.send(frame.toByteString()) }.getOrDefault(false)
                            if (!sent) {
                                closed = true
                                brokenError = "连接已断开"
                            } else {
                                seq += 1
                                audioReady = true
                                val flushed = flushPrebufferLocked()
                                if (flushed == SendOutcome.Broken) {
                                    closed = true
                                    brokenError = "连接已断开"
                                } else if (stopPending) {
                                    stopPending = false
                                    if (!sendLastFrameLocked()) {
                                        closed = true
                                        brokenError = "发送结束帧失败"
                                    }
                                } else {
                                    shouldNotifyOpen = true
                                }
                            }
                        }
                        if (brokenError != null) {
                            listener.onError(brokenError)
                        } else if (shouldNotifyOpen) {
                            listener.onOpen()
                        }
                    }

                    override fun onMessage(
                        webSocket: WebSocket,
                        bytes: ByteString,
                    ) {
                        if (closed) return
                        val parsed = VolcProtocol.parseServerFrame(bytes.toByteArray()) ?: return
                        logFrame(parsed)
                        when (parsed.msgType) {
                            VolcProtocol.MSG_SERVER_RESP -> {
                                val text = parsed.text.orEmpty()
                                if (parsed.isLast) {
                                    logFinalVsPreview(text, parsed.resultKeys)
                                    listener.onFinal(text)
                                } else if (text.isNotEmpty()) {
                                    lastPartial = text
                                    listener.onPartial(text)
                                }
                            }

                            VolcProtocol.MSG_SERVER_ERROR -> {
                                Log.e(TAG, "火山返回错误 code=${parsed.code} msg=${parsed.message}")
                                listener.onError(parsed.message ?: "识别服务返回错误")
                            }
                        }
                    }

                    override fun onFailure(
                        webSocket: WebSocket,
                        t: Throwable,
                        response: Response?,
                    ) {
                        val shouldNotify =
                            synchronized(lock) {
                                if (closed || ws !== webSocket) {
                                    false
                                } else {
                                    closed = true
                                    true
                                }
                            }
                        if (!shouldNotify) {
                            Log.i(TAG, "连接已由本地关闭，忽略这条 onFailure")
                            return
                        }
                        val httpCode = response?.code
                        val rawMsg =
                            when {
                                httpCode == 401 || httpCode == 403 -> "HTTP $httpCode Unauthorized"
                                !t.message.isNullOrBlank() -> t.message!!
                                httpCode != null -> "HTTP $httpCode 连接失败"
                                else -> "连接失败"
                            }
                        Log.e(TAG, "火山连接失败: $rawMsg")
                        listener.onError(rawMsg)
                    }

                    override fun onClosed(
                        webSocket: WebSocket,
                        code: Int,
                        reason: String,
                    ) {
                        Log.i(TAG, "火山连接关闭 code=$code 停止后=${elapsedSinceStop()}ms")
                        val shouldNotify =
                            synchronized(lock) {
                                if (closed || ws !== webSocket) {
                                    false
                                } else {
                                    closed = true
                                    true
                                }
                            }
                        if (shouldNotify) listener.onClosed()
                    }
                },
            )
        synchronized(lock) {
            if (closed) {
                runCatching { socket.cancel() }
            } else {
                ws = socket
            }
        }
    }

    private fun logFrame(parsed: VolcProtocol.ParsedFrame) {
        val len = parsed.text?.length ?: -1
        val line =
            "← 帧 type=0x${parsed.msgType.toString(16)} flags=0x${parsed.flags.toString(16)} " +
                "seq=${parsed.seq} last=${parsed.isLast} len=$len 停止后=${elapsedSinceStop()}ms " +
                "keys=${parsed.resultKeys}"
        if (parsed.isLast || parsed.msgType == VolcProtocol.MSG_SERVER_ERROR) {
            Log.i(TAG, line)
        } else {
            Log.d(TAG, line)
        }
    }

    private fun logFinalVsPreview(
        finalText: String,
        keys: List<String>,
    ) {
        val prev = lastPartial
        val n = minOf(prev.length, finalText.length)
        var i = 0
        while (i < n && prev[i] == finalText[i]) i++
        val same = i == n && prev.length == finalText.length
        val verdict = if (same) "与预览逐字相同（二遍没改任何字）" else "与预览不同，首个不同在第 ${i + 1} 个字"
        Log.i(
            TAG,
            "终稿 vs 最后一遍预览：same=$same 终稿=${finalText.length}字 预览=${prev.length}字 $verdict keys=$keys",
        )
    }

    private fun elapsedSinceStop(): Long = if (stopAt > 0) System.currentTimeMillis() - stopAt else -1L

    /**
     * 送一帧 PCM（16kHz / 16bit / 单声道）。
     *
     * @return 真正送进发送队列或预缓冲返回 true；达到字节背压上限返回 false，
     *         上层应保留游标稍后再送，不丢帧。若底层连接已断，主动回调 [Listener.onError]。
     */
    fun feed(pcm: ByteArray): Boolean {
        var notifyBroken = false
        val ok =
            synchronized(lock) {
                if (closed) return false
                if (!audioReady) {
                    prebuffer.addLast(pcm)
                    if (prebuffer.size > MAX_PREBUFFER_CHUNKS) prebuffer.removeFirst()
                    return true
                }
                when (sendAudioLocked(pcm)) {
                    SendOutcome.Sent -> true
                    SendOutcome.Backpressure -> false
                    SendOutcome.Broken -> {
                        closed = true
                        notifyBroken = true
                        false
                    }
                }
            }
        if (notifyBroken) listener.onError("连接已断开")
        return ok
    }

    private fun sendAudioLocked(pcm: ByteArray): SendOutcome {
        val socket = ws ?: return SendOutcome.Broken
        if (closed) return SendOutcome.Broken
        if (socket.queueSize() > MAX_QUEUED_BYTES) return SendOutcome.Backpressure
        val payload = VolcProtocol.gzip(pcm)
        val frame =
            VolcProtocol.buildFrame(
                VolcProtocol.MSG_AUDIO_ONLY,
                seq,
                0x0,
                VolcProtocol.COMPRESSION_GZIP,
                payload,
            )
        val sent =
            try {
                socket.send(frame.toByteString())
            } catch (e: Exception) {
                Log.w(TAG, "发送音频帧失败：${e.message}")
                false
            }
        if (!sent) return SendOutcome.Broken
        seq += 1
        return SendOutcome.Sent
    }

    /** OkHttp 发送队列里当前积压的字节数（bytes），上层据此控速背压。 */
    fun queuedBytes(): Long = synchronized(lock) { ws?.queueSize() ?: 0L }

    private fun flushPrebufferLocked(): SendOutcome {
        while (prebuffer.isNotEmpty()) {
            val chunk = prebuffer.first()
            when (val res = sendAudioLocked(chunk)) {
                SendOutcome.Sent -> prebuffer.removeFirst()
                SendOutcome.Backpressure -> return SendOutcome.Backpressure
                SendOutcome.Broken -> return SendOutcome.Broken
            }
        }
        return SendOutcome.Sent
    }

    /** 发结束包（负包），服务端随后给出二遍终稿。 */
    fun stop() {
        var notifyBroken = false
        synchronized(lock) {
            if (closed) return
            stopAt = System.currentTimeMillis()
            if (!audioReady) {
                Log.i(TAG, "停止：连接还没就绪，等 onOpen 再发末包")
                stopPending = true
                return
            }
            if (!sendLastFrameLocked()) {
                closed = true
                notifyBroken = true
            }
        }
        if (notifyBroken) listener.onError("发送结束帧失败")
    }

    private fun sendLastFrameLocked(): Boolean {
        val socket = ws ?: return false
        if (closed) return false
        if (flushPrebufferLocked() == SendOutcome.Broken) return false
        val payload = VolcProtocol.gzip(ByteArray(0))
        val frame =
            VolcProtocol.buildFrame(
                VolcProtocol.MSG_AUDIO_ONLY,
                -seq,
                0x0,
                VolcProtocol.COMPRESSION_GZIP,
                payload,
            )
        val sent =
            runCatching { socket.send(frame.toByteString()) }
                .onFailure { Log.w(TAG, "发末包失败：${it.message}") }
                .getOrDefault(false)
        if (sent) {
            Log.i(TAG, "已发末包 seq=-$seq，等二遍终稿")
        }
        return sent
    }

    fun cancel() {
        val socket =
            synchronized(lock) {
                closed = true
                audioReady = false
                stopPending = false
                prebuffer.clear()
                val s = ws
                ws = null
                s
            }
        runCatching { socket?.cancel() }
    }
}
