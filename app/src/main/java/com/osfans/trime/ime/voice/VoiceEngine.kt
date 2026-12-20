/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.osfans.trime.util.appContext
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 录音 + 识别。**必须由 [VoiceCaptureService] 在 `startForeground()` 之后启动。**
 *
 * ## 录音永远先落盘，云端按偏移缓冲追赶
 *
 * 1. 每一块 100ms PCM 永远先写进本地 `.wav.part`（[VoiceAudio.Writer]）。
 *    这个文件本身就是**无限容量、零额外堆内存占用的本地音频缓冲区**。
 * 2. 云端流式识别不再把录音帧直接往 WebSocket 里裸塞，而是维护一个单调字节游标
 *    [cloudSentOffset]：
 *    - 网络通畅时，音频一写盘就立即送出，延迟与直发无异；
 *    - 网络高延迟/丢包时，受 [CloudStreamPolicy.SEND_WINDOW_BYTES] 背压控制暂缓推帧，
 *      **绝不静默丢帧**；
 *    - 高铁/隧道断网或开录时无网，录音照常进行，自动挂载系统网络监听 + 指数退避重连；
 *      一旦信号恢复建连成功，游标归零从第 0 字节快进追赶上传全部已缓冲音频，
 *      追平后无缝回到实时流式识别，界面自动恢复出字；
 *    - 停止录音时，若刚恢复网络则立刻补传完整 WAV；若仍彻底无网，则优雅收尾保存为
 *      `NoNetwork`，交由 [VoiceAutoRetryManager] 在联网后自动补转写。
 * 3. **红线：绝不拿断流前半截残文冒充终稿上屏**。中途连接一旦断开，立即清空流式缓存，
 *    只有健康连接把整段录音完整送完后的一遍结果或二遍终稿，才允许落成 `Completed`。
 */
object VoiceEngine {
    interface Listener {
        fun onPartial(text: String)

        fun onFinal(text: String)

        fun onError(message: String)

        /** 实时音量（0..1）。静音必须是 0，波形靠它驱动，没声音就不该动。 */
        fun onLevel(level: Float)

        /**
         * 这一轮没转出文字，但**录音已经留在本地**了。
         *
         * @param entryId 历史里那条记录，界面可以直接拿它去重识别或排入联网自动补传
         * @param message 面向用户的简短说明
         * @param autoRetryEligible 是否适合在网络恢复后自动补转写（云端网络失败时为 true）
         */
        fun onRetryable(
            entryId: String,
            message: String,
            autoRetryEligible: Boolean = false,
        ) {}

        /**
         * 识别这条线断了（断网 / 连接被掐），**但录音还在继续本地缓冲**。
         */
        fun onAsrDegraded(message: String) {}

        /**
         * 录音中途网络恢复并已重新连上云端识别，正在追赶上传本地缓冲音频。
         */
        fun onAsrRecovered() {}

        /**
         * 停录后正在把缓冲音频追赶上传到云端的进度（0..1）；正常实时收尾时为 0。
         */
        fun onUploadProgress(progress: Float) {}

        /** 麦克风拿不到（被别的应用占了 / 权限没了 / 系统关了），录音继续。 */
        fun onMicBlocked(reason: MicStatus.Reason) {}

        /** 麦克风又能收到声音了，把 [onMicBlocked] 那条提示撤掉。 */
        fun onMicRecovered() {}
    }

    /** 一轮听写的来路。决定界面上该说「正在听」还是「先录着」。 */
    enum class Mode {
        /** 连上了识别服务，边说边出字。 */
        Online,

        /** 没有网，或者连接中途断了：**本地缓冲录音**，网络一恢复就自动追赶上传。 */
        Offline,

        /** 本地模型在跑，边说边出字；跟网络无关。 */
        Local,
    }

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var listener: Listener? = null

    private var recorder: VoiceRecorder? = null
    private var asr: VolcAsrClient? = null
    private var localAsr: LocalAsrClient? = null

    /** 这一轮实际用的引擎。云端/本地只在开始录音时决定，中途不切。 */
    @Volatile
    var engine: AsrEngine = AsrEngine.Cloud
        private set

    /** 本轮音频的落盘器。null 表示这一轮存不下来（目录不可写等），退回内存兜底。 */
    @Volatile
    private var audio: VoiceAudio.Writer? = null

    /** 仅当磁盘写盘失败（audio == null）时的内存缓冲兜底，上限 10MB。 */
    private val fallbackLock = Any()
    private var fallbackPcm: ByteArrayOutputStream? = null

    private val result = StringBuilder()
    private val stopped = AtomicBoolean(true)

    @Volatile
    private var startedAt = 0L

    val startedAtMillis: Long get() = startedAt

    private var stopAt = 0L
    private var entryId: String = ""
    private var stoppedArtifact: VoiceAudio.Artifact? = null

    @Volatile
    private var stoppedAudioFile: File? = null

    @Volatile
    private var asrError: String? = null

    @Volatile
    var mode: Mode = Mode.Online
        private set

    @Volatile
    var isRecording = false
        private set

    @Volatile
    var isWaitingFinal = false
        private set

    /** 停录后若仍在把缓冲音频补传到云端，这里反映上传进度（0..1）；普通场景为 0。 */
    @Volatile
    var uploadProgress: Float = 0f
        private set

    /** 当前是否正处于「停录后补传缓冲音频」阶段。 */
    @Volatile
    var isCatchingUpUpload: Boolean = false
        private set

    // ── 云端偏移缓冲与自动重连状态（全部只在 main 线程读写）──────────────────

    /** 递增会话代数：屏蔽旧连接异步迟到的 onOpen/onPartial/onError/onClosed。 */
    private var cloudGen = 0L
    private var cloudConfig: VolcAsrClient.Config? = null
    private var cloudSentOffset = 0L
    private var cloudEosSent = false
    private var cloudStreamHealthy = false
    private var cloudLastProgressAtMs = 0L
    private var cloudReconnectAttempt = 0
    private var cloudLastReconnectTriggerAtMs = 0L
    private var cloudStopRetryUsed = false
    private var cloudAuthFailed = false
    private var cloudNetworkObserver: AutoCloseable? = null
    private val cloudPumpPending = AtomicBoolean(false)

    private val cloudPumpTask =
        Runnable {
            cloudPumpPending.set(false)
            pumpCloud()
        }

    private val cloudOpenTimeoutTask =
        Runnable {
            if (stopped.get() || engine != AsrEngine.Cloud) return@Runnable
            val c = asr ?: return@Runnable
            if (c.isReady) return@Runnable
            onCloudBroken("连接识别服务超时")
        }

    private val cloudReconnectTask =
        Runnable {
            if (stopped.get() || engine != AsrEngine.Cloud || !isRecording) return@Runnable
            if (asr != null || cloudAuthFailed) return@Runnable
            tryReconnectCloud(fromNetworkEvent = false)
        }

    private val cloudFinalTimeoutTask =
        Runnable {
            if (stopped.get()) return@Runnable
            finish(fromTimeout = true)
        }

    private val localFinalTimeoutTask =
        Runnable {
            if (stopped.get()) return@Runnable
            finish(fromTimeout = true)
        }

    fun setListener(value: Listener?) {
        listener = value
    }

    val currentEntryId: String get() = entryId

    @Volatile
    var failedEntryId: String = ""
        private set

    @Volatile
    var lastCompletedEntryId: String = ""
        private set

    @Volatile
    var lastCompletedDurationMs: Long = 0L
        private set

    val hasAudio: Boolean get() = audio != null || entryId.isNotEmpty()

    fun canStartCapture(ctx: Context): Boolean {
        if (isRecording || isWaitingFinal) return false
        val probe = MicStatus.probeBeforeStart(ctx).reason
        if (probe == MicStatus.Reason.PermissionDenied || probe == MicStatus.Reason.MicMuted) return false
        return when (VoicePrefs.engine(ctx)) {
            AsrEngine.Cloud -> VoicePrefs.apiKey(ctx).isNotBlank()
            AsrEngine.Local -> LocalModelManager.isReady(ctx)
        }
    }

    fun startRecording(ctx: Context): Boolean {
        if (isRecording) return false
        val selected = VoicePrefs.engine(ctx)
        val key = VoicePrefs.apiKey(ctx)
        if (selected == AsrEngine.Cloud && key.isBlank()) {
            post { listener?.onError("请先在设置里填语音 API Key") }
            return false
        }
        if (selected == AsrEngine.Local && !LocalModelManager.isReady(ctx)) {
            post { listener?.onError("本地模型还没下载好，先在键盘上点「本地」下载") }
            return false
        }
        if (selected == AsrEngine.Local) LocalAsrEngine.preload(LocalModelManager.modelDir(ctx))

        resetRoundState(selected)

        entryId =
            runCatching { VoiceHistory.begin(ctx) }
                .onFailure { Timber.w(it, "建听写记录失败") }
                .getOrDefault("")
        audio =
            entryId
                .takeIf { it.isNotEmpty() }
                ?.let { VoiceAudio.create(ctx, it) }
        if (audio == null && selected == AsrEngine.Cloud) {
            synchronized(fallbackLock) { fallbackPcm = ByteArrayOutputStream() }
        }

        val online = VoiceNetwork.isOnline(ctx)
        mode =
            when {
                selected == AsrEngine.Local -> Mode.Local
                online -> Mode.Online
                else -> Mode.Offline
            }

        if (selected == AsrEngine.Local) {
            Log.i(TAG, "本地识别：${LocalModelManager.modelDir(ctx).absolutePath}")
            val local =
                LocalAsrClient(
                    LocalModelManager.modelDir(ctx),
                    object : LocalAsrClient.Listener {
                        override fun onPartial(text: String) = handlePartial(text)

                        override fun onFinal(text: String) {
                            Log.i(TAG, "本地终稿到达：${text.length} 字，停止后 ${elapsedSinceStop()}ms")
                            handleFinal(text)
                        }

                        override fun onError(message: String) {
                            post { onLocalBroken("本地识别中断：$message") }
                        }
                    },
                )
            localAsr = local
            local.start()
        } else {
            cloudConfig =
                VolcAsrClient.Config(
                    apiKey = key,
                    resourceId = VoicePrefs.resourceId(ctx),
                    hotwords = if (VoicePrefs.hotwordsEnabled(ctx)) VoiceDictionary.hotwords(ctx) else emptyList(),
                    boostingTableId = if (VoicePrefs.hotwordsEnabled(ctx)) VoicePrefs.boostingTableId(ctx) else "",
                )
            if (online) {
                connectCloud()
            } else {
                Log.i(TAG, "当前没有网络：先本地缓冲录音，网络恢复自动追赶上传")
                asrError = "网络没连上"
            }
        }

        val rec =
            VoiceRecorder(
                appContext = ctx.applicationContext,
                onChunk = { chunk ->
                    val writer = audio
                    if (writer != null) {
                        writer.write(chunk)
                    } else if (selected == AsrEngine.Cloud) {
                        appendFallbackPcm(chunk)
                    }
                    if (selected == AsrEngine.Local) {
                        localAsr?.feed(chunk)
                    } else {
                        scheduleCloudPump()
                    }
                },
                onError = { finishWithError(it) },
                onLevel = { level -> post { listener?.onLevel(level) } },
                onMicBlocked = { reason -> post { listener?.onMicBlocked(reason) } },
                onMicRecovered = { post { listener?.onMicRecovered() } },
            )
        if (!rec.start()) {
            teardownCloud()
            localAsr?.cancel()
            localAsr = null
            audio?.finish()
            audio = null
            entryId
                .takeIf { it.isNotEmpty() }
                ?.let { id ->
                    runCatching {
                        VoiceHistory.markFailed(
                            ctx,
                            id,
                            VoiceHistory.Status.Failed,
                            "麦克风没起来，这段话没录上",
                        )
                    }
                    failedEntryId = id
                }
            entryId = ""
            stopped.set(true)
            post { listener?.onError("麦克风启动失败") }
            return false
        }
        recorder = rec
        isRecording = true
        startedAt = System.currentTimeMillis()
        if (selected == AsrEngine.Cloud && !online) {
            armCloudReconnect(ctx)
        }
        return true
    }

    private fun resetRoundState(selected: AsrEngine) {
        main.removeCallbacksAndMessages(null)
        teardownCloud()
        result.setLength(0)
        stopped.set(false)
        isWaitingFinal = false
        stoppedArtifact = null
        stoppedAudioFile = null
        failedEntryId = ""
        lastCompletedEntryId = ""
        lastCompletedDurationMs = 0L
        asrError = null
        uploadProgress = 0f
        isCatchingUpUpload = false
        engine = selected
        cloudConfig = null
        cloudSentOffset = 0L
        cloudEosSent = false
        cloudStreamHealthy = false
        cloudLastProgressAtMs = 0L
        cloudReconnectAttempt = 0
        cloudLastReconnectTriggerAtMs = 0L
        cloudStopRetryUsed = false
        cloudAuthFailed = false
        cloudPumpPending.set(false)
        synchronized(fallbackLock) { fallbackPcm = null }
    }

    // ── 云端连接、缓冲发送泵与录音中途自动重连 ─────────────────────────────

    private fun connectCloud() {
        val cfg = cloudConfig ?: return
        if (stopped.get() || cloudAuthFailed) return

        // 每次建连都是全新火山会话：发送游标归零，从头补传完整录音，绝不漏断网期间的音频。
        closeCurrentCloudClientOnly()
        cloudGen += 1
        val myGen = cloudGen
        cloudSentOffset = 0L
        cloudEosSent = false
        cloudStreamHealthy = false
        cloudLastProgressAtMs = SystemClock.elapsedRealtime()
        main.removeCallbacks(cloudOpenTimeoutTask)
        main.removeCallbacks(cloudReconnectTask)

        val client =
            VolcAsrClient(
                cfg,
                object : VolcAsrClient.Listener {
                    override fun onOpen() {
                        post {
                            if (myGen != cloudGen || stopped.get()) return@post
                            main.removeCallbacks(cloudOpenTimeoutTask)
                            disarmCloudNetworkObserver()
                            cloudStreamHealthy = true
                            cloudReconnectAttempt = 0
                            cloudLastProgressAtMs = SystemClock.elapsedRealtime()
                            val wasOffline = mode == Mode.Offline || asrError != null
                            asrError = null
                            mode = Mode.Online
                            if (wasOffline) {
                                Log.i(TAG, "云端连接恢复，开始从本地缓冲追赶上传（已录 ${totalAvailablePcmBytes()}B）")
                                listener?.onAsrRecovered()
                            }
                            pumpCloud()
                        }
                    }

                    override fun onPartial(text: String) {
                        post {
                            if (myGen != cloudGen || stopped.get()) return@post
                            handlePartial(text)
                        }
                    }

                    override fun onFinal(text: String) {
                        post {
                            if (myGen != cloudGen || stopped.get()) return@post
                            Log.i(TAG, "服务端终稿到达：${text.length} 字，停止后 ${elapsedSinceStop()}ms")
                            handleFinal(text)
                        }
                    }

                    override fun onError(message: String) {
                        post {
                            if (myGen != cloudGen || stopped.get()) return@post
                            onCloudBroken(message)
                        }
                    }

                    override fun onClosed() {
                        post {
                            if (myGen != cloudGen || stopped.get()) return@post
                            onCloudBroken("连接被对端关闭")
                        }
                    }
                },
            )
        asr = client
        client.start()
        main.postDelayed(cloudOpenTimeoutTask, CloudStreamPolicy.OPEN_TIMEOUT_MS)
    }

    private fun scheduleCloudPump() {
        if (stopped.get() || engine != AsrEngine.Cloud) return
        if (cloudPumpPending.compareAndSet(false, true)) {
            main.post(cloudPumpTask)
        }
    }

    /**
     * 云端音频发送泵（仅在 main 线程运行）。
     *
     * 无论是实时录音还是断网恢复后的快进追赶、停录后的收尾补传，全部统一走这一条偏移游标泵：
     * 只要 `cloudSentOffset < totalAvailablePcmBytes()` 且发送队列低于字节背压窗口，
     * 就连续取出 3200B 切片送入 WebSocket；没送完就 10ms 后继续下一拍。
     */
    private fun pumpCloud() {
        if (stopped.get() || engine != AsrEngine.Cloud || cloudEosSent) return
        val client = asr ?: return
        if (!client.isReady) return

        val totalBytes = totalAvailablePcmBytes()
        var progressed = false
        var burst = 0
        while (
            !stopped.get() &&
            cloudSentOffset < totalBytes &&
            burst < CloudStreamPolicy.CATCHUP_BURST_CHUNKS &&
            client.queuedBytes() <= CloudStreamPolicy.SEND_WINDOW_BYTES
        ) {
            val slice = readAvailablePcmSlice(cloudSentOffset, CloudStreamPolicy.CHUNK_BYTES) ?: break
            if (slice.isEmpty()) break
            if (!client.feed(slice)) break
            cloudSentOffset += slice.size
            progressed = true
            burst++
        }

        if (stopped.get() || asr !== client) return

        val now = SystemClock.elapsedRealtime()
        if (progressed) {
            cloudLastProgressAtMs = now
        }

        val pendingBytes = totalAvailablePcmBytes() - cloudSentOffset

        // 停录后如果还在补传剩余缓冲，向 UI 报告上传进度（短录音一次性送完时不打扰 UI）。
        if (isWaitingFinal && (isCatchingUpUpload || pendingBytes > CloudStreamPolicy.CHUNK_BYTES * 4)) {
            isCatchingUpUpload = true
            updateUploadProgress(CloudStreamPolicy.uploadProgress(cloudSentOffset, totalBytes, eosSent = false))
        }

        if (isWaitingFinal && pendingBytes <= 0L) {
            // 整段录音已 100% 送完：发末包，切到「等二遍终稿」看门狗。
            cloudEosSent = true
            if (isCatchingUpUpload) {
                updateUploadProgress(0.95f)
            }
            client.stop()
            main.removeCallbacks(cloudFinalTimeoutTask)
            main.postDelayed(cloudFinalTimeoutTask, CloudStreamPolicy.FINAL_WAIT_AFTER_EOS_MS)
            return
        }

        if (pendingBytes > 0L) {
            // 弱网停滞探测：连续 8 秒连 1 块都发不出去，视为当前连接已卡死，走断流重连。
            if (now - cloudLastProgressAtMs > CloudStreamPolicy.STALL_TIMEOUT_MS) {
                Log.w(TAG, "云端发送持续停滞（已积压 ${pendingBytes}B），主动切换重连")
                onCloudBroken("网络发送超时")
                return
            }
            if (cloudPumpPending.compareAndSet(false, true)) {
                main.postDelayed(cloudPumpTask, CloudStreamPolicy.PUMP_INTERVAL_MS)
            }
        }
    }

    /**
     * 云端识别线断开：**绝不停麦克风，也绝不保留残缺的前半截流式文字**。
     *
     * - 录音中：立刻挂系统网络监听 + 指数退避，只要信号恢复就新建连接从 0 秒追赶上传；
     * - 停录等待中：若尚未补救过且此刻有网，立刻拿完整 WAV 补传 1 次；否则直接优雅落盘入自动队列。
     */
    private fun onCloudBroken(message: String) {
        if (stopped.get()) return
        Timber.w("云端识别连接断开（recording=$isRecording waitingFinal=$isWaitingFinal）：$message")

        val isAuth = VoiceFailure.isAuth(message)
        if (isAuth) cloudAuthFailed = true

        // 关键红线：一旦断流，清空半截流式结果！
        // 唯独「已经全部送完末包、仅仅在等二遍终稿时服务端关闭连接」的边缘情况，
        // 若手里已有完整的一遍结果，允许直接收尾交卷而不白丢字。
        val hadCompletePartial =
            isWaitingFinal &&
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = cloudStreamHealthy,
                    allAudioSent = cloudEosSent,
                    partialText = result.toString(),
                )
        if (hadCompletePartial) {
            Log.i(TAG, "末包已送完后连接断开，使用完整一遍结果收尾（${result.length} 字）")
            finish(fromTimeout = true)
            return
        }

        closeCurrentCloudClientOnly()
        cloudSentOffset = 0L
        cloudEosSent = false
        cloudStreamHealthy = false
        result.setLength(0)
        asrError = message
        mode = Mode.Offline

        if (isRecording) {
            // 录音照旧：告诉 UI 正在本地缓冲，并在后台监听网络恢复随时重连追赶。
            post {
                listener?.onPartial("")
                listener?.onAsrDegraded(message)
            }
            if (!isAuth) {
                armCloudReconnect(appContext)
            }
            return
        }

        if (isWaitingFinal) {
            // 已经停录了：如果还没用过停录补救、非鉴权错且此刻其实有网，拿完整 WAV 再冲一次。
            if (!isAuth && !cloudStopRetryUsed && VoiceNetwork.isOnline(appContext) && totalAvailablePcmBytes() > 0L) {
                cloudStopRetryUsed = true
                isCatchingUpUpload = true
                updateUploadProgress(0.05f)
                val budget = CloudStreamPolicy.stopUploadTimeoutMs(totalAvailablePcmBytes())
                Log.i(TAG, "停录后连接断开但当前有网，用完整录音自动补传 1 次（预算 ${budget}ms）")
                main.removeCallbacks(cloudFinalTimeoutTask)
                main.postDelayed(cloudFinalTimeoutTask, budget)
                connectCloud()
                return
            }
            // 真没网或已补救过：不等了，立刻优雅落盘，交给联网自动补传队列！
            Log.i(TAG, "停录后无法连上云端，直接落盘等待联网自动补传：$message")
            finish(fromTimeout = true)
        }
    }

    private fun armCloudReconnect(ctx: Context) {
        if (stopped.get() || !isRecording || cloudAuthFailed) return
        if (cloudNetworkObserver == null) {
            cloudNetworkObserver =
                VoiceNetwork.observeAvailable(ctx) {
                    post {
                        if (!stopped.get() && isRecording && asr == null && !cloudAuthFailed) {
                            tryReconnectCloud(fromNetworkEvent = true)
                        }
                    }
                }
        }
        val delayMs = CloudStreamPolicy.reconnectDelayMs(cloudReconnectAttempt)
        main.removeCallbacks(cloudReconnectTask)
        main.postDelayed(cloudReconnectTask, delayMs)
    }

    private fun tryReconnectCloud(fromNetworkEvent: Boolean) {
        if (stopped.get() || !isRecording || asr != null || cloudAuthFailed) return
        val now = SystemClock.elapsedRealtime()
        if (fromNetworkEvent && now - cloudLastReconnectTriggerAtMs < NETWORK_RECONNECT_DEBOUNCE_MS) {
            return
        }
        if (!VoiceNetwork.isOnline(appContext)) {
            val nextDelay = CloudStreamPolicy.reconnectDelayMs(cloudReconnectAttempt)
            main.removeCallbacks(cloudReconnectTask)
            main.postDelayed(cloudReconnectTask, nextDelay)
            return
        }
        cloudLastReconnectTriggerAtMs = now
        cloudReconnectAttempt += 1
        Log.i(TAG, "检测到网络可用，发起第 $cloudReconnectAttempt 次录音中自动重连（fromEvent=$fromNetworkEvent）")
        connectCloud()
    }

    private fun closeCurrentCloudClientOnly() {
        main.removeCallbacks(cloudPumpTask)
        main.removeCallbacks(cloudOpenTimeoutTask)
        cloudPumpPending.set(false)
        val old = asr
        asr = null
        runCatching { old?.cancel() }
    }

    private fun disarmCloudNetworkObserver() {
        val observer = cloudNetworkObserver
        cloudNetworkObserver = null
        runCatching { observer?.close() }
    }

    private fun teardownCloud() {
        cloudGen += 1
        main.removeCallbacks(cloudReconnectTask)
        main.removeCallbacks(cloudFinalTimeoutTask)
        disarmCloudNetworkObserver()
        closeCurrentCloudClientOnly()
    }

    private fun updateUploadProgress(progress: Float) {
        val clamped = progress.coerceIn(0f, 1f)
        if (kotlin.math.abs(clamped - uploadProgress) < 0.01f && clamped < 0.95f) return
        uploadProgress = clamped
        post { listener?.onUploadProgress(clamped) }
    }

    private fun appendFallbackPcm(chunk: ByteArray) {
        synchronized(fallbackLock) {
            val buf = fallbackPcm ?: return
            if (buf.size() + chunk.size <= MAX_FALLBACK_PCM_BYTES) {
                buf.write(chunk)
            }
        }
    }

    private fun totalAvailablePcmBytes(): Long {
        stoppedAudioFile?.let { return VoiceAudio.pcmBytesOf(it) }
        audio?.let { return it.writtenPcmBytes() }
        return synchronized(fallbackLock) { fallbackPcm?.size()?.toLong() ?: 0L }
    }

    private fun readAvailablePcmSlice(
        offset: Long,
        maxBytes: Int,
    ): ByteArray? {
        stoppedAudioFile?.let { return VoiceAudio.readPcmSlice(it, offset, maxBytes) }
        audio?.let { return it.readPcmSlice(offset, maxBytes) }
        return synchronized(fallbackLock) {
            val buf = fallbackPcm ?: return null
            val bytes = buf.toByteArray()
            if (offset < 0L || offset >= bytes.size) return null
            val start = offset.toInt()
            val end = minOf(bytes.size, start + maxBytes)
            bytes.copyOfRange(start, end)
        }
    }

    // ── 本地识别回调与异常 ─────────────────────────────────────────────────

    private fun handlePartial(text: String) {
        result.setLength(0)
        result.append(text)
        post { listener?.onPartial(text) }
    }

    private fun handleFinal(text: String) {
        if (text.isNotEmpty()) {
            result.setLength(0)
            result.append(text)
        }
        finish(fromTimeout = false)
    }

    private fun onLocalBroken(message: String) {
        if (localAsr == null && asrError != null) return
        Timber.w("本地识别中断，录音继续：$message")
        asrError = message
        mode = Mode.Offline
        result.setLength(0)
        val brokenLocal = localAsr
        localAsr = null
        runCatching { brokenLocal?.cancel() }
        post {
            listener?.onPartial("")
            listener?.onAsrDegraded(message)
        }
        if (isWaitingFinal) {
            finish(fromTimeout = true)
        }
    }

    // ── 停止与收尾 ────────────────────────────────────────────────────────

    fun stopRecording() {
        if (!isRecording) return
        isRecording = false
        isWaitingFinal = true
        stopAt = System.currentTimeMillis()
        main.removeCallbacks(cloudReconnectTask)
        disarmCloudNetworkObserver()

        // 收尾录音线程与 WAV 文件：此后全部 PCM 都在 stoppedAudioFile 里，发送泵无缝切换读取。
        runCatching { recorder?.stop() }
        recorder = null
        stoppedArtifact =
            runCatching { audio?.finish() }
                .onFailure { Timber.w(it, "停止录音时写盘失败") }
                .getOrNull()
        audio = null
        stoppedArtifact?.let { artifact ->
            stoppedAudioFile = VoiceAudio.file(appContext, artifact.fileName)
            runCatching { VoiceHistory.attachAudio(appContext, entryId, artifact) }
            Log.i(TAG, "录音已存：${artifact.fileName}（${artifact.durationMs}ms）")
        }
        post { listener?.onLevel(0f) }

        if (engine == AsrEngine.Local) {
            Log.i(TAG, "停止本地录音：等终稿（上限 ${LOCAL_FINAL_TIMEOUT_MS}ms）")
            main.postDelayed(localFinalTimeoutTask, LOCAL_FINAL_TIMEOUT_MS)
            runCatching { localAsr?.stop() }
            if (localAsr == null && asrError != null) {
                finish(fromTimeout = true)
            }
            return
        }

        // 云端收尾三种分支：
        val totalBytes = totalAvailablePcmBytes()
        val activeClient = asr
        when {
            // ① 当前连接健康就绪：把剩余缓冲推完再发末包
            activeClient != null && activeClient.isReady -> {
                val remaining = (totalBytes - cloudSentOffset).coerceAtLeast(0L)
                val budget = CloudStreamPolicy.stopUploadTimeoutMs(remaining)
                Log.i(TAG, "停止云端录音：剩余未传 ${remaining}B，预算 ${budget}ms，当前一遍 ${result.length} 字")
                main.postDelayed(cloudFinalTimeoutTask, budget)
                if (remaining > CloudStreamPolicy.CHUNK_BYTES * 4) {
                    isCatchingUpUpload = true
                    updateUploadProgress(CloudStreamPolicy.uploadProgress(cloudSentOffset, totalBytes, eosSent = false))
                }
                pumpCloud()
            }

            // ② 连接正在握手中：给足追赶上传预算，onOpen 到了就会立刻从 0 送完
            activeClient != null -> {
                val budget = CloudStreamPolicy.stopUploadTimeoutMs(totalBytes)
                Log.i(TAG, "停止云端录音：连接正在握手，等握手后补传 ${totalBytes}B（预算 ${budget}ms）")
                if (mode == Mode.Offline || asrError != null || totalBytes > CloudStreamPolicy.CHUNK_BYTES * 15) {
                    isCatchingUpUpload = true
                    updateUploadProgress(0.05f)
                }
                main.postDelayed(cloudFinalTimeoutTask, budget)
            }

            // ③ 刚才断网/离线，但停录这一刻其实已经有网了：立刻自动补传一次！
            !cloudAuthFailed && !cloudStopRetryUsed && totalBytes > 0L && VoiceNetwork.isOnline(appContext) -> {
                cloudStopRetryUsed = true
                isCatchingUpUpload = true
                updateUploadProgress(0.05f)
                val budget = CloudStreamPolicy.stopUploadTimeoutMs(totalBytes)
                Log.i(TAG, "停录时网络已恢复，自动发起全量补传 ${totalBytes}B（预算 ${budget}ms）")
                main.postDelayed(cloudFinalTimeoutTask, budget)
                connectCloud()
            }

            // ④ 停录时确实没网（或鉴权错 / 没录到音频）：不空等，直接收尾并交给自动补传队列
            else -> {
                Log.i(TAG, "本轮停录时仍无可用连接，直接落盘等待联网自动补传：$asrError")
                finish(fromTimeout = true)
            }
        }
    }

    fun finishNow() {
        if (!isCapturing()) return
        if (isRecording) stopRecording()
        if (!stopped.get()) finish(fromTimeout = true)
    }

    val partialLength: Int get() = result.length

    fun isCapturing(): Boolean = isRecording || isWaitingFinal

    private fun finish(fromTimeout: Boolean) {
        if (!stopped.compareAndSet(false, true)) {
            Log.d(TAG, "重复 finish 被忽略（来自${if (fromTimeout) "超时兜底" else "终稿"}）")
            return
        }
        main.removeCallbacksAndMessages(null)
        val rawCandidate = result.toString()
        val canUseCandidate =
            if (!fromTimeout) {
                true
            } else if (engine == AsrEngine.Local) {
                rawCandidate.isNotBlank()
            } else {
                // 云端超时 / 提前结束时：只有流一直健康且音频已 100% 送完才允许用一遍结果兜底！
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = cloudStreamHealthy,
                    allAudioSent = cloudEosSent,
                    partialText = rawCandidate,
                )
            }
        val raw = if (canUseCandidate) rawCandidate else ""
        val asrFailure = asrError
        val roundEngine = engine
        val authFailed = cloudAuthFailed

        isRecording = false
        isWaitingFinal = false
        isCatchingUpUpload = false
        uploadProgress = 0f
        recorder?.stop()
        recorder = null
        teardownCloud()
        localAsr?.cancel()
        localAsr = null
        result.setLength(0)
        synchronized(fallbackLock) { fallbackPcm = null }
        val artifact = closedArtifact()
        stoppedAudioFile = null

        val text = raw.trim()
        val punctuationMode = VoicePrefs.punctuationMode(appContext)
        val processed = runCatching { PostProcessor.process(text, appContext) }.getOrDefault(text)
        val finalText = runCatching { PunctuationProcessor.apply(processed, punctuationMode) }.getOrDefault(processed)
        val waited = elapsedSinceStop()
        stopAt = 0L
        val duration = if (startedAt > 0) System.currentTimeMillis() - startedAt else artifact?.durationMs ?: 0L
        startedAt = 0L
        if (fromTimeout) {
            Log.w(TAG, "没等到终稿（usable=$canUseCandidate），最终取 ${text.length} 字，停止后 ${waited}ms")
        } else {
            Log.i(TAG, "终稿上屏：${text.length} 字，停止后 ${waited}ms")
        }
        if (finalText != text) {
            Log.i(TAG, "标点处理（${punctuationMode.label}）：${text.length} → ${finalText.length} 字")
        }
        val effectiveError =
            when {
                finalText.isNotEmpty() -> null
                asrFailure != null -> asrFailure
                fromTimeout && roundEngine == AsrEngine.Cloud -> "等待识别结果超时"
                else -> null
            }
        val archivedStatus =
            archive(
                artifact = artifact,
                finalText = finalText,
                durationMs = duration,
                fromTimeout = fromTimeout,
                error = effectiveError,
            )
        post { listener?.onLevel(0f) }
        post { listener?.onUploadProgress(0f) }

        if (finalText.isEmpty() && failedEntryId.isNotEmpty()) {
            val id = failedEntryId
            val autoRetryEligible =
                roundEngine == AsrEngine.Cloud &&
                    !authFailed &&
                    artifact != null &&
                    archivedStatus == VoiceHistory.Status.NoNetwork
            val message =
                when {
                    autoRetryEligible -> "网络不佳，录音已保存，联网后自动转写"
                    asrFailure != null -> "${VoiceFailure.describe(asrFailure)}，录音已保存"
                    fromTimeout -> "没等到识别结果"
                    else -> "没有识别出文字"
                }
            post { listener?.onRetryable(id, message, autoRetryEligible) }
        } else {
            post { listener?.onFinal(finalText) }
        }
    }

    private fun finishWithError(message: String) {
        if (!stopped.compareAndSet(false, true)) return
        main.removeCallbacksAndMessages(null)
        recorder?.stop()
        recorder = null
        teardownCloud()
        localAsr?.cancel()
        localAsr = null
        result.setLength(0)
        synchronized(fallbackLock) { fallbackPcm = null }
        isRecording = false
        isWaitingFinal = false
        isCatchingUpUpload = false
        uploadProgress = 0f
        Log.e(TAG, "录音失败：$message（停止后 ${elapsedSinceStop()}ms）")
        stopAt = 0L
        val artifact = closedArtifact()
        stoppedAudioFile = null
        archive(artifact, "", 0L, fromTimeout = false, error = message)
        post { listener?.onLevel(0f) }
        post { listener?.onUploadProgress(0f) }
        post { listener?.onError(message) }
    }

    private fun archive(
        artifact: VoiceAudio.Artifact?,
        finalText: String,
        durationMs: Long,
        fromTimeout: Boolean,
        error: String? = null,
    ): VoiceHistory.Status {
        val id = entryId
        entryId = ""
        if (id.isEmpty()) return VoiceHistory.Status.Failed
        var resultStatus = VoiceHistory.Status.Failed
        runCatching {
            when {
                finalText.isNotEmpty() -> {
                    if (artifact != null) VoiceHistory.attachAudio(appContext, id, artifact)
                    VoiceHistory.markCompleted(appContext, id, finalText, durationMs)
                    lastCompletedEntryId = id
                    lastCompletedDurationMs = if (durationMs > 0) durationMs else artifact?.durationMs ?: 0L
                    resultStatus = VoiceHistory.Status.Completed
                }

                artifact != null -> {
                    VoiceHistory.attachAudio(appContext, id, artifact)
                    val message =
                        when {
                            error != null -> VoiceFailure.describe(error)
                            fromTimeout -> "没等到识别结果"
                            else -> "没有识别出文字"
                        }
                    val status =
                        when {
                            error != null && VoiceFailure.isNetwork(error) -> VoiceHistory.Status.NoNetwork
                            fromTimeout && engine == AsrEngine.Cloud -> VoiceHistory.Status.NoNetwork
                            else -> VoiceHistory.Status.Failed
                        }
                    VoiceHistory.markFailed(appContext, id, status, message)
                    failedEntryId = id
                    resultStatus = status
                }

                else -> {
                    VoiceHistory.markFailed(
                        appContext,
                        id,
                        VoiceHistory.Status.Failed,
                        if (error != null) VoiceFailure.describe(error) else "录音没能保存，这段没留住",
                    )
                    failedEntryId = id
                    resultStatus = VoiceHistory.Status.Failed
                }
            }
        }.onFailure { Timber.w(it, "写入听写记录失败") }
        return resultStatus
    }

    private fun closedArtifact(): VoiceAudio.Artifact? {
        val pending = audio
        audio = null
        if (pending != null) {
            stoppedArtifact =
                runCatching { pending.finish() }
                    .onFailure { Timber.w(it, "录音收尾失败") }
                    .getOrNull()
        }
        val artifact = stoppedArtifact
        stoppedArtifact = null
        return artifact
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun elapsedSinceStop(): Long = if (stopAt > 0) System.currentTimeMillis() - stopAt else -1L

    private const val TAG = "JackVoice"

    /** 系统网络恢复事件防抖，避免短时间内基站抖动连发重连。 */
    private const val NETWORK_RECONNECT_DEBOUNCE_MS = 1_500L

    /** 写盘失败时内存缓冲兜底上限（约 5 分钟 16kHz PCM）。 */
    private const val MAX_FALLBACK_PCM_BYTES = 10 * 1024 * 1024

    /** 本地没有网络往返，但可能要排完队里最后几块音频；给 5 秒。 */
    private const val LOCAL_FINAL_TIMEOUT_MS = 5_000L
}
