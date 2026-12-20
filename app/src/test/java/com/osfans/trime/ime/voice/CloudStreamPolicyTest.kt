/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe

class CloudStreamPolicyTest :
    BehaviorSpec({
        Given("录音中途断网的重连退避节奏") {
            Then("先积极试探，再平滑退避到 8 秒上限") {
                CloudStreamPolicy.reconnectDelayMs(0) shouldBe 1_500L
                CloudStreamPolicy.reconnectDelayMs(1) shouldBe 3_000L
                CloudStreamPolicy.reconnectDelayMs(2) shouldBe 5_000L
                CloudStreamPolicy.reconnectDelayMs(3) shouldBe 8_000L
                CloudStreamPolicy.reconnectDelayMs(10) shouldBe 8_000L
            }
        }

        Given("停录后剩余未上传音频的动态超时预算") {
            Then("已经全部上传完时只给发末包等终稿的预算") {
                CloudStreamPolicy.stopUploadTimeoutMs(0L) shouldBe CloudStreamPolicy.FINAL_WAIT_AFTER_EOS_MS
            }

            Then("有待补传音频时按时长动态放宽并钳制在 12s..45s") {
                val tenSecBytes = 10L * VoiceAudio.BYTES_PER_SECOND
                val budget10s = CloudStreamPolicy.stopUploadTimeoutMs(tenSecBytes)
                budget10s shouldBeGreaterThanOrEqual 12_000L
                budget10s shouldBeLessThanOrEqual 20_000L

                val threeMinBytes = 180L * VoiceAudio.BYTES_PER_SECOND
                CloudStreamPolicy.stopUploadTimeoutMs(threeMinBytes) shouldBe 45_000L
            }
        }

        Given("绝不拿中途断流的前半截残文冒充完整终稿上屏") {
            Then("只有连接健康且全部音频发完末包且文字非空才允许用一遍结果兜底") {
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = true,
                    allAudioSent = true,
                    partialText = "整段完整的话",
                ) shouldBe true
            }

            Then("中途断流（streamHealthy=false）即使残留前半段文字也不得上屏") {
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = false,
                    allAudioSent = true,
                    partialText = "前半段残缺文字",
                ) shouldBe false
            }

            Then("缓冲还没送完（allAudioSent=false）时不得拿半截文字上屏") {
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = true,
                    allAudioSent = false,
                    partialText = "还在追赶中的半截字",
                ) shouldBe false
            }

            Then("空白文本不算有效兜底") {
                CloudStreamPolicy.canUsePartialFallback(
                    streamHealthy = true,
                    allAudioSent = true,
                    partialText = "   ",
                ) shouldBe false
            }
        }

        Given("上传补传进度计算与面板中央状态展示") {
            Then("上传阶段落在 0..0.92，发完末包固定为 0.95") {
                CloudStreamPolicy.uploadProgress(0L, 32_000L, eosSent = false) shouldBe 0f
                CloudStreamPolicy.uploadProgress(16_000L, 32_000L, eosSent = false) shouldBe 0.46f
                CloudStreamPolicy.uploadProgress(32_000L, 32_000L, eosSent = true) shouldBe 0.95f
            }

            Then("面板 Thinking 状态有上传进度时展示同步上传百分比") {
                VoiceCenterStatus.resolve(
                    state = VoiceState.Thinking,
                    previewVisible = false,
                    retrying = false,
                    retryProgress = 0f,
                    trackpadActive = false,
                    message = null,
                    partialChars = 0,
                    uploadProgress = 0.55f,
                ) shouldBe "正在同步上传录音 55%…"

                VoiceCenterStatus.resolve(
                    state = VoiceState.Thinking,
                    previewVisible = false,
                    retrying = false,
                    retryProgress = 0f,
                    trackpadActive = false,
                    message = null,
                    partialChars = 0,
                    uploadProgress = 0.95f,
                ) shouldBe "录音已上传，正在整理文字…"

                VoiceCenterStatus.thinkingHint(partialChars = 0, catchingUpUpload = true) shouldBe
                    "再点一下先收起，联网后自动补转"
            }
        }

        Given("常驻 VPN（如 Clash Meta）在隧道断网时的物理传输判定与边缘触发") {
            Then("只有空壳 VPN 而无底层蜂窝/Wi-Fi 物理传输时必须判为离线") {
                VoiceNetwork.isCapabilitiesOnline(
                    hasInternet = true,
                    hasVpn = true,
                    hasPhysicalTransport = false,
                ) shouldBe false
            }

            Then("VPN 且带有底层蜂窝/Wi-Fi 传输时判为在线") {
                VoiceNetwork.isCapabilitiesOnline(
                    hasInternet = true,
                    hasVpn = true,
                    hasPhysicalTransport = true,
                ) shouldBe true
            }

            Then("同一网络上普通能力抖动不重复触发恢复，只有离线→在线或切换网络时触发") {
                VoiceNetwork.shouldNotifyRecovery(
                    wasOnline = false,
                    nowOnline = true,
                    prevSignature = null,
                    nowSignature = "143:10",
                ) shouldBe true

                // 同一条 CELLULAR|VPN 上带宽估值变化，不误触发
                VoiceNetwork.shouldNotifyRecovery(
                    wasOnline = true,
                    nowOnline = true,
                    prevSignature = "143:10",
                    nowSignature = "143:10",
                ) shouldBe false

                // 蜂窝切换到 Wi-Fi（transport bits 变化），触发恢复
                VoiceNetwork.shouldNotifyRecovery(
                    wasOnline = true,
                    nowOnline = true,
                    prevSignature = "143:10",
                    nowSignature = "143:9",
                ) shouldBe true
            }
        }
    })
