/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import timber.log.Timber
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 把**已经存在本地的那段录音**重新送进识别，补出或重跑文字。
 *
 * 和现场录音共用同一条流式通道（[VolcAsrClient]）与同一套后处理，
 * 所以补出来的字跟当时录的会是同一个结果，不存在「重试反而变差」。
 *
 * ## 弱网与内存优化
 *
 * 1. **按偏移流式读 WAV**：直接用 [RandomAccessFile] 按块（3200B）读取，
 *    不再把整段录音 `readBytes()` 甚至 `toList().chunked()` 装箱成几百 MB 堆对象。
 * 2. **按字节背压控速**：使用 `queuedBytes() <= SEND_WINDOW_BYTES`（64 KB），
 *    彻底修复过去把 OkHttp 字节数误当帧数导致弱网退化为单帧串行的问题。
 * 3. **统一全局状态广播**：无论由历史页、键盘面板还是后台联网自动补传发起，
 *    [StateListener] 都会实时收到 `busyEntryId` 和 `progress`，各界面始终对齐同一事实。
 */
object VoiceTranscriber {
    interface Callback {
        /** 云端上传或本地解码进度（0..1）。 */
        fun onProgress(
            entryId: String,
            progress: Float,
        ) = Unit

        fun onDone(
            entryId: String,
            text: String,
        )

        /** @param retryable 音频还在、多半是网络问题，稍后还能再试 */
        fun onFailed(
            entryId: String,
            message: String,
            retryable: Boolean,
        )
    }

    /** 供历史页等界面实时感知「此刻有没有任务在重转写、进度到哪儿了」。 */
    fun interface StateListener {
        fun onTranscriberStateChanged(
            busyEntryId: String?,
            progress: Float,
        )
    }

    private val main = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val stateListeners = CopyOnWriteArraySet<StateListener>()

    private var job: Job? = null
    private var localJob: LocalJob? = null

    /** 正在重识别的那条记录。界面据此显示「正在重新识别」。 */
    @Volatile
    var busyEntryId: String? = null
        private set

    /** 当前重识别进度 0..1。 */
    @Volatile
    var busyProgress: Float = 0f
        private set

    fun addStateListener(listener: StateListener) {
        stateListeners += listener
        listener.onTranscriberStateChanged(busyEntryId, busyProgress)
    }

    fun removeStateListener(listener: StateListener) {
        stateListeners -= listener
    }

    private fun notifyState(
        entryId: String?,
        progress: Float,
    ) {
        val clamped = if (entryId == null) 0f else progress.coerceIn(0f, 1f)
        busyProgress = clamped
        val emit = {
            stateListeners.forEach { l -> runCatching { l.onTranscriberStateChanged(entryId, clamped) } }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) emit() else main.post(emit)
    }

    fun isBusy(entryId: String? = null): Boolean =
        synchronized(stateLock) {
            val current = job?.entryId ?: localJob?.entryId ?: return false
            entryId == null || current == entryId
        }

    /**
     * 重新识别一条已存录音。
     *
     * @param forceEngine 非空时强制使用指定引擎（例如联网自动补传明确走云端）；
     *                    为 null 时按用户当前偏好 [VoicePrefs.engine] 决定。
     * @return false 表示没跑起来（正在忙 / 没有音频 / 没配 Key），
     *         原因已经通过 [callback] 报出去了。
     */
    fun transcribe(
        ctx: Context,
        entryId: String,
        callback: Callback,
        forceEngine: AsrEngine? = null,
    ): Boolean {
        val alreadyBusyId =
            synchronized(stateLock) {
                job?.entryId ?: localJob?.entryId
            }
        if (alreadyBusyId != null) {
            val busyEntry = runCatching { VoiceHistory.find(ctx, alreadyBusyId) }.getOrNull()
            val at =
                busyEntry?.let {
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(it.atMillis))
                }
            val message =
                if (at != null) {
                    "$at 那条正在重新识别，完成后再点这条"
                } else {
                    "另一条正在重新识别，请稍等"
                }
            callback.onFailed(entryId, message, retryable = true)
            return false
        }
        val entry = VoiceHistory.find(ctx, entryId)
        if (entry == null || !entry.hasAudio) {
            callback.onFailed(entryId, "这条记录没有可用的录音", retryable = false)
            return false
        }
        val audioFile = VoiceAudio.file(ctx, entry.fileName!!)
        if (audioFile == null || !audioFile.isFile || VoiceAudio.pcmBytesOf(audioFile) <= 0L) {
            callback.onFailed(entryId, "录音文件读不出来", retryable = false)
            return false
        }
        val targetEngine = forceEngine ?: VoicePrefs.engine(ctx)
        if (targetEngine == AsrEngine.Local) {
            if (!LocalModelManager.isReady(ctx)) {
                callback.onFailed(entryId, "本地模型还没下载好", retryable = false)
                return false
            }
            val created =
                LocalJob(
                    ctx = ctx.applicationContext,
                    entryId = entryId,
                    audioFile = audioFile,
                    durationMs = entry.durationMs,
                    callback = callback,
                )
            synchronized(stateLock) {
                if (job != null || localJob != null) {
                    callback.onFailed(entryId, "另一条正在重新识别，请稍等", retryable = true)
                    return false
                }
                localJob = created
                busyEntryId = entryId
            }
            notifyState(entryId, 0f)
            created.start()
            return true
        }
        val key = VoicePrefs.apiKey(ctx)
        if (key.isBlank()) {
            callback.onFailed(entryId, "请先在设置里填语音 API Key", retryable = false)
            return false
        }
        if (!VoiceNetwork.isOnline(ctx)) {
            callback.onFailed(entryId, "网络没连上", retryable = true)
            return false
        }
        val created =
            Job(
                ctx = ctx.applicationContext,
                entryId = entryId,
                audioFile = audioFile,
                durationMs = entry.durationMs,
                key = key,
                callback = callback,
            )
        synchronized(stateLock) {
            if (job != null || localJob != null) {
                callback.onFailed(entryId, "另一条正在重新识别，请稍等", retryable = true)
                return false
            }
            job = created
            busyEntryId = entryId
        }
        notifyState(entryId, 0f)
        created.start()
        return true
    }

    /** 用户切走 / 取消：把正在跑的这条收掉。 */
    fun cancel() {
        val currentCloud: Job?
        val currentLocal: LocalJob?
        synchronized(stateLock) {
            currentCloud = job
            currentLocal = localJob
        }
        currentCloud?.abandon("已取消")
        currentLocal?.abandon("已取消")
    }

    private fun clearCloudJob(target: Job) {
        val cleared =
            synchronized(stateLock) {
                if (job === target) {
                    job = null
                    busyEntryId = null
                    true
                } else {
                    false
                }
            }
        if (cleared) notifyState(null, 0f)
    }

    private fun clearLocalJob(target: LocalJob) {
        val cleared =
            synchronized(stateLock) {
                if (localJob === target) {
                    localJob = null
                    busyEntryId = null
                    true
                } else {
                    false
                }
            }
        if (cleared) notifyState(null, 0f)
    }

    /**
     * 一次云端流式回放。按文件偏移读取 PCM，按字节背压发送，绝不整段装箱进堆。
     */
    private class Job(
        private val ctx: Context,
        val entryId: String,
        private val audioFile: File,
        private val durationMs: Long,
        private val key: String,
        private val callback: Callback,
    ) {
        private val totalPcmBytes = VoiceAudio.pcmBytesOf(audioFile)
        private val timeoutMs = CloudStreamPolicy.retranscribeTimeoutMs(durationMs)

        private var reader: RandomAccessFile? = null
        private var sentOffset = 0L
        private var eosSent = false
        private var opened = false

        @Volatile
        private var done = false
        private var client: VolcAsrClient? = null
        private var lastProgressAtMs = 0L
        private var lastReportedProgress = -1f

        private val pumpTask = Runnable { pump() }

        private val timeout =
            Runnable {
                if (done) return@Runnable
                finish()
                callback.onFailed(entryId, "重新识别超时，请稍后再试", retryable = true)
            }

        private val openTimeout =
            Runnable {
                if (done || opened) return@Runnable
                finish()
                callback.onFailed(entryId, "连接识别服务超时，请检查网络", retryable = true)
            }

        private val finalAfterEosTimeout =
            Runnable {
                if (done) return@Runnable
                finish()
                callback.onFailed(entryId, "等待服务端结果超时，请稍后再试", retryable = true)
            }

        fun start() {
            reader =
                runCatching { RandomAccessFile(audioFile, "r") }
                    .onFailure { Timber.w(it, "打开录音文件失败：${audioFile.name}") }
                    .getOrNull()
            if (reader == null || totalPcmBytes <= 0L) {
                finish()
                callback.onFailed(entryId, "录音文件读不出来", retryable = false)
                return
            }

            val c =
                VolcAsrClient(
                    VolcAsrClient.Config(
                        apiKey = key,
                        resourceId = VoicePrefs.resourceId(ctx),
                        hotwords = if (VoicePrefs.hotwordsEnabled(ctx)) VoiceDictionary.hotwords(ctx) else emptyList(),
                        boostingTableId = if (VoicePrefs.hotwordsEnabled(ctx)) VoicePrefs.boostingTableId(ctx) else "",
                    ),
                    object : VolcAsrClient.Listener {
                        override fun onPartial(text: String) = Unit

                        override fun onFinal(text: String) {
                            if (done) return
                            val processed = postProcess(ctx, text)
                            finish()
                            if (processed.isBlank()) {
                                callback.onFailed(entryId, "这段录音里没听到人声", retryable = false)
                            } else {
                                callback.onDone(entryId, processed)
                            }
                        }

                        override fun onError(message: String) {
                            if (done) return
                            Timber.w("重新识别失败 $entryId：$message")
                            finish()
                            callback.onFailed(entryId, message, retryable = !VoiceFailure.isAuth(message))
                        }

                        override fun onClosed() {
                            if (done) return
                            finish()
                            callback.onFailed(entryId, "连接被对端关闭", retryable = true)
                        }

                        override fun onOpen() {
                            if (done || opened) return
                            opened = true
                            lastProgressAtMs = SystemClock.elapsedRealtime()
                            main.removeCallbacks(openTimeout)
                            main.post(pumpTask)
                        }
                    },
                )
            client = c
            c.start()
            main.postDelayed(timeout, timeoutMs)
            main.postDelayed(openTimeout, OPEN_TIMEOUT_MS)
        }

        private fun postProcess(
            context: Context,
            text: String,
        ): String {
            val mode = VoicePrefs.punctuationMode(context)
            val processed = runCatching { PostProcessor.process(text, context) }.getOrDefault(text)
            return runCatching { PunctuationProcessor.apply(processed, mode) }.getOrDefault(processed)
        }

        private fun reportProgress(progress: Float) {
            if (done) return
            val clamped = progress.coerceIn(0f, 1f)
            if (lastReportedProgress >= 0f && clamped - lastReportedProgress < 0.02f && clamped < 0.95f) return
            lastReportedProgress = clamped
            notifyState(entryId, clamped)
            callback.onProgress(entryId, clamped)
        }

        /** 按文件偏移分块推送，受字节发送窗口 [CloudStreamPolicy.SEND_WINDOW_BYTES] 背压控制。 */
        private fun pump() {
            if (done || eosSent) return
            val c = client ?: return
            val raf = reader ?: return
            var progressed = false
            var burst = 0
            while (
                !done &&
                sentOffset < totalPcmBytes &&
                burst < CloudStreamPolicy.CATCHUP_BURST_CHUNKS &&
                c.queuedBytes() <= CloudStreamPolicy.SEND_WINDOW_BYTES
            ) {
                val slice = readSlice(raf, sentOffset, CloudStreamPolicy.CHUNK_BYTES)
                if (slice == null || slice.isEmpty()) break
                if (!c.feed(slice)) break
                sentOffset += slice.size
                progressed = true
                burst++
            }

            if (done) return

            if (sentOffset >= totalPcmBytes) {
                eosSent = true
                reportProgress(0.95f)
                c.stop()
                main.postDelayed(finalAfterEosTimeout, FINAL_AFTER_EOS_TIMEOUT_MS)
                return
            }

            val now = SystemClock.elapsedRealtime()
            if (progressed) {
                lastProgressAtMs = now
                reportProgress(CloudStreamPolicy.uploadProgress(sentOffset, totalPcmBytes, eosSent = false))
            } else if (now - lastProgressAtMs > CloudStreamPolicy.STALL_TIMEOUT_MS) {
                finish()
                callback.onFailed(entryId, "网络较慢，这段录音暂时送不出去", retryable = true)
                return
            }
            main.postDelayed(pumpTask, CloudStreamPolicy.PUMP_INTERVAL_MS)
        }

        private fun readSlice(
            raf: RandomAccessFile,
            offset: Long,
            maxBytes: Int,
        ): ByteArray? {
            val remaining = totalPcmBytes - offset
            if (remaining <= 0L) return null
            val toRead = minOf(maxBytes.toLong(), remaining).toInt()
            return runCatching {
                raf.seek(WAV_HEADER_BYTES + offset)
                val buf = ByteArray(toRead)
                var total = 0
                while (total < toRead) {
                    val n = raf.read(buf, total, toRead - total)
                    if (n <= 0) break
                    total += n
                }
                if (total <= 0) null else if (total == toRead) buf else buf.copyOf(total)
            }.onFailure { Timber.w(it, "回放读取录音切片失败 offset=$offset") }.getOrNull()
        }

        private fun finish() {
            if (done) return
            done = true
            main.removeCallbacks(pumpTask)
            main.removeCallbacks(timeout)
            main.removeCallbacks(openTimeout)
            main.removeCallbacks(finalAfterEosTimeout)
            client?.cancel()
            client = null
            runCatching { reader?.close() }
            reader = null
            clearCloudJob(this)
        }

        fun abandon(reason: String) {
            if (done) return
            finish()
            main.post { callback.onFailed(entryId, reason, retryable = true) }
        }
    }

    /**
     * 本地重识别：读已落盘的 PCM，交给共享的 sherpa recognizer 做一次离线解码。
     */
    private class LocalJob(
        private val ctx: Context,
        val entryId: String,
        private val audioFile: File,
        private val durationMs: Long,
        private val callback: Callback,
    ) {
        @Volatile
        private var done = false
        private val worker = Thread({ run() }, "jackvoice-local-retranscribe")

        /** 按音频时长给足余量：4 分钟录音不能再用固定 30 秒一刀切。 */
        private val timeoutMs = (durationMs * 2 + 15_000L).coerceAtLeast(LOCAL_TIMEOUT_MS)
        private val timeout = Runnable { fail("本地重新识别超时，请稍后再试") }

        fun start() {
            worker.start()
            main.postDelayed(timeout, timeoutMs)
        }

        private fun run() {
            val result =
                runCatching {
                    LocalAsrEngine.transcribe(
                        modelDir = LocalModelManager.modelDir(ctx),
                        pcmFile = audioFile,
                        onProgress = { progress ->
                            if (!done) {
                                notifyState(entryId, progress)
                                main.post { if (!done) callback.onProgress(entryId, progress) }
                            }
                        },
                        isCancelled = { done },
                    )
                }
            main.post {
                if (done) return@post
                done = true
                main.removeCallbacks(timeout)
                clearLocalJob(this)
                result
                    .onSuccess { raw ->
                        val processed = postProcess(ctx, raw)
                        if (processed.isBlank()) {
                            callback.onFailed(entryId, "这段录音里没听到人声", retryable = false)
                        } else {
                            callback.onDone(entryId, processed)
                        }
                    }.onFailure {
                        Timber.w(it, "本地重新识别失败 $entryId")
                        callback.onFailed(entryId, it.message ?: "本地重新识别失败", retryable = true)
                    }
            }
        }

        private fun fail(message: String) {
            if (done) return
            done = true
            main.removeCallbacks(timeout)
            clearLocalJob(this)
            callback.onFailed(entryId, message, retryable = true)
        }

        fun abandon(reason: String) = fail(reason)

        private fun postProcess(
            context: Context,
            text: String,
        ): String {
            val mode = VoicePrefs.punctuationMode(context)
            val processed = runCatching { PostProcessor.process(text, context) }.getOrDefault(text)
            return runCatching { PunctuationProcessor.apply(processed, mode) }.getOrDefault(processed)
        }
    }

    private const val WAV_HEADER_BYTES = 44L

    /** 建连上限：15 秒走不完 TCP + TLS 握手就是连不上。 */
    private const val OPEN_TIMEOUT_MS = 15_000L

    /** 整段音频发完末包后，等服务端返回二遍终稿的上限（长录音二遍计算可能要数秒）。 */
    private const val FINAL_AFTER_EOS_TIMEOUT_MS = 15_000L

    /** 本地重识别的最短看门狗；长录音按 durationMs 放宽。 */
    private const val LOCAL_TIMEOUT_MS = 30_000L
}
