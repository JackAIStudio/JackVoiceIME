/*
 * SPDX-FileCopyrightText: 2015 - 2025 Rime community
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.core

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.RectF
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.CursorAnchorInfo
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InlineSuggestionsRequest
import android.view.inputmethod.InlineSuggestionsResponse
import android.widget.FrameLayout
import androidx.annotation.Keep
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.osfans.trime.core.KeyModifiers
import com.osfans.trime.core.KeyValue
import com.osfans.trime.core.RimeApi
import com.osfans.trime.core.RimeKeyMapping
import com.osfans.trime.core.RimeMessage
import com.osfans.trime.daemon.RimeDaemon
import com.osfans.trime.daemon.RimeSession
import com.osfans.trime.data.prefs.AppPrefs
import com.osfans.trime.data.prefs.AppearanceManager
import com.osfans.trime.data.prefs.PreferenceDelegate
import com.osfans.trime.data.prefs.PreferenceDelegateProvider
import com.osfans.trime.data.theme.ColorManager
import com.osfans.trime.data.theme.ThemeManager
import com.osfans.trime.data.theme.ThemeScope
import com.osfans.trime.ime.composition.CandidatesView
import com.osfans.trime.ime.keyboard.InputFeedbackManager
import com.osfans.trime.ime.voice.EnglishCompleter
import com.osfans.trime.ime.voice.QuickPhraseMatcher
import com.osfans.trime.ime.voice.QuickPhrases
import com.osfans.trime.ime.voice.VoiceResidentService
import com.osfans.trime.ime.voice.VoiceSession
import com.osfans.trime.receiver.RimeIntentReceiver
import com.osfans.trime.util.any
import com.osfans.trime.util.findSectionFrom
import com.osfans.trime.util.forceShowSelf
import com.osfans.trime.util.monitorCursorAnchor
import com.osfans.trime.util.styledFloat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import splitties.bitflags.hasFlag
import splitties.systemservices.clipboardManager
import splitties.systemservices.inputMethodManager
import timber.log.Timber
import kotlin.math.abs

/** [輸入法][InputMethodService]主程序  */

open class TrimeInputMethodService : LifecycleInputMethodService() {

    companion object {
        /** 选完英文候选后的抑制窗口，用来盖住编辑器回读文本的延迟。 */
        private const val COMMIT_SUPPRESS_MS = 600L

        /** 等主题就绪的轮询间隔；50ms × 200 = 最多等 10 秒。 */
        private const val THEME_READY_POLL_MS = 50L
        private const val THEME_READY_MAX_POLLS = 200

        /** 触控板一次事件最多吞掉的步数，防止快速甩动把光标甩飞。 */
        private const val MAX_TRACKPAD_STEPS = 16
        private const val MAX_TRACKPAD_VERTICAL_STEPS = 8
    }
    private lateinit var rime: RimeSession
    private val jobs = Channel<Job>(capacity = Channel.UNLIMITED)

    private val prefs = AppPrefs.defaultInstance()
    private lateinit var decorView: View
    private lateinit var contentView: FrameLayout
    private lateinit var lastKnownConfig: Configuration
    private var inputView: InputView? = null
    private var candidatesView: CandidatesView? = null
    private var deferredInputViewJob: Job? = null
    private val navBarManager = NavigationBarManager()
    private val inputDeviceManager = InputDeviceManager { useVirtualKeyboard, useCandidatesView ->
        postRimeJob {
            setCandidatePagingMode(useCandidatesView)
        }
        currentInputConnection?.monitorCursorAnchor(useCandidatesView)
        val scope = themeScope ?: return@InputDeviceManager
        window.window?.let {
            navBarManager.evaluate(it, useVirtualKeyboard, scope.colors)
        }
    }
    private val rimeIntentReceiver = RimeIntentReceiver()

    private var lastCommittedText: String = ""

    private var composingText: String = ""

    /**
     * 刚刚由用户从候选里选定的英文整词。
     *
     * 选完必须回到「品牌 + 胶囊」。不能提交后立刻按新文本重算候选：
     * 光标前正好是这个整词本身，`complete(word)` 会把它自己当候选弹回来，
     * 用户再点一次还是同一个词——看起来就是点了 testing 永远回不到原位。
     */
    private var justCommittedEnglishWord: String? = null
    private var justCommittedEnglishAt = 0L

    /** 英文候选行点 ‹ 手动收起时的光标前词干：词干不变就保持收起，继续打字/退格/移光标自动恢复。 */
    private var dismissedEnglishWord: String? = null

    /** 部分定制搜索框（如全局搜索）发键后不立即回调 onUpdateSelection，用轻量兜底刷新英文候选。 */
    private var englishSuggestJob: Job? = null

    /** 最近一次编辑器报告的光标位置，供英文补全做原子替换（避免先删空触发搜索框重置）。 */
    private var lastSelStart = -1
    private var lastSelEnd = -1

    /** 行内预编辑的当前拼写（拼音），键盘顶栏左边会显示它。 */
    val currentComposingText: String get() = composingText

    /** 给键盘手势判断用：组合中先让 Rime 处理，不抢空格。 */
    fun isRimeComposing(): Boolean = ::rime.isInitialized && rime.run { statusCached }.isComposing

    private var cursorUpdateIndex = 0

    private val recreateInputViewPrefs: Array<PreferenceDelegate<*>> = arrayOf(
        prefs.keyboard.expandKeypressArea,
        prefs.keyboard.hideKeySymbol,
        prefs.keyboard.hideKeyHint,
        prefs.keyboard.hideInputBar,
        prefs.advanced.ignoreSystemGestureInsets,
    )

    private val themeScope: ThemeScope?
        get() = ColorManager.currentScope()

    @Keep
    private val recreateInputViewListener =
        PreferenceDelegate.OnChangeListener<Any> { _, _ ->
            themeScope?.let { replaceInputView(it) }
        }

    @Keep
    private val recreateCandidatesViewListener =
        PreferenceDelegateProvider.OnChangeListener {
            themeScope?.let { replaceCandidateView(it) }
        }

    @Keep
    private val onThemeChangeListener =
        ThemeManager.OnThemeChangeListener {
            themeScope?.let { replaceInputViews(it) }
        }

    @Keep
    private val onColorChangeListener =
        ColorManager.OnColorChangeListener {
            ContextCompat.getMainExecutor(this).execute {
                // A scheme-only change restyles the tree in place; theme
                // switches rebuild it through onThemeChangeListener.
                val scope = themeScope ?: return@execute
                inputView?.refreshColors()
                candidatesView?.refreshColors()
                window.window?.let {
                    navBarManager.evaluate(it, inputDeviceManager.useVirtualKeyboard, scope.colors)
                }
            }
        }

    /**
     * 外观模式变化时，Rime 主题会自己切配色（由 Application 监听并调用 ColorManager），
     * 但 JackVoice 手搭的语音面板 / 顶栏 / 候选 / 拼写气泡不归 ColorManager 管，
     * 这里补一次重绘，键盘开着时切深色能立刻看到。
     */
    @Keep
    private val onAppearanceChangeListener =
        AppearanceManager.OnChangeListener {
            ContextCompat.getMainExecutor(this).execute {
                val scope = themeScope ?: return@execute
                inputView?.refreshColors()
                candidatesView?.refreshColors()
                window.window?.let {
                    navBarManager.evaluate(it, inputDeviceManager.useVirtualKeyboard, scope.colors)
                }
            }
        }

    private fun postJob(
        scope: CoroutineScope,
        block: suspend () -> Unit,
    ): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { block() }
        jobs.trySend(job)
        return job
    }

    /**
     * Post a rime operation to [jobs] to be executed
     *
     * Unlike `rime.runOnReady` or `rime.launchOnReady` where
     * subsequent operations can start if the prior operation is not finished (suspended),
     * [postRimeJob] ensures that operations are executed sequentially.
     */
    fun postRimeJob(block: suspend RimeApi.() -> Unit) = postJob(rime.lifecycleScope) { rime.runOnReady(block) }

    private suspend fun updateRimeOption(api: RimeApi) {
        try {
            api.setRuntimeOption("soft_cursor", prefs.keyboard.useSoftCursor.getValue()) // 軟光標
        } catch (e: Exception) {
            Timber.e(e)
        }
    }

    private fun registerReceiver() {
        val intentFilter =
            IntentFilter().apply {
                addAction(RimeIntentReceiver.ACTION_DEPLOY)
                addAction(RimeIntentReceiver.ACTION_SYNC_USER_DATA)
            }
        ContextCompat.registerReceiver(
            this,
            rimeIntentReceiver,
            intentFilter,
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    override fun onCreate() {
        rime = RimeDaemon.createSession(javaClass.name)
        lifecycleScope.launch {
            jobs.consumeEach { it.join() }
        }
        lifecycleScope.launch {
            rime.run { messageFlow }.collect {
                handleRimeMessage(it)
            }
        }
        recreateInputViewPrefs.forEach {
            it.registerOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.registerOnChangeListener(recreateCandidatesViewListener)
        // ensure theme and color managers are initialized after rime is ready
        lifecycleScope.launch {
            rime.runOnReady {
                ThemeManager.init(resources.configuration)
                ThemeManager.addOnChangedListener(onThemeChangeListener)
                ColorManager.addOnChangedListener(onColorChangeListener)
                AppearanceManager.addOnChangedListener(onAppearanceChangeListener)
            }
        }
        InputFeedbackManager.init(this)
        // 听写会话挂在服务上，不挂在语音面板窗口上：切模块、面板 detach 都不影响它。
        VoiceSession.bind(this)
        registerReceiver()
        // 输入法被系统拉起 = 用户随时可能开始说话。这时候把通知栏那个入口挂上，
        // 下次键盘收着时也能从下拉里直接开录。
        runCatching { VoiceResidentService.ensure(this) }
            .onFailure { Timber.w(it, "拉起常驻听写通知失败") }
        super.onCreate()
        Timber.d("onCreate")
        decorView = window.window!!.decorView
        contentView = decorView.findViewById(android.R.id.content)
        lastKnownConfig = Configuration(resources.configuration)
    }

    private fun handleRimeMessage(it: RimeMessage<*>) {
        when (it) {
            is RimeMessage.CommitTextMessage -> {
                if (!it.data.text.isNullOrEmpty()) {
                    commitText(it.data.text)
                }
            }

            is RimeMessage.InlinePreeditMessage -> {
                updateComposingText(it.data)
            }

            is RimeMessage.KeyMessage ->
                it.data.let msg@{
                    if (it.isVirtual) {
                        when (it.value.value) {
                            RimeKeyMapping.RimeKey_Return ->
                                if (it.modifiers.isReturnChord()) {
                                    sendDownUpKeyEvent(
                                        it.value.keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                } else {
                                    handleReturnKey()
                                }

                            else -> {
                                val keyCode = it.value.keyCode
                                if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                                    // recognized keyCode
                                    sendDownUpKeyEvent(
                                        keyCode,
                                        it.modifiers.metaState or meta(
                                            alt = it.modifiers.alt,
                                            shift = it.modifiers.shift,
                                            ctrl = it.modifiers.ctrl,
                                            meta = it.modifiers.meta,
                                        ),
                                    )
                                    if (it.modifiers.ctrl && keyCode == KeyEvent.KEYCODE_C) clearTextSelection()
                                } else {
                                    if (it.value.value > 0) {
                                        runCatching {
                                            commitText(Character.toString(it.value.value))
                                        }.getOrElse { t -> Timber.w(t, "Unhandled Virtual KeyEvent: $it") }
                                    } else {
                                        Timber.w("Unhandled Virtual KeyEvent: $it")
                                    }
                                }
                            }
                        }
                    } else {
                        val keyCode = it.value.keyCode
                        if (keyCode != KeyEvent.KEYCODE_UNKNOWN) {
                            // recognized keyCode
                            val eventTime = SystemClock.uptimeMillis()
                            if (it.modifiers.release) {
                                sendUpKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            } else {
                                sendDownKeyEvent(eventTime, keyCode, it.modifiers.metaState)
                            }
                        } else {
                            if (!it.modifiers.release && it.value.value > 0) {
                                runCatching {
                                    commitText(Character.toString(it.value.value))
                                }.getOrElse { t -> Timber.w(t, "Unhandled Rime KeyEvent: $it") }
                            } else {
                                Timber.w("Unhandled Rime KeyEvent: $it")
                            }
                        }
                    }
                }

            is RimeMessage.DeployMessage -> {
                if (it.data == RimeMessage.DeployMessage.State.Success) {
                    // The deployment may have refreshed the current theme's artifact.
                    val themeId = ThemeManager.prefs.selectedTheme.getValue()
                    lifecycleScope.launch { ThemeManager.selectTheme(themeId) }
                }
            }

            else -> {}
        }
    }

    private fun replaceInputView(scope: ThemeScope): InputView {
        val newInputView = InputView(this, rime, scope)
        setInputView(newInputView)
        inputDeviceManager.setInputView(newInputView)
        inputView = newInputView
        return newInputView
    }

    private fun replaceCandidateView(scope: ThemeScope): CandidatesView {
        val newCandidatesView = CandidatesView(this, rime, scope)
        contentView.removeView(candidatesView)
        contentView.addView(newCandidatesView)
        inputDeviceManager.setCandidatesView(newCandidatesView)
        candidatesView = newCandidatesView
        if (decorLocationUpdated) {
            candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
        } else {
            candidatesView?.updateCursorAnchor(contentSize)
        }
        return newCandidatesView
    }

    private fun replaceInputViews(scope: ThemeScope) {
        navBarManager.evaluate(window.window!!, inputDeviceManager.useVirtualKeyboard, scope.colors)
        replaceInputView(scope)
        replaceCandidateView(scope)
        inputView?.updateEnterKeyLabel(currentInputEditorInfo)
    }

    override fun onDestroy() {
        // 输入法都没了，听写会话没人接结果：停掉麦克风、清空待插入。
        VoiceSession.unbind()
        InputFeedbackManager.destroy()
        inputView = null
        recreateInputViewPrefs.forEach {
            it.unregisterOnChangeListener(recreateInputViewListener)
        }
        prefs.candidates.unregisterOnChangeListener(recreateCandidatesViewListener)
        ThemeManager.removeOnChangedListener(onThemeChangeListener)
        ColorManager.removeOnChangedListener(onColorChangeListener)
        AppearanceManager.removeOnChangedListener(onAppearanceChangeListener)
        // 常驻通知那条入口跟着输入法活：输入法都没了还挂着它，
        // 点下去也没有会话可用（透明跳板拉起的进程里没人接结果）。
        // 收掉，等下次输入法被拉起时再挂回去（见 onCreate）。
        runCatching { VoiceResidentService.stop(this) }
        super.onDestroy()
        unregisterReceiver(rimeIntentReceiver)
        RimeDaemon.destroySession(javaClass.name)
    }

    private fun handleReturnKey() {
        performEditorActionNow()
    }

    /**
     * 底行动作键（前往 / 搜索 / 发送 / 完成）。
     *
     * 组合中（输入框里还有下划线）这一下只做「确认」，不执行宿主动作：
     * 按 Rime 的 Return 语义把原始拼写原样上屏（`nihao` → `nihao`，英文/编码直接可用），
     * 不替用户选中文候选。组合结束后再按一次，才真正搜索 / 前往。
     * 这与 AgenBoard 的拼音确认一致：先把拼写交给用户，再决定要不要动作。
     */
    fun confirmCompositionAndAct() {
        if (!rime.run { statusCached }.isComposing) {
            performEditorActionNow()
            return
        }
        commitPinyinSpelling()
    }

    /** 候选行的 ✕ 和组合中的底行动作键都只确认拼写，不执行宿主动作。 */
    fun commitPinyinSpelling() {
        postRimeJob { commitRawInput() }
    }

    private fun performEditorActionNow() {
        currentInputEditorInfo.run {
            if (inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL ||
                imeOptions.hasFlag(EditorInfo.IME_FLAG_NO_ENTER_ACTION)
            ) {
                sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)
                return
            }
            if (!actionLabel.isNullOrEmpty() && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
                currentInputConnection.performEditorAction(actionId)
                return
            }
            when (val action = imeOptions and EditorInfo.IME_MASK_ACTION) {
                EditorInfo.IME_ACTION_UNSPECIFIED,
                EditorInfo.IME_ACTION_NONE,
                -> sendDownUpKeyEvents(KeyEvent.KEYCODE_ENTER)

                else -> currentInputConnection.performEditorAction(action)
            }
        }
    }

    /**
     * https://github.com/fcitx5-android/fcitx5-android/blob/fe3a618c8fd18842305d2f8ec2880fcc67ec1679/app/src/main/java/org/fcitx/fcitx5/android/input/FcitxInputMethodService.kt#L523-#L547
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        postRimeJob { clearComposition() }
        val keyboardUiModeMask = ActivityInfo.CONFIG_KEYBOARD or
            ActivityInfo.CONFIG_KEYBOARD_HIDDEN or
            ActivityInfo.CONFIG_UI_MODE
        val diff = lastKnownConfig.diff(newConfig)
        Timber.d("onConfigurationChanged diff=$diff")
        if (diff and keyboardUiModeMask != diff) {
            super.onConfigurationChanged(newConfig)
        }
        lastKnownConfig.setTo(newConfig)
    }

    private val contentSize = floatArrayOf(0f, 0f)
    private val decorLocation = floatArrayOf(0f, 0f)
    private val decorLocationInt = intArrayOf(0, 0)
    private var decorLocationUpdated = false

    private fun updateDecorLocation() {
        contentSize[0] = contentView.width.toFloat()
        contentSize[1] =
            if (inputDeviceManager.useVirtualKeyboard) {
                inputViewLocation[1].toFloat()
            } else {
                contentView.height.toFloat()
            }
        decorView.getLocationOnScreen(decorLocationInt)
        decorLocation[0] = decorLocationInt[0].toFloat()
        decorLocation[1] = decorLocationInt[1].toFloat()
        // contentSize and decorLocation can be completely wrong,
        // when measuring right after the very first onStartInputView() of an IMS' lifecycle
        if (contentSize[0] > 0 && contentSize[1] > 0) {
            decorLocationUpdated = true
        }
    }

    private val anchorPosition = RectF()

    override fun onUpdateCursorAnchorInfo(info: CursorAnchorInfo) {
        val bounds = info.getCharacterBounds(0)
        // update anchorPosition
        if (bounds == null) {
            // composing is disabled in target app or trime settings
            // use the position of the insertion marker instead
            anchorPosition.top = info.insertionMarkerTop
            anchorPosition.left = info.insertionMarkerHorizontal
            anchorPosition.bottom = info.insertionMarkerBottom
            anchorPosition.right = info.insertionMarkerHorizontal
        } else {
            // for different writing system (e.g. right to left languages),
            // we have to calculate the correct RectF
            val horizontal = if (candidatesView?.layoutDirection == View.LAYOUT_DIRECTION_RTL) bounds.right else bounds.left
            anchorPosition.top = bounds.top
            anchorPosition.left = horizontal
            anchorPosition.bottom = bounds.bottom
            anchorPosition.right = horizontal
        }
        if (!decorLocationUpdated) {
            updateDecorLocation()
        }
        if (anchorPosition.any(Float::isNaN)) {
            candidatesView?.updateCursorAnchor(contentSize)
            return
        }
        info.matrix.mapRect(anchorPosition)
        val (dX, dY) = decorLocation
        anchorPosition.offset(-dX, -dY)
        candidatesView?.updateCursorAnchor(anchorPosition, contentSize)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(
            oldSelStart,
            oldSelEnd,
            newSelStart,
            newSelEnd,
            candidatesStart,
            candidatesEnd,
        )
        cursorUpdateIndex += 1
        lastSelStart = newSelStart
        lastSelEnd = newSelEnd
        handleCursorUpdate(newSelStart, newSelEnd, candidatesStart, candidatesEnd, cursorUpdateIndex)
        inputView?.updateSelection(newSelStart, newSelEnd)
        englishSuggestJob?.cancel()
        updateEnglishSuggestions()
    }

    private fun handleCursorUpdate(
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
        updateIndex: Int,
    ) {
        if (newSelStart != newSelEnd) return
        if (candidatesStart == candidatesEnd) return
        if (newSelStart in candidatesStart..candidatesEnd) {
            val position = newSelStart - candidatesStart
            if (position != composingText.length) {
                postRimeJob {
                    if (updateIndex != cursorUpdateIndex) return@postRimeJob
                    Timber.d("handleCursorUpdate: move rime cursor to $position")
                    moveCursorPos(position)
                }
            }
        } else {
            Timber.d("handleCursorUpdate: clear composition")
            postRimeJob {
                clearComposition()
            }
        }
    }

    private val inputViewLocation = intArrayOf(0, 0)

    override fun onComputeInsets(outInsets: Insets) {
        if (inputDeviceManager.useVirtualKeyboard) {
            // 拼写条可见时按它的顶边算，让 App 让出那一条（否则会盖住底部输入框）
            val top = inputView?.imeContentTop()
            if (top != null) {
                inputViewLocation[1] = top
            } else {
                inputView?.keyboardView?.getLocationInWindow(inputViewLocation)
            }
            outInsets.apply {
                contentTopInsets = inputViewLocation[1]
                visibleTopInsets = inputViewLocation[1]
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        } else {
            val n = decorView.findViewById<View>(android.R.id.navigationBarBackground)?.height ?: 0
            val h = decorView.height - n
            outInsets.apply {
                contentTopInsets = h
                visibleTopInsets = h
                touchableInsets = Insets.TOUCHABLE_INSETS_VISIBLE
            }
        }
    }

    // always show InputView since we delegate CandidatesView's visibility to it
    @SuppressLint("MissingSuperCall")
    override fun onEvaluateInputViewShown() = true

    fun superEvaluateInputViewShown() = super.onEvaluateInputViewShown()

    override fun onCreateInputView(): View? {
        Timber.d("onCreateInputView")
        val scope = themeScope
        if (scope == null) {
            Timber.w("ThemeScope is not ready yet; deferring input view creation")
            deferInputViewUntilThemeReady()
            return null
        }
        replaceInputViews(scope)
        // We will call `setInputView` by ourselves. This is fine.
        return null
    }

    /**
     * 冷启动（装完第一次唤键盘）时 Rime 还没就绪，`ThemeManager.init()` 尚未执行，
     * [themeScope] 是 null，[onCreateInputView] 只能返回空。而主题就绪那一次
     * `fireChange` 又发生在 `onThemeChangeListener` 注册之前，没人会回来补建，
     * 结果就是键盘是空的，必须收起再唤一次才正常。
     *
     * 这里等主题就绪后自己把视图补上。只在键盘仍显示着的时候补——用户已经切走就别硬弹。
     */
    private fun deferInputViewUntilThemeReady() {
        if (deferredInputViewJob?.isActive == true) return
        deferredInputViewJob = lifecycleScope.launch {
            var polls = 0
            while (themeScope == null && polls < THEME_READY_MAX_POLLS) {
                delay(THEME_READY_POLL_MS)
                polls++
            }
            val scope = themeScope ?: run {
                Timber.w("ThemeScope never became ready; giving up on deferred input view")
                return@launch
            }
            if (!isInputViewShown()) return@launch
            Timber.d("ThemeScope is ready now; rebuilding the deferred input view")
            replaceInputViews(scope)
            requestShowSelf(0)
        }
    }

    override fun setInputView(view: View) {
        super.setInputView(view)
        val inputArea = contentView.findViewById<FrameLayout>(android.R.id.inputArea)
        inputArea.updateLayoutParams<ViewGroup.LayoutParams> {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        view.updateLayoutParams<ViewGroup.LayoutParams> {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
    }

    override fun onConfigureWindow(
        win: Window,
        isFullscreen: Boolean,
        isCandidatesOnly: Boolean,
    ) {
        win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    override fun onStartInput(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        composingText = ""
        lastSelStart = attribute.initialSelStart
        lastSelEnd = attribute.initialSelEnd
        justCommittedEnglishWord = null
        dismissedEnglishWord = null
        englishSuggestJob?.cancel()
        Timber.d("onStartInput: restarting=$restarting")
        val isNullType = attribute.inputType and InputType.TYPE_MASK_CLASS == InputType.TYPE_NULL
        postRimeJob {
            if (restarting) {
                // when input restarts in the same editor, clear previous composition
                clearComposition()
            }
            setNullInputType(isNullType)
        }
    }

    private val inlineSuggestions by prefs.general.inlineSuggestions

    @RequiresApi(Build.VERSION_CODES.R)
    override fun onCreateInlineSuggestionsRequest(uiExtras: Bundle): InlineSuggestionsRequest? {
        if (!inlineSuggestions || !inputDeviceManager.useVirtualKeyboard) return null
        val colors = themeScope?.colors ?: return null
        return InlineSuggestions.createRequest(this, colors)
    }

    @SuppressLint("NewApi")
    override fun onInlineSuggestionsResponse(response: InlineSuggestionsResponse): Boolean {
        if (!inputDeviceManager.useVirtualKeyboard) return false
        return inputView?.handleInlineSuggestions(response) == true
    }

    override fun onStartInputView(
        attribute: EditorInfo,
        restarting: Boolean,
    ) {
        Timber.d("onStartInputView: restarting=$restarting")
        InputFeedbackManager.startInput()
        postRimeJob {
            updateRimeOption(this)
        }
        val (useVirtualKeyboard, useCandidatesView) =
            inputDeviceManager.evaluateOnStartInputView(attribute, this)
        if (useVirtualKeyboard) {
            // 上次 onCreateInputView 时主题还没就绪的话，这里补建，别让键盘空着。
            if (inputView == null) {
                themeScope?.let { replaceInputViews(it) }
            }
            inputView?.startInput(attribute, restarting)
        }
        if (useCandidatesView) {
            if (currentInputConnection?.monitorCursorAnchor() != true) {
                if (!decorLocationUpdated) {
                    updateDecorLocation()
                }
                // anchor CandidatesView to bottom-left corner in case InputConnection does not
                // support monitoring CursorAnchorInfo
                candidatesView?.updateCursorAnchor(contentSize)
            }
        }
        // 键盘收起期间识别好的语音结果在会话里排着，展开后补插到光标处。
        if (VoiceSession.hasPending) {
            postOnMain { VoiceSession.flushPending(force = false) }
        }
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        Timber.d("onFinishInputView: finishingInput=$finishingInput")
        // 键盘收起后本地模型没有继续驻留的必要；下次展开/切本地会重新预热。
        VoiceSession.onImeHidden()
        decorLocationUpdated = false
        inputView?.dismissCandidateActionMenu()
        candidatesView?.dismissCandidateActionMenu()
        inputDeviceManager.onFinishInputView()
        currentInputConnection?.apply {
            finishComposingText()
            monitorCursorAnchor(false)
        }
        composingText = ""
        postRimeJob {
            clearComposition()
        }
        InputFeedbackManager.finishInput()
    }

    fun commitText(text: String) {
        val ic = currentInputConnection ?: return

        // when composing text equals commit content, finish composing text as-is
        if (composingText.isNotEmpty() && composingText == text) {
            ic.finishComposingText()
        } else {
            ic.commitText(text, 1)
        }
        lastCommittedText = text
        composingText = ""
        InputFeedbackManager.textCommitSpeak(text)
    }

    /**
     * 空格长按触控板：按步移动光标。
     *
     * 水平方向直接改选区，避免方向键被宿主的焦点导航吃掉；垂直方向拿不到可靠的
     * 排版信息，只在多行输入框里发 DPAD 上/下，让宿主自己按视觉行移动。
     */
    fun moveCursorBy(dx: Int, dy: Int): Boolean {
        if (dx == 0 && dy == 0) return false
        val ic = currentInputConnection ?: return false
        // 组合中的选区属于 Rime，硬改会把预编辑文本和候选状态拆散。
        if (rime.run { statusCached }.isComposing) return false

        var moved = false
        if (dx != 0) {
            val et = ic.getExtractedText(ExtractedTextRequest(), 0)
            val text = et?.text
            val selStart = et?.selectionStart ?: -1
            val selEnd = et?.selectionEnd ?: -1
            if (et != null && text != null && selStart >= 0 && selEnd >= 0) {
                var cursor =
                    if (selStart != selEnd) {
                        if (dx < 0) selStart else selEnd
                    } else {
                        selStart
                    }
                if (selStart == selEnd) {
                    repeat(abs(dx).coerceAtMost(MAX_TRACKPAD_STEPS)) {
                        cursor =
                            when {
                                dx > 0 && cursor < text.length ->
                                    cursor + Character.charCount(Character.codePointAt(text, cursor))

                                dx < 0 && cursor > 0 ->
                                    Character.offsetByCodePoints(text, cursor, -1)

                                else -> cursor
                            }
                    }
                }
                val target = et.startOffset + cursor
                moved = ic.setSelection(target, target)
                if (!moved) {
                    repeat(abs(dx).coerceAtMost(MAX_TRACKPAD_STEPS)) {
                        sendDownUpKeyEvent(if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT, 0)
                    }
                    moved = true
                }
            } else {
                repeat(abs(dx).coerceAtMost(MAX_TRACKPAD_STEPS)) {
                    sendDownUpKeyEvent(if (dx > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT, 0)
                }
                moved = true
            }
        }

        if (dy != 0) {
            val info = currentInputEditorInfo ?: return moved
            val multiline =
                (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
                    (info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
            if (multiline) {
                var remaining = abs(dy).coerceAtMost(MAX_TRACKPAD_VERTICAL_STEPS)
                while (remaining-- > 0) {
                    // 光标已经在整段文本的头/尾时不要再发方向键，否则宿主会把焦点
                    // 移出输入框，键盘跟着收起。
                    val current = ic.getExtractedText(ExtractedTextRequest(), 0)
                    val start = current?.selectionStart ?: -1
                    val length = current?.text?.length ?: -1
                    if (start >= 0 && length >= 0 && ((dy < 0 && start == 0) || (dy > 0 && start == length))) break
                    sendDownUpKeyEvent(if (dy > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP, 0)
                    moved = true
                }
            }
        }
        return moved
    }

    /**
     * 语音结果现在能不能落到输入框。
     *
     * 键盘收起（切到别的 App）时先不插：输入连接可能已经失效，而且用户未必
     * 还想把语音塞进那个框；[VoiceSession] 会先排队，下次展开再落。
     */
    fun isVoiceTargetReady(): Boolean = isInputViewShown && currentInputConnection != null

    /**
     * 用户正在拼写、但明确要语音结果先落（切回语音面板 / 开始新录音）时：
     * 先把已经打出来的这截组合收尾，再让会话插入语音文本。
     *
     * 用 `finishComposingText` 而不是 `clearComposition`：用户手动拼到一半的字
     * 至少留在输入框里，不能因为语音来了就被抹掉。
     */
    fun finishComposingForVoice() {
        currentInputConnection?.finishComposingText()
        composingText = ""
        postRimeJob { clearComposition() }
    }

    /**
     * Constructs a meta state integer flag which can be used for setting the `metaState` field when sending a KeyEvent
     * to the input connection. If this method is called without a meta modifier set to true, the default value `0` is
     * returned.
     *
     * @param ctrl Set to true to enable the CTRL meta modifier. Defaults to false.
     * @param alt Set to true to enable the ALT meta modifier. Defaults to false.
     * @param shift Set to true to enable the SHIFT meta modifier. Defaults to false.
     *
     * @return An integer containing all meta flags passed and formatted for use in a [KeyEvent].
     */
    fun meta(
        alt: Boolean = false,
        ctrl: Boolean = false,
        shift: Boolean = false,
        meta: Boolean = false,
        sym: Boolean = false,
    ): Int {
        var metaState = 0
        if (alt) metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        if (ctrl) metaState = metaState or KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        if (shift) metaState = metaState or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        if (meta) metaState = metaState or KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        if (sym) metaState = metaState or KeyEvent.META_SYM_ON
        return metaState
    }

    private fun sendDownKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                eventTime,
                KeyEvent.ACTION_DOWN,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    private fun sendUpKeyEvent(
        eventTime: Long,
        keyEventCode: Int,
        metaState: Int = 0,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        return ic.sendKeyEvent(
            KeyEvent(
                eventTime,
                SystemClock.uptimeMillis(),
                KeyEvent.ACTION_UP,
                keyEventCode,
                0,
                metaState,
                KeyCharacterMap.VIRTUAL_KEYBOARD,
                0,
                KeyEvent.FLAG_SOFT_KEYBOARD or KeyEvent.FLAG_KEEP_TOUCH_MODE,
                InputDevice.SOURCE_KEYBOARD,
            ),
        )
    }

    /**
     * Same as [InputMethodService.sendDownUpKeyEvents] but also allows to set meta state.
     *
     * @param keyEventCode The key code to send, use a key code defined in Android's [KeyEvent].
     * @param metaState Flags indicating which meta keys are currently pressed.
     *
     * @return True on success, false if an error occurred or the input connection is invalid.
     */
    fun sendDownUpKeyEvent(
        keyEventCode: Int,
        metaState: Int = meta(),
    ): Boolean {
        val eventTime = SystemClock.uptimeMillis()
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendDownKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        sendDownKeyEvent(eventTime, keyEventCode, metaState)
        sendUpKeyEvent(eventTime, keyEventCode, metaState)
        if (metaState and KeyEvent.META_SYM_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SYM)
        }
        if (metaState and KeyEvent.META_META_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_META_LEFT)
        }
        if (metaState and KeyEvent.META_SHIFT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_SHIFT_LEFT)
        }
        if (metaState and KeyEvent.META_CTRL_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_CTRL_LEFT)
        }
        if (metaState and KeyEvent.META_ALT_ON != 0) {
            sendUpKeyEvent(eventTime, KeyEvent.KEYCODE_ALT_LEFT)
        }
        if (rime.run { statusCached }.isAsciiMode && isEnglishSuggestionTriggerKey(keyEventCode)) {
            scheduleEnglishSuggestionsRefresh()
        }
        return true
    }

    private fun isEnglishSuggestionTriggerKey(keyCode: Int): Boolean =
        keyCode in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z ||
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 ||
            keyCode == KeyEvent.KEYCODE_DEL ||
            keyCode == KeyEvent.KEYCODE_SPACE

    private fun scheduleEnglishSuggestionsRefresh() {
        englishSuggestJob?.cancel()
        englishSuggestJob =
            lifecycleScope.launch {
                delay(45)
                updateEnglishSuggestions()
            }
    }

    private fun forwardKeyEvent(event: KeyEvent): Boolean {
        val keyVal = KeyValue.fromKeyEvent(event)
        if (keyVal.value != RimeKeyMapping.RimeKey_VoidSymbol) {
            val modifiers = KeyModifiers.fromKeyEvent(event)
            postRimeJob {
                processKey(keyVal, modifiers, isVirtual = false)
            }
            return true
        }
        Timber.d("Skipped KeyEvent: $event")
        return false
    }

    override fun onKeyDown(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean {
        if (inputDeviceManager.evaluateOnKeyDown(event, this)) {
            decorLocationUpdated = false
            forceShowSelf()
        }
        return forwardKeyEvent(event) || super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(
        keyCode: Int,
        event: KeyEvent,
    ): Boolean = forwardKeyEvent(event) || super.onKeyUp(keyCode, event)

    // Added in API level 14, deprecated in 29
    // it's needed because editors still use it even on API 36
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onViewClicked(focusChanged: Boolean) {
        super.onViewClicked(focusChanged)
        inputDeviceManager.evaluateOnViewClicked(this)
    }

    @RequiresApi(34)
    override fun onUpdateEditorToolType(toolType: Int) {
        super.onUpdateEditorToolType(toolType)
        inputDeviceManager.evaluateOnUpdateEditorToolType(toolType, this)
    }

    fun switchToPrevIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToPreviousInputMethod()
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToLastInputMethod(window.window!!.attributes.token)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the previous IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun switchToNextIme() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                switchToNextInputMethod(false)
            } else {
                @Suppress("DEPRECATION")
                inputMethodManager.switchToNextInputMethod(window.window!!.attributes.token, false)
            }
        } catch (e: Exception) {
            Timber.e(e, "Unable to switch to the next IME.")
            inputMethodManager.showInputMethodPicker()
        }
    }

    fun shareText(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val ic = currentInputConnection ?: return false
            val cs = ic.getSelectedText(0)
            if (cs == null) ic.performContextMenuAction(android.R.id.selectAll)
            return ic.performContextMenuAction(android.R.id.shareText)
        }
        return false
    }

    /** 編輯操作 */
    fun hookKeyboard(
        code: Int,
        mask: Int,
    ): Boolean {
        val ic = currentInputConnection ?: return false
        // 没按下 Ctrl 键
        if (mask != KeyEvent.META_CTRL_ON) {
            return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (prefs.keyboard.hookCtrlZY.getValue()) {
                when (code) {
                    KeyEvent.KEYCODE_Y -> return ic.performContextMenuAction(android.R.id.redo)
                    KeyEvent.KEYCODE_Z -> return ic.performContextMenuAction(android.R.id.undo)
                }
            }
        }

        when (code) {
            KeyEvent.KEYCODE_A -> {
                // 全选
                return if (prefs.keyboard.hookCtrlA.getValue()) {
                    ic.performContextMenuAction(android.R.id.selectAll)
                } else {
                    false
                }
            }

            KeyEvent.KEYCODE_X -> {
                // 剪切
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) return ic.performContextMenuAction(android.R.id.cut)
                    }
                }
                Timber.w("hookKeyboard cut fail")
                return false
            }

            KeyEvent.KEYCODE_C -> {
                // 复制
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        if (et.selectionStart != et.selectionEnd) {
                            ic.performContextMenuAction(android.R.id.copy).also { result ->
                                if (result) {
                                    clearTextSelection()
                                }
                                return result
                            }
                        }
                    }
                }
                Timber.w("hookKeyboard copy fail")
                return false
            }

            KeyEvent.KEYCODE_V -> {
                // 粘贴
                if (prefs.keyboard.hookCtrlCV.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et == null) {
                        Timber.d("hookKeyboard paste, et == null, try commitText")
                        val clipboardText = clipboardManager.primaryClip?.getItemAt(0)?.coerceToText(this)
                        if (ic.commitText(clipboardText, 1)) {
                            return true
                        }
                    } else if (ic.performContextMenuAction(android.R.id.paste)) {
                        return true
                    }
                    Timber.w("hookKeyboard paste fail")
                }
                return false
            }

            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionEnd)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
            }

            KeyEvent.KEYCODE_DPAD_LEFT ->
                if (prefs.keyboard.hookCtrlLR.getValue()) {
                    val etr = ExtractedTextRequest()
                    etr.token = 0
                    val et = ic.getExtractedText(etr, 0)
                    if (et != null) {
                        val moveTo = et.text.findSectionFrom(et.startOffset + et.selectionStart, true)
                        ic.setSelection(moveTo, moveTo)
                        return true
                    }
                }
        }
        return false
    }

    /**
     * 拼 / EN：英文跟中文不一样，不需要「确认」，所以英文只是把 ascii_mode 打开、
     * 字母直接上屏（输入框里不留组合下划线），候选由 [EnglishCompleter] 按前缀给。
     */
    fun switchInputLanguage(english: Boolean) {
        // 切语言时先处理正在拼的中文组合：
        // 切到英文（english = true）时，把当前组合里的原文（如拼音里打的大写 JACK 或忘切英文的字母）
        // 保留上屏而不是直接扔掉；切回中文或空组合时正常清空。
        justCommittedEnglishWord = null
        dismissedEnglishWord = null
        englishSuggestJob?.cancel()
        val pending = if (english) composingText else ""
        if (pending.isNotEmpty()) {
            currentInputConnection?.let { ic ->
                ic.beginBatchEdit()
                try {
                    ic.commitText(pending, 1)
                    composingText = ""
                } finally {
                    ic.endBatchEdit()
                }
            }
            VoiceSession.onComposingEnded()
        }
        postRimeJob {
            clearComposition()
            setRuntimeOption("ascii_mode", english)
        }
        // 切过去时先把上一种语言的拼写气泡收掉（英文气泡不在 Rime 组合里，
        // 不能等 clearComposition 来收）。候选由两个方向各自的消息接管。
        inputView?.clearComposingBar()
        if (english) {
            postOnMain { updateEnglishSuggestions() }
        } else {
            inputView?.clearEnglishSuggestions()
        }
    }

    /** 拼音候选行点中常用短语：就地替换输入框里的未上屏拼音，再异步清空 Rime 内部组合。 */
    fun commitQuickPhraseFromPinyin(text: String) {
        val ic = currentInputConnection ?: return
        // 先清零 composingText 并提交正文：随后异步 clearComposition() 回来的
        // InlinePreeditMessage("") 会看到本地与目标都为空，不会再去碰输入框。
        ic.beginBatchEdit()
        try {
            ic.commitText(text, 1)
            composingText = ""
        } finally {
            ic.endBatchEdit()
        }
        inputView?.clearComposingBar()
        postRimeJob { clearComposition() }
        VoiceSession.onComposingEnded()
    }

    /** 双击 JackVoice 从常用短语面板直接插入：不删光标前正文，同时压住 EN 下末尾字母段的重复联想。 */
    fun commitQuickPhraseDirect(text: String) {
        val ic = currentInputConnection ?: return
        ic.beginBatchEdit()
        try {
            ic.commitText(text, 1)
            composingText = ""
        } finally {
            ic.endBatchEdit()
        }
        dismissedEnglishWord = null
        englishSuggestJob?.cancel()
        justCommittedEnglishWord =
            text.takeLastWhile { it.code < 128 && it.isLetterOrDigit() }.ifEmpty { text }
        justCommittedEnglishAt = SystemClock.uptimeMillis()
        inputView?.clearEnglishSuggestions()
        inputView?.clearComposingBar()
        if (rime.run { statusCached }.isComposing) {
            postRimeJob { clearComposition() }
        }
        VoiceSession.onComposingEnded()
    }

    /**
     * 英文候选行点 ‹：绝对不删输入框里已经上屏的英文正文，只收起候选条和气泡退回主控栏。
     *
     * 记住当前词干，避免选区回调立刻又把候选弹出来；继续打字、退格或移光标后自动恢复。
     */
    fun dismissEnglishSuggestions() {
        val ic = currentInputConnection
        val word =
            ic?.let {
                runCatching { it.getTextBeforeCursor(32, 0)?.toString() }
                    .getOrNull()
                    .orEmpty()
                    .takeLastWhile { ch -> ch.code < 128 && ch.isLetterOrDigit() }
            }.orEmpty()
        dismissedEnglishWord = word.ifEmpty { null }
        englishSuggestJob?.cancel()
        inputView?.clearEnglishSuggestions()
    }

    private fun postOnMain(block: () -> Unit) {
        lifecycleScope.launch { block() }
    }

    /** 英文候选：读光标前词干，合并常用短语与词频前缀补全。 */
    fun updateEnglishSuggestions() {
        if (!rime.run { statusCached }.isAsciiMode) {
            inputView?.clearEnglishSuggestions()
            return
        }
        val ic = currentInputConnection ?: return
        val before = runCatching { ic.getTextBeforeCursor(32, 0)?.toString() }.getOrNull().orEmpty()
        val word = before.takeLastWhile { it.code < 128 && it.isLetterOrDigit() }
        val dismissed = dismissedEnglishWord
        if (dismissed != null) {
            if (word.equals(dismissed, ignoreCase = true)) {
                inputView?.clearEnglishSuggestions()
                return
            }
            dismissedEnglishWord = null
        }
        val committed = justCommittedEnglishWord
        if (committed != null) {
            // 提交后的第一次选区回调可能还读到删剩的词干（编辑器回读有延迟），
            // 所以「整词本身」和短时间内的「它的前缀」都不重新弹候选。
            val recent = SystemClock.uptimeMillis() - justCommittedEnglishAt < COMMIT_SUPPRESS_MS
            if (word.equals(committed, ignoreCase = true) ||
                (recent && word.isNotEmpty() && committed.startsWith(word, ignoreCase = true))
            ) {
                inputView?.clearEnglishSuggestions()
                return
            }
            justCommittedEnglishWord = null
        }
        if (word.isEmpty()) {
            inputView?.clearEnglishSuggestions()
            return
        }
        val phrases = QuickPhrases.match(this, word)
        val englishItems =
            if (word.all { it.isLetter() }) {
                EnglishCompleter.ensureLoaded(this)
                EnglishCompleter.complete(word)
            } else {
                emptyList()
            }
        val merged = QuickPhraseMatcher.mergeWithEnglish(englishItems, phrases)
        if (merged.items.isEmpty()) {
            inputView?.clearEnglishSuggestions()
            return
        }
        inputView?.showEnglishSuggestions(word, merged)
    }

    /**
     * 点英文候选或英文态常用短语：把刚打的词干原地替换成整词/短语正文。
     *
     * **绝对不能先 `deleteSurroundingText` 再 `commitText`**——当输入框里只有这几个词干字符时
     * （如小米全局搜索框里敲了 `wx`），第一步删除会瞬间把输入框删空，宿主 `TextWatcher` 立刻
     * 切回空态页并 `restartInput`，紧接着的 `commitText` 落到旧 Session 上直接被丢弃！
     *
     * 优先用单步原子替换（API 34+ `replaceText` → 通用 `setComposingRegion` + `commitText`），
     * 输入框内容直接从词干变成目标文本，永不经过空串中间态；拿不到光标坐标时才回退旧路径。
     */
    fun commitEnglishSuggestion(word: String) {
        val ic = currentInputConnection ?: return
        val before = runCatching { ic.getTextBeforeCursor(32, 0)?.toString() }.getOrNull().orEmpty()
        val stem = before.takeLastWhile { it.code < 128 && it.isLetterOrDigit() }
        val cursorEnd = resolveCollapsedCursorEnd(ic)

        ic.beginBatchEdit()
        try {
            when {
                stem.isEmpty() -> ic.commitText(word, 1)

                cursorEnd != null && cursorEnd >= stem.length -> {
                    val start = cursorEnd - stem.length
                    val replacedAtomically =
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                            runCatching { ic.replaceText(start, cursorEnd, word, 1, null) }.getOrDefault(false)
                    if (!replacedAtomically) {
                        ic.setComposingRegion(start, cursorEnd)
                        ic.commitText(word, 1)
                    }
                }

                else -> {
                    ic.deleteSurroundingText(stem.length, 0)
                    ic.commitText(word, 1)
                }
            }
        } finally {
            ic.endBatchEdit()
        }
        dismissedEnglishWord = null
        englishSuggestJob?.cancel()
        justCommittedEnglishWord =
            word.takeLastWhile { it.code < 128 && it.isLetterOrDigit() }.ifEmpty { word }
        justCommittedEnglishAt = SystemClock.uptimeMillis()
        inputView?.clearEnglishSuggestions()
    }

    /** 取当前无选区折叠光标的绝对下标；优先问输入框实时取，取不到时退回最近一次选区回调。 */
    private fun resolveCollapsedCursorEnd(ic: InputConnection): Int? {
        val et = runCatching { ic.getExtractedText(ExtractedTextRequest(), 0) }.getOrNull()
        if (et != null && et.selectionStart >= 0 && et.selectionStart == et.selectionEnd) {
            return et.startOffset + et.selectionEnd
        }
        if (lastSelStart >= 0 && lastSelStart == lastSelEnd) {
            return lastSelEnd
        }
        return null
    }

    fun clearTextSelection() {
        val ic = currentInputConnection ?: return
        val etr = ExtractedTextRequest().apply { token = 0 }
        val et = currentInputConnection.getExtractedText(etr, 0)
        et?.let {
            if (it.selectionStart != it.selectionEnd) {
                ic.setSelection(it.selectionEnd, it.selectionEnd)
            }
        }
    }

    internal fun updateComposingText(text: String) {
        val ic = currentInputConnection ?: return
        // 宿主输入框（特别是桌面全局搜索 / 抽屉搜索）按拼音连续缩写匹配本地 App（如 pdd → 拼多多、jd → 京东、cl → Clock）。
        // Rime 的 preedit 会在音节间插入分音空格（「p d d」、「j d」），导致搜索框将它们视为离散单词而无法命中应用。
        // 因此送进输入框的预输入文本必须剥离分音空格，保持连续字符；气泡（ComposingBarView）仍保留原始分音以利人眼阅读。
        val hostText = text.replace(" ", "")
        ic.beginBatchEdit()
        if (composingText.isNotEmpty() || hostText.isNotEmpty()) {
            if (!ic.getSelectedText(0).isNullOrEmpty()) {
                ic.deleteSurroundingText(1, 0)
            }
            ic.setComposingText(hostText, 1)
            if (hostText.isEmpty()) {
                ic.finishComposingText()
            }
        }
        composingText = hostText
        // 顶栏左边那截拼写气泡显示带分音的拼写，方便人眼阅读；
        // 输入框内则是无空格的连续预编辑（带下划线组合态）。
        inputView?.onComposingTextChanged(text)
        ic.endBatchEdit()
        // 这一轮拼写结束（选完候选 / 清空）：等着的语音结果现在可以插到光标处了。
        if (hostText.isEmpty()) {
            VoiceSession.onComposingEnded()
        }
    }

    fun getActiveText(type: Int): String {
        val rimeComposition = rime.run { compositionCached }
        val selected = currentInputConnection?.getSelectedText(0)?.toString()
        val commitPreview = rimeComposition.commitTextPreview
        val preedit = rimeComposition.preedit ?: ""
        val beforeCursor = getTextAroundCursor(1024, before = true) ?: ""
        val afterCursor = getTextAroundCursor(before = false) ?: ""
        val lastCommitted = lastCommittedText

        return sequenceOf(
            when (type) {
                2 -> preedit
                3 -> selected
                4 -> beforeCursor
                1 -> lastCommitted
                else -> null
            },
            commitPreview,
            selected,
            lastCommitted,
            beforeCursor,
            afterCursor,
        )
            .firstOrNull { it?.isNotEmpty() == true } ?: ""
    }

    private fun getTextAroundCursor(
        initialStep: Int = 1024,
        before: Boolean,
    ): String? {
        val ic = currentInputConnection ?: return null
        var step = initialStep
        while (true) {
            val text = (if (before) ic.getTextBeforeCursor(step, 0) else ic.getTextAfterCursor(step, 0)) ?: return ""
            if (text.length < step) return text.toString()
            step *= 2
        }
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    private var showingDialog: Dialog? = null

    fun showDialog(dialog: Dialog) {
        showingDialog?.dismiss()
        dialog.window?.also {
            it.attributes.apply {
                token = decorView.windowToken
                type = WindowManager.LayoutParams.TYPE_APPLICATION_ATTACHED_DIALOG
            }
            it.addFlags(
                WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_DIM_BEHIND,
            )
            it.setDimAmount(styledFloat(android.R.attr.backgroundDimAmount))
        }
        dialog.setOnDismissListener {
            showingDialog = null
        }
        dialog.show()
        showingDialog = dialog
    }
}

/**
 * A virtual Return carrying shift, control, alt, or meta is a key chord and is
 * forwarded with the modifier keys. Caps Lock or Num Lock alone is not.
 */
internal fun KeyModifiers.isReturnChord(): Boolean = shift || ctrl || alt || meta
