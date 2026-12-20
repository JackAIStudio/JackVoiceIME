/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

/**
 * 云端弱网缓冲、重连追赶与停录兜底的纯逻辑策略。
 *
 * 刻意不碰 Android API，方便通过 JVM 单元测试锁死高铁/隧道弱网下的全部边界：
 * - 录音中途断网后的指数退避节奏；
 * - 停录时还有缓冲音频未上传完时的动态超时预算；
 * - 什么情况下才能用一遍流式结果兜底（绝不能把中途断流的前半截残文当成完整终稿上屏）。
 */
internal object CloudStreamPolicy {
    /** 每次送流切片大小：100ms 16kHz/16bit/mono PCM。 */
    const val CHUNK_BYTES = 3_200

    /**
     * 发送窗口字节上限（64 KB，约 20~35 帧 gzip 压缩音频在途流水线）。
     *
     * 既能在弱网高 RTT 下跑满吞吐，又不会让 OkHttp 发送队列无限膨胀。
     */
    const val SEND_WINDOW_BYTES = 64 * 1024L

    /** 追赶模式每一拍最多连续塞多少块（受 [SEND_WINDOW_BYTES] 背压控制）。 */
    const val CATCHUP_BURST_CHUNKS = 4

    /** 发送泵节拍。 */
    const val PUMP_INTERVAL_MS = 10L

    /** 单次建连握手看门狗（秒级发现卡死 DNS/TLS）。 */
    const val OPEN_TIMEOUT_MS = 10_000L

    /** 上传阶段连续这么久没有任何进展，判为弱网停滞。 */
    const val STALL_TIMEOUT_MS = 8_000L

    /** 音频全部送完并发出末包后，等云端二遍终稿的上限（弱网下 3s 太紧，给足 6s）。 */
    const val FINAL_WAIT_AFTER_EOS_MS = 6_000L

    /** 历史/离线整段重识别时的最短总超时。 */
    const val RETRANSCRIBE_MIN_TIMEOUT_MS = 60_000L

    /**
     * 录音中途云端连接断开后的重连退避（毫秒）。
     *
     * 高铁进出短隧道或基站切换通常在 2~6 秒内恢复：前两次积极试探，
     * 持续在长隧道里时退避到 8 秒，避免无意义空耗电；一旦系统网络回调
     * 报告网络恢复，可提前打断等待立即重试（仍受最小防抖约束）。
     */
    fun reconnectDelayMs(attempt: Int): Long =
        when {
            attempt <= 0 -> 1_500L
            attempt == 1 -> 3_000L
            attempt == 2 -> 5_000L
            else -> 8_000L
        }

    /**
     * 停止录音后，如果还有缓冲音频尚未追平上传，给足动态超时预算。
     *
     * 按 16kHz/16bit/mono = 32,000 B/s 计算剩余音频秒数；
     * 弱网下按约 3x~4x 实时追赶速率估算，外加建连与二遍终稿余量。
     */
    fun stopUploadTimeoutMs(remainingBytes: Long): Long {
        if (remainingBytes <= 0L) return FINAL_WAIT_AFTER_EOS_MS
        val remainingAudioMs = remainingBytes * 1000L / VoiceAudio.BYTES_PER_SECOND
        // 剩余音频上传余量（约 0.5x 音频时长）+ 建连与终稿余量 10s，钳制在 [12s, 45s]
        val budget = remainingAudioMs / 2L + 10_000L
        return budget.coerceIn(12_000L, 45_000L)
    }

    /** 历史整段云端重转写的总超时预算：长录音按时长放宽。 */
    fun retranscribeTimeoutMs(durationMs: Long): Long {
        val scaled = durationMs.coerceAtLeast(0L) / 2L + 30_000L
        return scaled.coerceAtLeast(RETRANSCRIBE_MIN_TIMEOUT_MS)
    }

    /**
     * 停录超时 / 提前交卷时，能不能拿手上的一遍流式结果当终稿上屏？
     *
     * **红线**：只有当前连接从头到尾健康、且已经把整段录音完整送完（含末包），
     * 手上这份流式结果才代表整句话。如果中途断过网、还没追平上传，绝不能把
     * 前半段残缺的字当成 `Completed` 上屏——那样会静默丢掉后半段话。
     */
    fun canUsePartialFallback(
        streamHealthy: Boolean,
        allAudioSent: Boolean,
        partialText: String,
    ): Boolean = streamHealthy && allAudioSent && partialText.isNotBlank()

    /**
     * 计算停录补传/重转写进度（0f..1f）。
     *
     * 上传占 0.0..0.92，发完末包等二遍终稿显示 0.95。
     */
    fun uploadProgress(
        sentBytes: Long,
        totalBytes: Long,
        eosSent: Boolean,
    ): Float {
        if (totalBytes <= 0L) return if (eosSent) 0.95f else 0f
        if (eosSent) return 0.95f
        val ratio = (sentBytes.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f)
        return (ratio * 0.92f).coerceIn(0f, 0.92f)
    }
}
