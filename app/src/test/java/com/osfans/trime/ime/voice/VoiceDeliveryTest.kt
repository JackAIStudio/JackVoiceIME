/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe

/**
 * 一段识别好的文字最后落到哪儿、要不要记成待办。
 *
 * 落点这套规则以前是不存在的——只有「有光标就插、没有就排队等下次光标」。
 * 于是从通知栏按停的人（他只是想记一下）会在下次随便打开某个输入框时
 * 被自动插入，实测会落进另一个 App 的搜索框。这里把组合钉死，
 * 免得以后又有人把 `Copy` 改回 `pending`。
 */
class VoiceDeliveryTest :
    BehaviorSpec({
        fun resolve(
            source: VoiceStopSource,
            targetReady: Boolean,
        ) = VoiceDelivery.resolve(source, targetReady)

        Given("在语音面板上按停，键盘还开着、光标也在") {
            Then("直接插进光标") {
                resolve(VoiceStopSource.Panel, targetReady = true) shouldBe VoiceDelivery.Insert
            }
        }

        Given("在语音面板上按停，但键盘已经收了") {
            Then("退到剪贴板，不排队等下次光标") {
                // 排队会在下次打开任意输入框时插进去，那时候用户早就忘了这段话。
                resolve(VoiceStopSource.Panel, targetReady = false) shouldBe VoiceDelivery.Copy
            }
        }

        Given("从通知栏按停") {
            Then("光标在也复制，不插") {
                // 用户没在看键盘，说明他要的是「记下来」，不是「打进这个框」。
                resolve(VoiceStopSource.Notification, targetReady = true) shouldBe VoiceDelivery.Copy
            }

            Then("光标不在也复制") {
                resolve(VoiceStopSource.Notification, targetReady = false) shouldBe VoiceDelivery.Copy
            }
        }

        Given("在 App 首页或全屏实时界面按停") {
            Then("光标在也留在实时界面，不插不覆盖剪贴板") {
                resolve(VoiceStopSource.App, targetReady = true) shouldBe VoiceDelivery.Stay
            }

            Then("光标不在也留在实时界面") {
                resolve(VoiceStopSource.App, targetReady = false) shouldBe VoiceDelivery.Stay
            }

            Then("从通知栏起头但在 App 里看完实时文字点停，也留在界面") {
                VoiceDelivery.resolve(
                    VoiceStopSource.App,
                    targetReady = true,
                    origin = VoiceOrigin.Notification,
                ) shouldBe VoiceDelivery.Stay
            }
        }

        Given("被外部打断（来电、引擎断开）") {
            Then("面板起头、有光标：照旧插进去") {
                // 他本来就守着这个输入框，电话挂断不是他的错，字该落在原地。
                resolve(VoiceStopSource.Interrupted, targetReady = true) shouldBe VoiceDelivery.Insert
            }

            Then("通知栏起头、有光标也不插，只复制") {
                // 他从头到尾没表示过要往哪个框里插。复制是可逆的，插入不是。
                VoiceDelivery.resolve(
                    VoiceStopSource.Interrupted,
                    targetReady = true,
                    origin = VoiceOrigin.Notification,
                ) shouldBe VoiceDelivery.Copy
            }

            Then("App 首页起头、有光标也不插，只复制") {
                VoiceDelivery.resolve(
                    VoiceStopSource.Interrupted,
                    targetReady = true,
                    origin = VoiceOrigin.App,
                ) shouldBe VoiceDelivery.Copy
            }
        }
    })

/**
 * 哪一轮算待办。
 *
 * 规矩只有一条：**从通知栏起头、也在通知栏结束**。
 * 手机上的两个入口语义完全不同——点键盘上的麦克风是「我要往这个框里打字」，
 * 拉通知栏点一下是「我人在外面，想起来一件事」。
 */
class VoiceMemoFilingTest :
    BehaviorSpec({
        fun file(
            origin: VoiceOrigin,
            source: VoiceStopSource,
            hasText: Boolean = true,
        ) = VoiceDelivery.shouldFileAsMemo(origin, source, hasText)

        Given("两头都在通知栏") {
            Then("记成待办") {
                file(VoiceOrigin.Notification, VoiceStopSource.Notification) shouldBe true
            }

            Then("没识别出文字就不记，别留一条空待办") {
                file(VoiceOrigin.Notification, VoiceStopSource.Notification, hasText = false) shouldBe false
            }
        }

        Given("通知栏起头，但用户在面板上按停") {
            Then("不记待办——他后来还是回到输入框边上，那就是想插字") {
                file(VoiceOrigin.Notification, VoiceStopSource.Panel) shouldBe false
            }
        }

        Given("通知栏起头，用户在 App 实时界面按停") {
            Then("沿用通知栏进待办规则") {
                file(VoiceOrigin.Notification, VoiceStopSource.App) shouldBe true
            }
        }

        Given("App 首页起头") {
            Then("App 结束：不自动进待办，界面给手动「记为待办」按钮") {
                file(VoiceOrigin.App, VoiceStopSource.App) shouldBe false
            }

            Then("通知栏结束也不自动进待办") {
                file(VoiceOrigin.App, VoiceStopSource.Notification) shouldBe false
            }

            Then("中途被打断也不自动进待办") {
                file(VoiceOrigin.App, VoiceStopSource.Interrupted) shouldBe false
            }
        }

        Given("面板起头") {
            Then("面板结束：不记，那是正常及时输入") {
                file(VoiceOrigin.Panel, VoiceStopSource.Panel) shouldBe false
            }

            Then("半路拉通知栏按停也不记，只是顺手") {
                file(VoiceOrigin.Panel, VoiceStopSource.Notification) shouldBe false
            }

            Then("切回 App 点停也不记") {
                file(VoiceOrigin.Panel, VoiceStopSource.App) shouldBe false
            }
        }

        Given("通知栏起头，中途被电话打断") {
            Then("照记——用户没做选择，不能让一通电话把这件事弄丢") {
                file(VoiceOrigin.Notification, VoiceStopSource.Interrupted) shouldBe true
            }
        }

        Given("面板起头，中途被打断") {
            Then("不记——这一轮他本来就是来打字的") {
                file(VoiceOrigin.Panel, VoiceStopSource.Interrupted) shouldBe false
            }
        }
    })
