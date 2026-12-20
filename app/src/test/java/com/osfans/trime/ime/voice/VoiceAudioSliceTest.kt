/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import io.kotest.core.spec.style.BehaviorSpec
import io.kotest.matchers.shouldBe
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files

class VoiceAudioSliceTest :
    BehaviorSpec({
        Given("边录边写 WAV 文件并按偏移切片读取（模拟弱网重连追赶上传）") {
            Then("录制中按偏移切片读取不破坏写入指针，收尾后与最终 WAV 逐字节一致") {
                val dir = Files.createTempDirectory("jackvoice-audio-test").toFile()
                try {
                    val temp = File(dir, "sample.wav.part")
                    val writer = VoiceAudio.Writer(temp, "sample.wav")

                    val expected = ByteArrayOutputStream()
                    // 先写 5 块（模拟隧道里缓冲的 500ms）
                    for (blockIdx in 0 until 5) {
                        val chunk = ByteArray(3_200) { i -> ((blockIdx * 31 + i) and 0xff).toByte() }
                        writer.write(chunk)
                        expected.write(chunk)
                    }
                    writer.writtenPcmBytes() shouldBe 16_000L

                    // 模拟网络恢复：从 offset=0 追赶读前 3 块
                    val caughtUp = ByteArrayOutputStream()
                    var offset = 0L
                    repeat(3) {
                        val slice = writer.readPcmSlice(offset, 3_200)!!
                        caughtUp.write(slice)
                        offset += slice.size
                    }
                    offset shouldBe 9_600L

                    // 同时录音线程继续写入第 6、7 块（检验 readPcmSlice 不会干扰 write 偏移）
                    for (blockIdx in 5 until 7) {
                        val chunk = ByteArray(3_200) { i -> ((blockIdx * 31 + i) and 0xff).toByte() }
                        writer.write(chunk)
                        expected.write(chunk)
                    }
                    writer.writtenPcmBytes() shouldBe 22_400L

                    // 继续把剩下的在录制中读完
                    while (offset < writer.writtenPcmBytes()) {
                        val slice = writer.readPcmSlice(offset, 3_200)!!
                        caughtUp.write(slice)
                        offset += slice.size
                    }
                    caughtUp.toByteArray() shouldBe expected.toByteArray()

                    // 收尾改名成最终 WAV，验证整文件分块读取也逐字节一致
                    val artifact = writer.finish()!!
                    artifact.fileName shouldBe "sample.wav"
                    val finalFile = File(dir, "sample.wav")
                    VoiceAudio.pcmBytesOf(finalFile) shouldBe 22_400L

                    val fromFinal = ByteArrayOutputStream()
                    var finalOffset = 0L
                    while (finalOffset < VoiceAudio.pcmBytesOf(finalFile)) {
                        val slice = VoiceAudio.readPcmSlice(finalFile, finalOffset, 3_200)!!
                        fromFinal.write(slice)
                        finalOffset += slice.size
                    }
                    fromFinal.toByteArray() shouldBe expected.toByteArray()
                } finally {
                    dir.deleteRecursively()
                }
            }
        }
    })
