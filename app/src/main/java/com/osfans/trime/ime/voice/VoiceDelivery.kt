/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

/**
 * 这一轮录音是**从哪儿发起的**。
 *
 * 判定看发起，不看结束：从通知栏起头的那一轮，用户一开始就没打算往哪个输入框里插，
 * 只是想省掉「先激活键盘」这一步。所以发起来源要整轮记住，
 * 不能被中途的一次点击冲掉——[VoiceSession.start] 每次开录都重新记。
 */
enum class VoiceOrigin {
    /** 语音面板上的麦克风键 / 键盘顶栏 🎙。人守在输入框边上，等着接字。 */
    Panel,

    /** 通知栏那条「点一下就开始说话」。人没在看任何输入框。 */
    Notification,
}

/**
 * 这一轮录音是怎么结束的。
 *
 * 除了「用户按了哪儿」，还要分出一件更重要的事：**用户到底做没做选择**。
 */
enum class VoiceStopSource {
    /** 输入法面板上的麦克风键 / 顶栏 🎙。用户此刻正看着键盘，想打字。 */
    Panel,

    /** 通知栏那条「正在聆听」的卡片或「完成」按钮。用户没在看键盘，多半只是记一下。 */
    Notification,

    /**
     * 用户没按任何东西，是外部把这一轮结束了：来电抢走音频焦点、引擎出错、
     * 等终稿超时、状态残留自愈。
     *
     * 这些路径上**不能替用户表态**。以前它们一律记成 [Panel]，
     * 于是「通知栏起头 + 一通电话打断」会被判成「用户想去插字」——
     * 而那一刻他根本没看屏幕。
     */
    Interrupted,
}

/**
 * 一段识别好的文字，最后该落到哪里。
 *
 * ## 为什么这件事需要一个显式判断
 *
 * 原来只有一条路：能拿到光标就插，拿不到就排队等下次光标（`pending`）。
 * 问题出在「拿不到」的两种原因被混成了一种：
 *
 * - 键盘收着、用户还想着那个输入框 → 排队是对的；
 * - 用户是**从通知栏**按的停 → 他根本没打算往哪儿插，排队的结果是
 *   下次随便打开哪个输入框，这段话就自己落进去（实测会插进另一个 App 的搜索框）。
 *
 * 所以这里把「用户想要什么」和「现在能不能插」拆成两步：
 * 来源决定意图，光标只决定能不能兑现。兑现不了的退到剪贴板——
 * 用户自己决定粘到哪，总比替他猜一个位置好。
 *
 * ## 「进待办」是另一回事
 *
 * 落点（插 / 复制）和「要不要记成待办」是两套判断，别混在一起：
 * 待办只认**两头都在通知栏**那一轮，见 [shouldFileAsMemo]。
 * 那一轮的文字照样复制到剪贴板——两条路一起走，谁也不占谁。
 *
 * ## 历史永远是底
 *
 * 两个分支都**不表示丢字**：文字和音频在 [VoiceEngine] 的 `archive()` 里
 * 早就写进历史了，用户随时能在历史页看到、复制、重听。
 */
enum class VoiceDelivery {
    /** 直接插进当前光标。 */
    Insert,

    /** 复制到剪贴板，由用户自己粘贴。历史照旧。 */
    Copy,
    ;

    companion object {
        /**
         * @param source 这一轮是怎么结束的
         * @param targetReady 现在有没有可用的光标（键盘展开 + 输入连接还在）
         * @param origin 这一轮是从哪儿发起的。只有 [VoiceStopSource.Interrupted]
         *               会用到它：被打断时，发起来源决定「他本来想不想要插字」。
         */
        fun resolve(
            source: VoiceStopSource,
            targetReady: Boolean,
            origin: VoiceOrigin = VoiceOrigin.Panel,
        ): VoiceDelivery = when {
            // 从通知栏停的：不管有没有光标都不插。用户没在看键盘，
            // 说明他要的是「记下来」，不是「打进这个框」。
            source == VoiceStopSource.Notification -> Copy

            // 通知栏起头、又被外部打断的：用户从头到尾没表示过「我要往框里插」。
            // 电话挂断之后光标可能恰好还在那个框里，但那不等于他的意思——
            // 复制是可逆的，插入不是。
            origin == VoiceOrigin.Notification && source == VoiceStopSource.Interrupted -> Copy

            // 其余的（含面板起头被电话打断，那是他本来就守着输入框的）：
            // 键盘已经收起就没有可靠落点，退到剪贴板。不排队的理由见类注释最后一段。
            !targetReady -> Copy

            else -> Insert
        }

        /**
         * 这一轮该不该记成待办。
         *
         * 规则：**从通知栏发起，也在通知栏结束**。
         *
         * 只看发起不够。用户从通知栏起头常常只是图省事（不用先找个输入框、
         * 把键盘叫出来），说着说着人回到了某个框里、在面板上按停，
         * 那他这时候要的显然是插字。反过来，从面板起头再拉通知栏按停的，
         * 也只是顺手，不该被塞进待办里。
         *
         * 两头都在通知栏，才说明**全程没人守着输入框**——这一轮就是「想起来一件事」。
         *
         * 唯一的例外是 [VoiceStopSource.Interrupted]：电话打进来、引擎断了，
         * 用户根本没做选择。这种情况下他没有表示「我要插字」，
         * 通知栏起头的那一轮照记待办，别让一通电话把事弄丢。
         *
         * @param origin 发起来源
         * @param source 结束来源
         * @param hasText 有没有识别出文字。空文本不产生空待办。
         */
        fun shouldFileAsMemo(
            origin: VoiceOrigin,
            source: VoiceStopSource,
            hasText: Boolean,
        ): Boolean = hasText && origin == VoiceOrigin.Notification && source != VoiceStopSource.Panel
    }
}
