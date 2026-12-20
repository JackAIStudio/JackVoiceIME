/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.osfans.trime.ime.core.TrimeInputMethodService
import timber.log.Timber
import java.util.Collections
import java.util.WeakHashMap

/**
 * 听写会话的三种状态。面板和键盘顶栏都看这一份，不再各记各的。
 *
 * 「没网」不是第四种状态：[VoiceEngine] 会在没网时照样录音，界面仍然显示
 * [Recording]，只是通过 [VoiceSession.asrDegraded] 把提示语换成「先录着」。
 * 状态机只描述**麦克风在干什么**，网络的好坏是它的注脚，不是它的一个分支。
 *
 * 重新识别的预览也不是状态：它走 [VoiceSession.preview]，面板在空闲态上
 * 叠一张卡片，麦克风仍然是 [Idle]——用户随时可以直接再录一条。
 */
enum class VoiceState { Idle, Recording, Thinking }

/**
 * 重新识别出来的文字，等用户决定要不要。
 *
 * **不自动上屏**。重新转写是一条补救路径（当时没网 / 没等到终稿），
 * 不是日常热路径：它可能要等好几秒，结果也可能不是用户想要的。
 * 直接塞进输入框会打断用户已经打的内容，而且没法反悔。
 *
 * 所以流程是：出结果 → 面板上给一张卡片 → 用户点「插入」才落进输入框。
 * 卡片是**只读**的：改字该在输入框里改，在面板上编辑会引入一套
 * 和 Rime 组合输入打架的状态，不值当。
 */
data class VoicePreview(
    val entryId: String,
    val text: String,
)

/**
 * 一轮听写最终落定后的结果快照，供首页实时卡片和全屏实时文字流界面展示。
 *
 * 文字和音频此时已经由 [VoiceEngine] 落进 [VoiceHistory]；[filedAsMemo] 标明这一轮
 * 是否已按规则自动记进待办，界面据此直接显示「已记待办」，避免用户重复点击。
 */
data class VoiceFinalResult(
    val entryId: String,
    val text: String,
    val atMillis: Long,
    val durationMs: Long,
    val origin: VoiceOrigin,
    val stopSource: VoiceStopSource,
    val filedAsMemo: Boolean,
)

/**
 * 听写会话：**与键盘模块无关的常驻服务**。
 *
 * 以前录音、识别、上屏都挂在 [VoiceWindow] 上，切到拼音 / EN 时窗口 detach，
 * `cancel()` 跟着把录音一起掐了——用户点着说话切去拼一个字，回来语音就没了。
 * 现在会话挂在输入法服务上，面板只是它的一个观察者：
 *
 * ```
 * VoiceCaptureService（前台，只为拿麦克风）
 *        └── VoiceEngine（录音 + 豆包流式 + 终稿）
 *              └── VoiceSession（状态 + 上屏 + 待插入队列）  ← 常驻
 *                    ├── VoiceWindow（面板 UI）
 *                    └── KeyboardWindow 顶栏（🎙 变色）
 * ```
 *
 * 上屏策略：语音终稿到达时如果用户**正在拼写**，先把结果排进 [pending]，
 * 等这一轮组合结束（选完候选 / 清空）再插到光标处，不打断手动输入。
 * 键盘收起期间到达的结果同样先存着，下次展开键盘再落。
 *
 * ## 前台服务只有这里开、也只有这里关
 *
 * 以前 `start()` 先拉起 [VoiceCaptureService]、`startRecording()` 失败再立刻
 * `stopService()`，两次调用是异步排队进 AMS 的：谁先到不确定。晚了半步的
 * start 会把服务重新拉起来、`goForeground()` 挂上「正在聆听」，
 * 而这一轮早就结束了，于是通知栏里永远停着「正在聆听」。
 * 现在录音的起、停、取消、异常、输入法销毁**都走 [finishCapture]** 一个出口，
 * 服务跟在会话状态后面走，不再各说各话。
 */
object VoiceSession : VoiceEngine.Listener {
    interface Listener {
        fun onVoiceStateChanged(state: VoiceState)

        /** 流式结果，面板用它做实时预览。 */
        fun onVoicePartial(text: String) {}

        /** 实时音量，面板录音圆用它画波形。 */
        fun onVoiceLevel(level: Float) {}

        /** 一行提示（识别失败 / 结果已就绪等）。 */
        fun onVoiceNotice(text: String) {}

        /** 一轮听写终稿落定（已存历史，落点规则也已执行完毕）。 */
        fun onVoiceFinal(result: VoiceFinalResult) {}
    }

    init {
        // 会话是进程级单例，即使输入法服务尚未绑定（例如刚冷启动直接进 App 首页或点通知栏），
        // 也必须接住引擎回调，否则实时文字、波形和终稿都会静默丢失。
        VoiceEngine.setListener(this)
    }

    private var service: TrimeInputMethodService? = null

    /** 主线程队列：识别回调来自 OkHttp 线程，见 [post]。 */
    private val main = Handler(Looper.getMainLooper())

    /** 「正在重新识别」最多让用户等这么久；到点强制恢复可操作。 */
    private const val RETRY_UI_TIMEOUT_MS = 30_000L

    /** 等麦克风前台服务就绪的上限，见 [startWatchdog]。 */
    private const val START_TIMEOUT_MS = 1_500L

    /**
     * 窗口是短期对象（主题切换会重建 InputView），用弱引用收着：
     * 窗口正常 detach 时会自己摘掉；漏掉的那个也不会把整个窗口钉在内存里。
     */
    private val listeners: MutableSet<Listener> =
        Collections.newSetFromMap(WeakHashMap<Listener, Boolean>())

    @Volatile
    var state: VoiceState = VoiceState.Idle
        private set

    val isBound: Boolean get() = service != null

    /**
     * 这一轮录音是谁开的（应用上下文）。
     *
     * 面板 / 键盘开的和 [service] 是同一个东西；**通知栏开的那一轮键盘往往没展开**，
     * 输入法服务根本不存在，但录音、落盘、复制到剪贴板都只需要一个 Context。
     * 收尾时用它，别再用 `service` 空判断把结果丢掉。
     */
    @Volatile
    private var captureHost: Context? = null

    /**
     * 「已经决定要录，正等前台服务起来」的那一轮。
     *
     * 前台状态是异步拿到的（`startForegroundService` → 服务 `onStartCommand`），
     * 麦克风必须等到那一刻才拿得到。这里存着上下文，等 [onForegroundReady] 来取。
     * 非空 = 有一轮正在等着开录。
     */
    @Volatile
    private var pendingStart: Context? = null

    /** 开录前那次麦克风探测的结果，等 [onForegroundReady] 里给提示用。 */
    private var pendingProbe: MicStatus.Snapshot? = null

    /**
     * 前台服务该不该活着：只有真的在录音 / 等终稿时才算。
     *
     * [VoiceCaptureService] 用它挡掉迟到的启动请求，也用它决定要不要撤通知。
     *
     * **「已经决定要录、正等前台」也算**：从通知栏开录时，服务先起来、
     * 录音随后在 [onForegroundReady] 里才开始，中间那一小段如果不算数，
     * 服务会把自己当成迟到的请求当场收摊，录音就永远起不来。
     */
    fun isCapturing(): Boolean = VoiceEngine.isRecording || VoiceEngine.isWaitingFinal || pendingStart != null

    /**
     * 状态和引擎对不上时，按引擎为准摆正。
     *
     * 什么时候会错开：进程被系统重建（`VoiceEngine` 的静态字段跟着旧进程一起没了，
     * 但通知栏那条卡片的语义、`state` 的残留可能还让人以为在录）、上一轮中途失败、
     * 前台服务被 ROM 掐掉。表现是：点通知第一下什么也没发生（走了「停止」分支），
     * 点第二下才开始录。
     *
     * 这里只做**自愈**，不启动也不停止任何东西——真正的动作由调用方决定。
     */
    fun reconcileIfStale() {
        if (pendingStart != null) return
        if (VoiceEngine.isRecording || VoiceEngine.isWaitingFinal) return
        if (state == VoiceState.Idle && captureHost == null) return
        Timber.w("会话状态残留（state=$state），引擎已空闲，摆正为空闲")
        state = VoiceState.Idle
        lastPartial = ""
        captureHost = null
        pendingProbe = null
        origin = null
        notifyState()
    }

    /** 录音中最后一段流式结果：切回面板时用它把预览恢复出来。 */
    @Volatile
    var lastPartial: String = ""
        private set

    /**
     * 这一轮只录了音、没有识别（没网，或者连接中途断了）。
     *
     * 面板据此把那句「正在聆听」换成「先录着，停下后再识别」：
     * 用户得知道字不会实时出来，而不是对着一个不出字的界面猜。
     */
    @Volatile
    var asrDegraded: Boolean = false
        private set

    /** 断掉的原因（已是可以直接看的措辞）。没断时是空串。 */
    @Volatile
    var asrNotice: String = ""
        private set

    /**
     * 这一轮**拿不到麦克风**的原因；`null` 表示声音正常。
     *
     * 和 [asrDegraded] 并列但不同：那个是「有声音、没字」，这个是
     * 「连声音都没有」。两者可能同时成立（没网 + 麦克风被占），
     * 面板优先显示更致命的那条——没有声音，说什么都没用。
     */
    @Volatile
    var micBlocked: MicStatus.Reason? = null
        private set

    /**
     * 重新识别出来、还没被用户确认的文字。非空时面板会盖一张预览卡片。
     *
     * 只在 [VoiceState.Idle] 有意义：录音 / 等终稿时用户已经表达了别的意图，
     * 那张卡片会被 [start] / [cancel] 主动收掉。
     */
    @Volatile
    var preview: VoicePreview? = null
        private set

    /** 正在跑重新识别的那条记录。界面据此显示「正在重新识别…」。 */
    @Volatile
    var retryingEntryId: String? = null
        private set

    /** 本地重识别进度 0..1；云端没有分片进度，保持 0。 */
    @Volatile
    var retryProgress: Float = 0f
        private set

    /** 重新识别的 UI 看门狗：到点还没回调就主动收掉，别让面板一直转。 */
    private var retryWatchdog: Runnable? = null

    /**
     * 最近一次失败、且音频还在的那个条目。
     *
     * 面板据此在麦克风旁边亮出「重试」——不用用户自己去历史页翻。
     *
     * **不再只靠内存里的一个 id**：以前这个字段在 `unbind()` 里被清空、
     * 只在 `bind()` 时补一次，输入法服务被回收/重建的时机稍有偏差，
     * 刷新键就再也不出现了（用户实测：历史里有 11 条可重试，面板上却没有那颗键）。
     * 现在读的时候顺手回退到历史里真正的第一条可重试记录，
     * 只要磁盘上有，键就在。
     */
    val retryEntryId: String?
        get() {
            inMemoryRetryId?.let { return it }
            val ctx = service ?: return null
            val id = runCatching { VoiceHistory.retryable(ctx).firstOrNull()?.id }.getOrNull()
            if (id != null) inMemoryRetryId = id
            return id
        }

    /** 缓存：避免每次读都扫一遍历史文件。清空时置 null，下次读会重新算。 */
    @Volatile
    private var inMemoryRetryId: String? = null

    /**
     * 这一轮是从哪儿按的停。终稿回来时按它决定插进光标还是复制到剪贴板。
     *
     * 必须在 [stop] 记、[onFinal] 读：点「完成」的那一瞬手上只有录音，
     * 文字还要等几秒才回来，来源不记下来就丢了。
     */
    @Volatile
    private var stopSource: VoiceStopSource = VoiceStopSource.Panel

    /**
     * 这一轮是从哪儿**发起**的。和 [stopSource] 两个分量，判的是不同的事：
     *
     * - [origin] 回答「用户一开始想不想往输入框里插」，整轮不变；
     * - [stopSource] 回答「最后由谁结束了这一轮」。
     *
     * 只有两个都是 [VoiceOrigin.Notification] 的那一轮才进待办
     * （见 [VoiceDelivery.shouldFileAsMemo]）——通知栏起头只说明用户偷了个懒，
     * 没说明他不要插字；他要是中途跑回输入框点面板停了，那就是要插。
     *
     * 这里**不再是 Panel 默认值**：没开录就说不出这一轮从哪来。
     * 用 null 让「还没开始」和「从面板开始」区分开。
     */
    @Volatile
    private var origin: VoiceOrigin? = null

    /** 当前这一轮的发起来源，供界面提示（如通知栏发起时提示完成后自动进待办）。 */
    val currentOrigin: VoiceOrigin? get() = origin

    /** 当前录音开始的墙上时间戳（毫秒），没在录时为 0；与通知栏秒表同源。 */
    val startedAtMillis: Long get() = VoiceEngine.startedAtMillis

    /** 这一轮已经收到的实时字数（供整理文字中展示进度）。 */
    val partialLength: Int get() = maxOf(VoiceEngine.partialLength, lastPartial.length)

    /** 最近一轮成功识别并落定的结果，供首页实时卡片展示刚说完的文字。 */
    @Volatile
    var lastFinal: VoiceFinalResult? = null
        private set

    /** 本次进程中已经记进待办的历史条目 id（自动记入 + 手动点击），用于防重和状态展示。 */
    private val filedMemoEntryIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())

    fun isEntryFiledAsMemo(entryId: String): Boolean = entryId.isNotEmpty() && entryId in filedMemoEntryIds

    fun markEntryFiledAsMemo(entryId: String) {
        if (entryId.isEmpty()) return
        filedMemoEntryIds += entryId
        val latest = lastFinal
        if (latest != null && latest.entryId == entryId && !latest.filedAsMemo) {
            lastFinal = latest.copy(filedAsMemo = true)
        }
    }

    /** 已识别、但因为用户在拼写 / 键盘收起而暂未上屏的文本。 */
    private val pending = StringBuilder()

    val hasPending: Boolean get() = pending.isNotEmpty()

    /** 输入法服务创建时绑定。会话活多久，听写就能挂多久。 */
    fun bind(svc: TrimeInputMethodService) {
        service = svc
        VoiceEngine.setListener(this)
        // 上一轮如果是在「音量已归零」的状态下被杀掉的，这里把音量还回去。
        // 放在最早的位置：越早恢复，用户越不容易先碰到「手机没声音」。
        DictationAudioMute.recoverIfStuck(svc)
        // 输入法被系统回收又重新起来时，上一轮失败的录音还在。
        // 缓存清掉，下次读 retryEntryId 会自己去历史里找（见那个 getter）。
        inMemoryRetryId = null
        // 进程里的引擎可能还在上一轮（服务重建、窗口重建）：状态跟着引擎走。
        state =
            when {
                VoiceEngine.isRecording -> VoiceState.Recording
                VoiceEngine.isWaitingFinal -> VoiceState.Thinking
                else -> VoiceState.Idle
            }
        asrDegraded = VoiceEngine.mode == VoiceEngine.Mode.Offline
        notifyState()
    }

    /**
     * 输入法服务销毁。
     *
     * 如果当前正在进行的是面板发起的听写，必须把前台服务也一起收尾，
     * 免得通知栏里永远挂着「正在聆听」。
     *
     * 但如果当前正在进行的是 App 首页或通知栏发起的听写，不能因为后台输入法服务
     * 被系统回收就把它掐断，也不清掉 [JackVoiceActivity] 等外部监听者或引擎监听。
     */
    fun unbind() {
        val svc = service
        service = null
        val activeFromExternal =
            (VoiceEngine.isRecording || VoiceEngine.isWaitingFinal || pendingStart != null) &&
                (origin == VoiceOrigin.App || origin == VoiceOrigin.Notification)
        if (!activeFromExternal) {
            if (VoiceEngine.isRecording || VoiceEngine.isWaitingFinal) {
                // 输入法服务销毁了，但**这一轮的声音还得留住**。
                //
                // 以前这里调 VoiceEngine.cancel()：abort() 删掉写了一半的 WAV，
                // 连「进程被杀还能救回来」的那层兜底都绕过了——切换输入法、
                // 系统回收输入法，用户刚说的话就这么没了。
                // 现在走 finishNow()：收 WAV、有字就落历史，界面上没人接也无所谓，
                // 文字会留在记录里，用户回历史页能看见、能重新识别。
                VoiceEngine.finishNow()
            }
            // 同一条收尾路径：停录音、停前台服务、还音频。
            finishCapture(svc)
            state = VoiceState.Idle
            lastPartial = ""
            asrDegraded = false
            micBlocked = null
            asrNotice = ""
            // 这一轮已经结束，发起来源跟着清掉：留着它，下一次检查会读到上一轮的结论。
            origin = null
        }
        pending.setLength(0)
        inMemoryRetryId = null
        // 输入法都没了，面板里正在跑的那条转写也没人接结果：连进度标记一起清掉。
        disarmRetryWatchdog()
        retryingEntryId = null
        preview = null
        // 转写任务本身也要掐掉，否则它跑完还会回调一个已经销毁的 svc。
        runCatching { VoiceTranscriber.cancel() }
    }

    fun addListener(listener: Listener) {
        listeners += listener
        listener.onVoiceStateChanged(state)
        if (lastPartial.isNotEmpty()) listener.onVoicePartial(lastPartial)
    }

    fun removeListener(listener: Listener) {
        listeners -= listener
    }

    /** 弱引用集合在遍历中可能被回收，回调前先取一份活的快照。 */
    private fun activeListeners(): List<Listener> = listeners.toList()

    // ── 会话控制（面板的麦克风键 / 通知栏都走这里）──────────────────────

    /**
     * 开始一轮听写。已经录着 / 等终稿时忽略。
     *
     * @param host 谁来当这轮录音的上下文。面板 / 键盘走默认（[service]）；
     *             通知栏那条常驻入口传自己的 Context——**键盘没展开时输入法服务
     *             可能根本不存在**，而用户要的恰恰是那种时候也能录。
     *             没有输入法就意味着没有落点，终稿会走剪贴板（见 [VoiceDelivery]）。
     * @param origin 这一轮从哪儿发起。决定终稿要不要记成待办，
     *               见 [VoiceDelivery.shouldFileAsMemo]。
     * @return 真的开始录了才为 true。界面据此决定要不要提示 / 退回 App。
     */
    fun start(
        host: Context? = service,
        origin: VoiceOrigin = VoiceOrigin.Panel,
    ): Boolean {
        val svc = host ?: return false
        // 兜底确保引擎监听始终指着会话单例（冷启动直接从首页或通知栏开录时 bind 可能还没走过）。
        VoiceEngine.setListener(this)
        // 已经有一轮在等前台服务起来：再点一下别再拉一次，否则会重复开录。
        if (pendingStart != null) return false
        // 界面状态偶尔会和引擎错开一拍：以引擎为准，别把正在录的那一轮掐掉。
        if (VoiceEngine.isRecording || VoiceEngine.isWaitingFinal) {
            state =
                if (VoiceEngine.isRecording) VoiceState.Recording else VoiceState.Thinking
            notifyState()
            return false
        }
        // 引擎已经闲着，状态却还写着录音 / 处理中：那是上一轮中途失败留下的残留
        // （前台服务没起来、进程被重建、通知被系统清掉）。**不能照着状态拒绝**——
        // 否则用户点通知永远落到「停止」分支，这一轮再也开不起来（实测踩过）。
        if (state != VoiceState.Idle) {
            Timber.w("会话状态残留（$state），引擎已空闲，按空闲继续")
            state = VoiceState.Idle
            notifyState()
        }
        // 上一轮还没落完的结果先插进去，别被新记录覆盖。
        flushPending(force = true)
        // 预览卡片还开着就开始新录音：用户显然已经不要那段字了。
        preview = null
        // 新一轮的默认结束来源跟随发起来源，防止服务端自动结束时把 App/通知栏的录音误判成面板插字。
        stopSource =
            when (origin) {
                VoiceOrigin.Panel -> VoiceStopSource.Panel
                VoiceOrigin.Notification -> VoiceStopSource.Notification
                VoiceOrigin.App -> VoiceStopSource.App
            }
        // 发起来源整轮不变：中途谁按的停是另一件事（[stopSource]），
        // 别让一次点击把「这一轮本来是从通知栏起的」抹掉。
        this.origin = origin
        // 这一轮是谁开的。没有输入法时终稿只能复制，见 [VoiceDelivery.resolve]。
        captureHost = svc.applicationContext

        inMemoryRetryId = null
        micBlocked = null

        // 开录前先问一句「现在拿得到麦克风吗」。注意只拦**确定拿不到**的两种情况
        // （没权限 / 系统总开关关了）：别的应用正在录并不等于我们录不到，
        // 普通应用之间还看界面优先级，贸然拦下来会挡住本来能用的场景。
        val probe = MicStatus.probeBeforeStart(svc)
        pendingProbe = probe
        if (probe.reason == MicStatus.Reason.PermissionDenied || probe.reason == MicStatus.Reason.MicMuted) {
            // 这条日志以前没有，于是「点了通知没反应」只能靠猜。现在至少能看出
            // 是权限/静音挡的，还是后面起前台服务那一步挡的。
            Timber.w("开录被拦：${probe.reason}（origin=$origin）")
            micBlocked = probe.reason
            state = VoiceState.Idle
            notifyState()
            pendingProbe = null
            activeListeners().forEach { it.onVoiceNotice(probe.reason.message) }
            return false
        }

        // 先把前台服务拉起来，**开录放到它真的进前台之后**（[onForegroundReady]）。
        //
        // `startForegroundService` 是异步的：在这里紧接着 startRecording 时
        // 进程还没进前台，麦克风会被按「后台应用」拒掉。从通知栏开录正是这种时序。
        pendingStart = svc
        // 兜底：服务要是根本没起来（被系统拒、进程刚被杀），pending 会永远挂着，
        // 常驻通知就再也不出现（isCapturing 恒为 true），用户以为功能坏了。
        // 到点还没等到 onForegroundReady 就当这一轮没开始过。
        main.postDelayed(startWatchdog, START_TIMEOUT_MS)
        VoiceCaptureService.start(svc)
        return true
    }

    /** 等前台服务的上限。正常启动是几十毫秒，1.5 秒还没来就是没来。 */
    private val startWatchdog =
        Runnable {
            if (pendingStart == null) return@Runnable
            Timber.w("前台服务迟迟没就绪，放弃这一轮")
            pendingStart = null
            pendingProbe = null
            finishCapture(captureHost)
            state = VoiceState.Idle
            notifyState()
        }

    /**
     * 前台服务已经拿到前台状态——现在才真正开录。
     *
     * 由 [VoiceCaptureService] 在 `startForeground()` 之后调用。
     * 从面板点麦克风时它是同步紧跟的；从通知栏点时中间隔着一次服务启动，
     * 这一步就是那条链路的落点。
     *
     * 没有待开录的请求时是空操作（服务被迟到/重复地拉起不会多录一轮）。
     */
    fun onForegroundReady() {
        val svc = pendingStart ?: return
        pendingStart = null
        main.removeCallbacks(startWatchdog)
        if (state != VoiceState.Idle) return
        if (!VoiceEngine.startRecording(svc)) {
            // 麦克风没起来：前台服务也要一起收掉，否则通知栏会留下一条
            // 没人负责关的「正在聆听」（这就是之前那个 bug 的来源之一）。
            finishCapture(svc)
            return
        }
        // 麦克风已经拿到，再按住别的 App 的声音。按不住只是背景音还在响，
        // 不影响本轮录音——直播类应用要靠音量那一层才压得住，见 [DictationAudioMute]。
        //
        // 焦点被系统收回（来电、闹钟、别的应用抢）时回调这里。**必须走 stop()**：
        // 以前的写法是 cancel()，也就是「把刚说的话删掉」——用户正在说话被一通电话
        // 打断，回来发现这一整段没了，连重新识别的机会都没有。电话挂断不是用户的错，
        // 那段声音该留。
        DictationAudioMute.engage(svc) { stop(source = VoiceStopSource.Interrupted) }
        lastPartial = ""
        // 没网时这一轮照样录，只是不出字：把这件事先摆到界面上。
        asrDegraded = VoiceEngine.mode == VoiceEngine.Mode.Offline
        asrNotice = if (asrDegraded) "网络没连上" else ""
        // 别人已经在录，而且我们还没被静音：现在还能用，但值得先提醒一句。
        val probe = pendingProbe ?: MicStatus.probeBeforeStart(svc)
        if (probe.others > 0) {
            activeListeners().forEach {
                it.onVoiceNotice(
                    if (probe.privacySensitive) {
                        "有应用正在占用麦克风，可能随时被静音"
                    } else {
                        "有其他应用在录音"
                    },
                )
            }
        }
        state = VoiceState.Recording
        notifyState()
    }

    /**
     * 停止录音，等服务端终稿。此时可以继续用手动键盘打字。
     *
     * @param source 用户从哪儿按的停。终稿回来时按它决定插进光标还是复制到剪贴板，
     *               **必须在这一刻记下来**：点「完成」时只有录音，文字还要等几秒。
     */
    fun stop(source: VoiceStopSource = VoiceStopSource.Panel) {
        // 这里**不能**要求 service 非空：从通知栏开的那一轮，键盘往往没展开，
        // 输入法服务也就不存在。录音是引擎的事，收尾用的是 [captureHost]。
        val ctx = service ?: captureHost
        if (state != VoiceState.Recording) return
        stopSource = source
        if (ctx == null) {
            // 既没有输入法也没有本轮上下文，但状态还写着「录音中」：
            // 这是上一轮中途失败留下的脏状态（前台服务没起来 / 进程被重建）。
            // 引擎要真在录就把它停掉，然后把状态摆正——否则用户再点通知，
            // 会一直落到「停止」分支，永远开不了新的一轮（实测踩过）。
            Timber.w("停止请求没有上下文，按脏状态处理")
            // 同样是「收手但保住声音」：这里甚至可能还有一段正在写的 WAV。
            VoiceEngine.finishNow()
            state = VoiceState.Idle
            lastPartial = ""
            notifyState()
            return
        }
        // 以引擎为准：面板显示在录，但引擎可能已经自己收场了（出错后 finishWithError
        // 已经把 isRecording 置 false）。这时 stopRecording() 会在开了守卫后直接返回，
        // 超时兜底也就挂不上，状态会永远停在 Thinking。直接收尾回空闲。
        if (!VoiceEngine.isRecording) {
            // **不能删音频**：引擎刚收完场，那段 WAV 可能已经落盘、只是还没上屏。
            // 这里只要把界面摆正，音频交给 finishNow 走正常归档。
            VoiceEngine.finishNow()
            finishCapture(ctx)
            state = VoiceState.Idle
            lastPartial = ""
            notifyState()
            return
        }
        state = VoiceState.Thinking
        notifyState()
        VoiceEngine.stopRecording()
        // 麦克风已经停，立刻把声音还给别的 App——它们没必要陪着等文字整理完。
        DictationAudioMute.release()
        // 前台服务的意义只是「让我们有资格拿麦克风」；音频已经落盘，
        // 剩下的等终稿不需要它了。早点停掉，通知栏那条也就跟着消失。
        VoiceCaptureService.stop(ctx)
    }

    /**
     * 立刻收手：**已经有结果就上屏，没有就把音频留成可重试**。
     *
     * 这是「结束一轮」的唯一出口——来电抢走音频焦点、输入法服务被系统回收、
     * 界面状态残留自愈、用户在等待中嫌慢点了麦克风。这些场景里用户从没说过
     * 「这段不要了」，所以**一个字节都不许删**。
     *
     * 这个类里不再有「丢弃」的入口：音频只会在用户于历史页手动点删除时消失。
     * 曾经有过一个 abandon()（长按麦克风），后来也删掉了——录音开始之后，
     * 该不该留这段声音不该由一个手势来回答。
     */
    fun finishNow(source: VoiceStopSource? = null) {
        source?.let { stopSource = it }
        val ctx = service ?: captureHost
        // 先让引擎交卷：它会走 finish() → archive()，把音频安置好、
        // 有字就把文字回调过来（onFinal 里会再走一次 finishCapture）。
        VoiceEngine.finishNow()
        pendingStart = null
        pendingProbe = null
        // 引擎没在收尾（本来就已经空闲 / 还没开录）：这里兜底把界面摆正。
        // 引擎真的在收尾时，onFinal / onRetryable 会把状态收干净；
        // 但界面不能等它——用户点了一下，屏幕必须立刻有反应。
        if (state != VoiceState.Idle) {
            state = VoiceState.Idle
            lastPartial = ""
            origin = null
            notifyState()
        }
        finishCapture(ctx)
    }

    /**
     * 收掉麦克风那条前台服务。**所有结束路径的最后一步都走这里**，
     * 保证不会出现「会话已经空闲、服务还挂着」的状态。
     *
     * @param ctx 输入法服务或这一轮的应用上下文；两者都没有时只能靠 [captureHost]。
     */
    private fun finishCapture(ctx: Context?) {
        // 音量归零必须在这里恢复：这是**唯一**一条所有结束路径都经过的出口。
        // 漏掉任何一条，用户的手机就会一直静音——比背景音吵难受得多。
        DictationAudioMute.release()
        val host = ctx ?: captureHost
        host?.let { VoiceCaptureService.stop(it) }
        // 这一轮彻底结束了。留着上下文只会让下一次 `stop()` 找错落点，
        // 留着 pendingStart 则会让常驻通知被永久压住（isCapturing 恒为 true）。
        //
        // **必须先清再 ensure**：ensure 里用 isCapturing() 判断「该不该让位」，
        // 顺序反了它就会以为还在录，把常驻通知继续压着——实测录完一条之后
        // 通知栏里那个入口就再也没回来。
        captureHost = null
        pendingStart = null
        pendingProbe = null
        // 「正在聆听」收走了，把通知栏那个常驻入口挂回来——否则录完这一条，
        // 用户想接着录第二条又得先展开键盘。
        host?.let { runCatching { VoiceResidentService.ensure(it) } }
    }

    // ── VoiceEngine 回调（引擎保证在主线程）────────────────────────────

    override fun onPartial(text: String) {
        lastPartial = text
        activeListeners().forEach { it.onVoicePartial(text) }
        // 通知栏也摆一份实时文字。走节流入口：识别结果一秒十几条，
        // 每条都 notify 会让通知栏一直重建、锁屏跟着闪。
        runCatching { VoiceCaptureService.refreshPreview() }
    }

    override fun onLevel(level: Float) {
        activeListeners().forEach { it.onVoiceLevel(level) }
    }

    /**
     * **仅调试用**：把一段现成的文字当成这一轮的终稿喂进来。
     *
     * 为什么需要它：模拟器没有真实麦克风输入，识别结果恒为 0 字，
     * 「终稿到了之后该不该进待办」这条链路在模拟器上根本走不到。
     * 而这条链路恰恰是这次改动的核心（两头都在通知栏才进待办），
     * 光靠单元测试钉判定函数、不跑一次真实的 deliver 是不够的。
     *
     * 它**不改任何判定逻辑**：走的还是 [onFinal] → [deliver] → [fileAsMemoIfNeeded]
     * 那条生产路径，只是把「识别出什么字」这一步换成外部给的。
     *
     * 正式版里这个方法什么都不做（`BuildConfig.DEBUG` 为 false），
     * 也不会被任何界面调用到；入口在 [VoiceResidentReceiver] 的调试广播上。
     */
    fun injectFinalForTesting(
        text: String,
        stopAs: VoiceStopSource = VoiceStopSource.Panel,
        originAs: VoiceOrigin? = null,
    ) {
        if (!com.osfans.trime.BuildConfig.DEBUG) return
        // 模拟「用户按了哪儿结束」：真实链路里这一步发生在 stop()，
        // 而文字要等几秒才回来，中间 `captureHost` 会被 finishCapture 清掉。
        // 所以注入时先补上结束来源，再走 onFinal——判定逻辑一点没动。
        stopSource = stopAs
        // 发起来源只在测试里可覆盖：真实链路是 start() 记的，中途不会被改。
        originAs?.let { origin = it }
        // 真实链路里 host 是 onFinal 开头那一刻取到的局部值；这里停止动作已经做完、
        // captureHost 可能已经被清空，所以把「这一轮的上下文」补回来，
        // 让 deliver 走到和线上完全一样的分支。
        // 面板没展开时 service 也是 null，最后兜到应用上下文——真实链路里
        // 从通知栏起的那一轮就是靠 captureHost 撑着的，这里只是把它补回去。
        if (captureHost == null) {
            captureHost = service?.applicationContext ?: com.osfans.trime.util.appContext
        }
        Timber.i("调试注入终稿：${text.length} 字，origin=$origin stop=$stopSource")
        onFinal(text)
    }

    override fun onFinal(text: String) {
        val svc = service
        // 收尾要用「这一轮是谁开的」：从通知栏或 App 录的那一轮，键盘没展开、
        // 输入法服务不存在，但结果仍然要落到剪贴板或实时界面，不能丢掉。
        val host = svc ?: captureHost
        val from = origin ?: VoiceOrigin.Panel
        val stoppedBy = stopSource
        val entryId = VoiceEngine.lastCompletedEntryId
        val durationMs = VoiceEngine.lastCompletedDurationMs
        lastPartial = ""
        state = VoiceState.Idle
        asrDegraded = false
        micBlocked = null
        asrNotice = ""
        origin = null
        // 终稿到达 = 这一轮结束。**必须在这里收掉前台服务**：
        // 以前只有 stop() / cancel() 会收，而引擎自己走完（终稿、出错、超时兜底）
        // 时没人管，于是麦克风前台服务一直挂着、通知栏那条「正在聆听」再也不走。
        // 用户看到的正是「明明没在听了，下拉还写着正在聆听」。
        finishCapture(host)
        notifyState()

        if (host == null) {
            Timber.w("听写终稿到达时既没有输入法也没有本轮上下文，丢弃 ${text.length} 字")
            return
        }
        if (text.isBlank()) return
        // 替换词和标点已经在 VoiceEngine.finish 里处理过，这里只负责落点。
        // 注意：**文字和音频此时已经写进历史**（VoiceEngine.archive），
        // 下面无论插入、复制还是留在 App，都不影响那条记录。
        val filed = deliver(text, stoppedBy, from, host)
        if (filed && entryId.isNotEmpty()) filedMemoEntryIds += entryId
        val finalResult =
            VoiceFinalResult(
                entryId = entryId,
                text = text,
                atMillis = System.currentTimeMillis(),
                durationMs = durationMs,
                origin = from,
                stopSource = stoppedBy,
                filedAsMemo = filed,
            )
        lastFinal = finalResult
        activeListeners().forEach { it.onVoiceFinal(finalResult) }
        // 刚刚联网收完一轮：如果队列里还有之前隧道里攒的弱网录音，顺手推一把。
        runCatching { VoiceAutoRetryManager.kick(host) }
    }

    override fun onError(message: String) {
        lastPartial = ""
        state = VoiceState.Idle
        asrDegraded = false
        micBlocked = null
        asrNotice = ""
        origin = null
        // 出错同样是「这一轮结束了」：前台服务不该比录音活得久。
        finishCapture(service ?: captureHost)
        notifyState()
        // 这一轮如果存下了音频，把「重试」入口递到界面上——不用用户去历史页翻。
        val failed = VoiceEngine.failedEntryId
        if (failed.isNotEmpty()) inMemoryRetryId = failed
        activeListeners().forEach { it.onVoiceNotice("识别失败：${VoiceFailure.describe(message)}") }
    }

    /**
     * 识别这条线断了，**录音还在继续**。
     *
     * 这里**不能**碰状态机、也**不能**收前台服务：麦克风还得开着，
     * 用户说的话还要落盘。只把「暂时不出字」这件事告诉界面。
     */
    override fun onAsrDegraded(message: String) {
        asrDegraded = true
        asrNotice = VoiceFailure.describe(message)
        lastPartial = ""
        activeListeners().forEach {
            it.onVoicePartial("")
            it.onVoiceStateChanged(state)
        }
        runCatching { VoiceCaptureService.refresh() }
    }

    /**
     * 录音中途网络恢复、云端已重新连上并开始追赶上传缓冲音频。
     */
    override fun onAsrRecovered() {
        if (!asrDegraded && asrNotice.isEmpty()) return
        asrDegraded = false
        asrNotice = ""
        activeListeners().forEach {
            it.onVoiceStateChanged(state)
            it.onVoiceNotice("网络已恢复，正在同步上传刚才的录音")
        }
        runCatching { VoiceCaptureService.refresh() }
    }

    override fun onUploadProgress(progress: Float) {
        if (state == VoiceState.Thinking) {
            activeListeners().forEach { it.onVoiceStateChanged(state) }
        }
    }

    /**
     * 麦克风拿不到，但录音还在继续。
     *
     * 和 [onAsrDegraded] 是同一类事——「这一轮拿不到东西，原因不在你」——
     * 所以走同一条通道，只是原因不同。**别动状态机、别收前台服务**：
     * 用户可能正说着，对方一松手声音就回来了。
     */
    override fun onMicBlocked(reason: MicStatus.Reason) {
        micBlocked = reason
        lastPartial = ""
        activeListeners().forEach {
            it.onVoicePartial("")
            it.onVoiceStateChanged(state)
        }
        // 权限和总开关这两种，光在面板上打字不够——用户未必正盯着面板。
        if (reason.pointsToIndicator || reason == MicStatus.Reason.PermissionDenied) {
            activeListeners().forEach { it.onVoiceNotice(reason.message) }
        }
    }

    override fun onMicRecovered() {
        if (micBlocked == null) return
        micBlocked = null
        activeListeners().forEach { it.onVoiceStateChanged(state) }
    }

    /**
     * 没转出文字，但声音还在。
     *
     * 这不是「错误」，是一句还没来得及变成字的话：给一句说明，并把
     * 「重新识别这段录音」亮出来。录音一直都在本地，随时能再试。
     */
    override fun onRetryable(
        entryId: String,
        message: String,
        autoRetryEligible: Boolean,
    ) {
        val host = service ?: captureHost
        val from = origin ?: VoiceOrigin.Panel
        val stoppedBy = stopSource
        val shouldFileAsMemo = VoiceDelivery.shouldFileAsMemo(from, stoppedBy, hasText = true)
        lastPartial = ""
        state = VoiceState.Idle
        asrDegraded = false
        micBlocked = null
        asrNotice = ""
        origin = null
        inMemoryRetryId = entryId
        // 同样要收掉前台服务：这一轮已经结束，只是没转出字而已。
        finishCapture(host)
        notifyState()
        if (autoRetryEligible && host != null) {
            runCatching { VoiceAutoRetryManager.enqueue(host, entryId, shouldFileAsMemo) }
            activeListeners().forEach { it.onVoiceNotice(message) }
        } else {
            activeListeners().forEach { it.onVoiceNotice("$message，可重新识别") }
        }
    }

    /**
     * 弱网/高铁隧道离线录音在网络恢复后由 [VoiceAutoRetryManager] 自动补转成功。
     *
     * 绝不往无关输入框硬插字：
     * - 键盘面板空闲且没有其他预览/重识别任务时，给出只读预览卡让用户决定要不要插入；
     * - 同时发一条静默可划掉的回执通知（点开直达历史记录），确保不漏消息。
     */
    fun onAutoRetranscribed(
        ctx: Context,
        entryId: String,
        text: String,
        filedAsMemo: Boolean,
    ) {
        post {
            if (inMemoryRetryId == entryId) inMemoryRetryId = null
            if (state == VoiceState.Idle && preview == null && retryingEntryId == null && service != null) {
                preview = VoicePreview(entryId, text)
            }
            notifyState()
            activeListeners().forEach {
                it.onVoiceNotice(
                    if (filedAsMemo) {
                        "网络恢复，已自动转写并记进待办"
                    } else {
                        "网络恢复，已自动转写 ${text.length} 字"
                    },
                )
            }
            runCatching { VoiceCaptureService.notifyAutoRetranscribed(ctx.applicationContext, text, filedAsMemo) }
        }
    }

    // ── 重新识别（失败的那条录音还在，用户点一下再试）──────────────────

    /**
     * 清掉「正在重新识别」这个标记。
     *
     * 给界面用：当标记还在、但 [VoiceTranscriber] 已经没有任务在跑时，
     * 说明这个标记是残留（服务重建、回调丢失）。留着它界面会永远停在
     * 「正在重新识别…」，看起来就是卡死。
     */
    fun clearStaleRetrying() {
        if (retryingEntryId == null) return
        disarmRetryWatchdog()
        retryingEntryId = null
        notifyState()
    }

    /**
     * 输入法收起：本地模型释放内存。
     *
     * 只在**没有**在录音 / 等终稿 / 重识别时做；否则会把正在跑的任务的 recognizer 抽走。
     */
    fun onImeHidden() {
        if (state != VoiceState.Idle || retryingEntryId != null) return
        LocalAsrEngine.close()
        retryProgress = 0f
    }

    /**
     * 用户点「取消」或 UI 看门狗到点：立刻把界面从「正在重新识别…」里拉出来。
     *
     * 不能只依赖 [VoiceTranscriber] 的回调——它可能在等一个永远不来的 WebSocket
     * 终稿；界面必须先恢复，任务在后台慢慢收。
     */
    fun cancelRetry() {
        val id = retryingEntryId ?: return
        disarmRetryWatchdog()
        retryingEntryId = null
        retryProgress = 0f
        inMemoryRetryId = id
        runCatching { VoiceTranscriber.cancel() }
        notifyState()
        activeListeners().forEach { it.onVoiceNotice("已取消重新识别") }
    }

    private fun armRetryWatchdog(entryId: String) {
        disarmRetryWatchdog()
        val watchdog =
            Runnable {
                if (retryingEntryId != entryId) return@Runnable
                Timber.w("重新识别看门狗触发，界面强制恢复：$entryId")
                retryingEntryId = null
                retryProgress = 0f
                inMemoryRetryId = entryId
                runCatching { VoiceTranscriber.cancel() }
                notifyState()
                activeListeners().forEach { it.onVoiceNotice("重新识别超时，已停止，可重试") }
            }
        retryWatchdog = watchdog
        main.postDelayed(watchdog, RETRY_UI_TIMEOUT_MS)
    }

    private fun disarmRetryWatchdog() {
        retryWatchdog?.let { main.removeCallbacks(it) }
        retryWatchdog = null
    }

    /**
     * 重新识别 [retryEntryId] 指向的那段录音。
     *
     * @return false 表示没跑起来，原因已经 toast 出去。
     */
    fun retryLast(): Boolean {
        val id = retryEntryId
        if (id == null) {
            toast("没有可重新识别的录音")
            return false
        }
        return retry(id)
    }

    /**
     * 重新识别指定条目。
     *
     * **成功也不自动上屏**：结果放进 [preview]，由用户点「插入」才落进输入框。
     * 理由见 [VoicePreview]——这是补救路径，不是热路径。
     */
    fun retry(entryId: String): Boolean {
        val svc = service ?: return false
        val preserveOnFailure = runCatching { VoiceHistory.find(svc, entryId)?.preservesTextOnRetryFailure == true }.getOrDefault(false)
        val started =
            VoiceTranscriber.transcribe(
                svc,
                entryId,
                object : VoiceTranscriber.Callback {
                    // 回调来自 OkHttp / 本地解码线程：状态、上屏、通知都得回主线程再动。
                    override fun onProgress(
                        entryId: String,
                        progress: Float,
                    ) {
                        post {
                            if (retryingEntryId != entryId) return@post
                            retryProgress = progress
                            notifyState()
                        }
                    }

                    override fun onDone(
                        entryId: String,
                        text: String,
                    ) {
                        post {
                            // 用户已经点了取消 / 看门狗已经收尾：结果不要了。
                            if (retryingEntryId != entryId) return@post
                            disarmRetryWatchdog()
                            // 补出来了就不再挂着那个按钮。
                            if (inMemoryRetryId == entryId) inMemoryRetryId = null
                            retryingEntryId = null
                            retryProgress = 0f
                            VoiceHistory.markCompleted(svc, entryId, text, 0L)
                            runCatching { VoiceAutoRetryManager.remove(svc, entryId) }
                            // 文字已经进记录了，用户随时能在历史页看到；
                            // 这里只是把「要不要现在插进输入框」交还给他。
                            preview = VoicePreview(entryId, text)
                            notifyState()
                        }
                    }

                    override fun onFailed(
                        entryId: String,
                        message: String,
                        retryable: Boolean,
                    ) {
                        post {
                            // 界面已经先恢复了（取消 / 超时）：迟到的失败回调不要再改写。
                            if (retryingEntryId != entryId) return@post
                            disarmRetryWatchdog()
                            retryingEntryId = null
                            retryProgress = 0f
                            if (!preserveOnFailure) {
                                VoiceHistory.markFailed(
                                    svc,
                                    entryId,
                                    VoiceHistory.statusAfterRetryFailure(message, retryable),
                                    message,
                                )
                            }
                            if (retryable && !preserveOnFailure) {
                                inMemoryRetryId = entryId
                            } else {
                                inMemoryRetryId = null
                            }
                            notifyState()
                            activeListeners().forEach {
                                it.onVoiceNotice("重新识别失败：${VoiceFailure.describe(message)}")
                            }
                        }
                    }
                },
            )
        if (started) {
            retryingEntryId = entryId
            retryProgress = 0f
            armRetryWatchdog(entryId)
            val entry = runCatching { VoiceHistory.find(svc, entryId) }.getOrNull()
            val whenText =
                entry?.let {
                    java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date(it.atMillis))
                }
            val line = if (whenText != null) "正在重新识别 $whenText 那段" else "正在重新识别这段录音"
            activeListeners().forEach { it.onVoiceNotice("$line…") }
        }
        return started
    }

    // ── 上屏 ────────────────────────────────────────────────────────────

    /**
     * 重新识别的预览卡片「插入」：用户明确点了要，**一定插进光标**。
     *
     * 不经过 [VoiceDelivery.resolve]：这是补救路径，用户已经亲手做了决定，
     * 不该再按「当初从哪停的」去改他的意思。
     */
    fun commitPreview() {
        val p = preview ?: return
        val svc = service ?: return
        preview = null
        notifyState()
        if (!svc.isVoiceTargetReady()) {
            // 没有落点：别静默丢掉，退到剪贴板，用户自己粘。
            copyToClipboard(svc, p.text)
            return
        }
        if (svc.currentComposingText.isNotEmpty()) svc.finishComposingForVoice()
        commit(p.text, svc)
    }

    /** 用户点了「丢弃」：文字已经存进历史，这里只是不插进输入框。 */
    fun discardPreview() {
        if (preview == null) return
        preview = null
        notifyState()
    }

    /**
     * 结果落到哪儿：插进光标，还是复制到剪贴板，要不要记成待办。
     *
     * 规则全在 [VoiceDelivery] 里，这里只负责执行。唯一的额外分支是
     * 「用户正在拼写」——那时先排队等这一轮组合结束，别把打了一半的拼音顶掉；
     * 这只对**面板停的**生效：还在打字说明人守在这个框边上，等他打完是对的。
     * 从通知栏停的一律走剪贴板，不排队、也不碰他手上的组合。
     *
     * **待办写在最前面**，而且不依赖任何后续分支。原因：从通知栏起头的那一轮，
     * 键盘往往压根没展开、`service` 是 null，下面第一个 `if` 就 return 了——
     * 把写待办放到后面，最常见的这条路径会静默失效。
     *
     * 两条路都**不影响历史**：文字和音频在 [VoiceEngine] 收尾时就写盘了。
     */
    private fun deliver(
        text: String,
        source: VoiceStopSource,
        from: VoiceOrigin,
        host: Context,
    ): Boolean {
        // 先记账。从通知栏起头且没回到键盘面板插字的一轮 = 用户在外面想起来一件事，
        // 这条要先落盘，后面插不插、复制不复制都不影响它。
        val filed = fileAsMemoIfNeeded(text, source, from, host)

        val svc = service
        if (svc != null && source == VoiceStopSource.Panel && svc.currentComposingText.isNotEmpty()) {
            val firstPending = pending.isEmpty()
            pending.append(text)
            if (firstPending) {
                activeListeners().forEach { it.onVoiceStateChanged(state) }
                toast(if (filed) "已记进待办，打完这行自动插入" else "语音已识别，打完这行自动插入")
            }
            return filed
        }
        when (VoiceDelivery.resolve(source, svc?.isVoiceTargetReady() == true, from)) {
            VoiceDelivery.Insert -> {
                if (svc != null) commit(text, svc) else copyToClipboard(host, text, filed)
            }

            VoiceDelivery.Copy -> copyToClipboard(host, text, filed)

            VoiceDelivery.Stay -> {
                // 文字已留在 App 实时听写界面供查看与手动复制，不自动插字也不覆盖剪贴板。
                // 若本轮原本从通知栏起头且已自动记进待办，给一句轻提示，界面气泡也会标「已记待办」。
                if (filed) toast("已记进待办", host)
            }
        }
        return filed
    }

    /**
     * 这一轮该不该进待办；该就写下去。
     *
     * 规则在 [VoiceDelivery.shouldFileAsMemo]，这里只做一件事：**先落盘**。
     * 不联网、不排队、不等任何回调——断网、TOS 没配、飞航模式都得记下来，
     * 用户在外面按下这一下，这条就不该再丢。
     *
     * @return 真的写进去了才为 true，用来把「已记进待办」这句话带出去。
     */
    private fun fileAsMemoIfNeeded(
        text: String,
        source: VoiceStopSource,
        from: VoiceOrigin,
        host: Context,
    ): Boolean {
        // 这一行是排查用的：待办只在「通知栏发起且未切回面板」时出现，用户看不到判定过程，
        // 出了「明明从通知栏说的却没记上」这类问题时，日志里至少要能看出
        // 发起来源和结束来源各是什么。
        val should = VoiceDelivery.shouldFileAsMemo(from, source, text.isNotBlank())
        Timber.i("待办判定：origin=$from stop=$source 有字=${text.isNotBlank()} → $should")
        if (!should) return false
        // **用传进来的 host，不要再读 captureHost。**
        //
        // `onFinal` 的顺序是：先 `finishCapture(host)`（里面把 `captureHost` 置空），
        // 再 `deliver(...)`。从通知栏起头的那一轮 `service` 本来就是 null，
        // 于是「service ?: captureHost」两头都空，这条待办会被静默吞掉——
        // 而这恰恰是唯一需要它的那条路径（模拟器上实测踩到）。
        // host 是 `onFinal` 开头就抓好的局部值，整轮有效。
        val saved =
            runCatching { VoiceMemos.add(host.applicationContext, text) }
                .onFailure { Timber.w(it, "写入待办失败") }
                .getOrNull() ?: return false
        Timber.i("已记进待办：${saved.text.length} 字")
        // 落盘之后才谈同步。推失败不影响这条已经记下的内容，
        // 下次联网/下次打开待办页会自动补（见 VoiceMemosSyncManager）。
        runCatching { VoiceMemosSyncManager.onLocalChange(host.applicationContext) }
        return true
    }

    /**
     * 复制到剪贴板。
     *
     * 这是「没打算往哪儿插，只想记一下」的唯一出口。复制完必须给一条能看见的
     * 反馈：输入法的 Toast 在键盘收起时常常看不见，Android 12+ 的后台 Toast
     * 还可能被系统直接吞掉，所以另发一条普通通知（点它去历史页，取消直接划掉）。
     *
     * 注意剪贴板会**覆盖**用户原来的内容——这是「复制」的固有代价，不改。
     *
     * @param filed 这一轮是否已经记进待办。记了就在提示里说一声，
     *              否则用户不知道「待办」那条是打哪儿来的。
     */
    private fun copyToClipboard(
        ctx: Context,
        text: String,
        filed: Boolean = false,
    ) {
        val ok =
            runCatching {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("JackVoice", text))
            }.isSuccess
        if (!ok) {
            Timber.w("写剪贴板失败，${text.length} 字只留在历史里")
            toast(if (filed) "没能复制，已记进待办" else "没能复制，文字已存进历史记录", ctx)
            return
        }
        toast(if (filed) "已复制，也记进待办了" else "已复制到剪贴板，去粘贴", ctx)
        // 回执走**应用上下文**：从通知栏录的那一轮输入法服务不存在，
        // 用服务去发通知会直接空指针，用户就不知道到底复制没复制。
        runCatching { VoiceCaptureService.notifyCopied(ctx.applicationContext, text, filed) }
    }

    /**
     * 把排队的结果插进去。
     *
     * @param force 用户明确要结果（切回语音面板 / 开始新录音）时，允许先结束
     *              正在拼的组合再插入；普通回调只等组合自己结束。
     */
    fun flushPending(force: Boolean) {
        val svc = service ?: return
        if (pending.isEmpty()) return
        if (!svc.isVoiceTargetReady()) return
        if (svc.currentComposingText.isNotEmpty()) {
            if (!force) return
            svc.finishComposingForVoice()
        }
        val text = pending.toString()
        pending.setLength(0)
        commit(text, svc)
        activeListeners().forEach { it.onVoiceStateChanged(state) }
    }

    private fun commit(
        text: String,
        svc: TrimeInputMethodService,
    ) {
        svc.commitText(text)
    }

    /** 组合结束、键盘重新展开这类时机由 IME 服务回调过来。 */
    fun onComposingEnded() {
        if (pending.isEmpty()) return
        flushPending(force = false)
    }

    private fun notifyState() {
        activeListeners().forEach { it.onVoiceStateChanged(state) }
        // 通知栏的标题跟着状态换：「正在聆听」不该在等终稿时还挂着。
        runCatching { VoiceCaptureService.refresh() }
    }

    /**
     * 把回调切回主线程。
     *
     * [VoiceTranscriber] 的回调来自 OkHttp 线程；会话里的状态、上屏、
     * 通知刷新都假定在主线程（监听者是 View）。在后台线程直接改，
     * 轻则界面不刷新，重则 `CalledFromWrongThreadException`。
     */
    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun toast(
        message: String,
        ctx: Context? = null,
    ) {
        // 优先用这一轮真正干活的上下文：从通知栏开的那一轮没有输入法服务，
        // 只用 `service` 会静默什么都不弹，用户以为没复制。
        val target = ctx ?: service ?: captureHost ?: return
        runCatching { Toast.makeText(target, message, Toast.LENGTH_SHORT).show() }
    }
}
