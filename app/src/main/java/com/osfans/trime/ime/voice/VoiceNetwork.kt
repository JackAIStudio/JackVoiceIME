/*
 * SPDX-FileCopyrightText: 2026 Jack
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.osfans.trime.ime.voice

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 网络可用性探测与恢复监听。
 *
 * ## 针对常驻 VPN（如 Clash Meta）+ 高铁隧道的关键适配
 *
 * 真机实测发现：手机开着 VPN（`tun0`）彻底断网（飞行模式 / 高铁隧道无信号）时，
 * 系统仍可能返回 VPN 的 `NetworkAgentInfo`，且 `NET_CAPABILITY_INTERNET` 与
 * `NET_CAPABILITY_VALIDATED` 依然为 true；唯一真实的差异在传输层：
 * - 有物理网时：`Transports: CELLULAR|VPN` 或 `WIFI|VPN`
 * - 彻底断网时：`Transports: VPN`（`UnderlyingNetworks: []`，无任何物理传输）
 *
 * 因此 [isOnline] 与 [observeAvailable] 会同时校验：若带有 `TRANSPORT_VPN`，
 * 必须至少具备一个物理传输（蜂窝 / Wi-Fi / 以太网 / 蓝牙 / USB）才算真正在线。
 * 同时 [observeAvailable] 采用边缘触发（离线→在线，或切换底层网络/传输类型时才回调），
 * 避免同一条网络上的信号估值抖动频繁触发重连或重置退避。
 */
object VoiceNetwork {
    /** 纯逻辑判定：若为 VPN 必须具备底层物理传输，否则视为空壳离线。 */
    internal fun isCapabilitiesOnline(
        hasInternet: Boolean,
        hasVpn: Boolean,
        hasPhysicalTransport: Boolean,
    ): Boolean = hasInternet && (!hasVpn || hasPhysicalTransport)

    /** 边缘触发判定：只有真正恢复在线、或切换到了不同的底层网络/传输时才触发回调。 */
    internal fun shouldNotifyRecovery(
        wasOnline: Boolean,
        nowOnline: Boolean,
        prevSignature: String?,
        nowSignature: String,
    ): Boolean {
        if (!nowOnline) return false
        if (!wasOnline) return true
        return prevSignature != null && prevSignature != nowSignature
    }

    fun isOnline(ctx: Context): Boolean =
        runCatching {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return true
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            isOnlineCaps(caps)
        }.getOrDefault(true)

    private fun isOnlineCaps(caps: NetworkCapabilities): Boolean =
        isCapabilitiesOnline(
            hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            hasVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            hasPhysicalTransport = hasPhysicalTransport(caps),
        )

    private fun hasPhysicalTransport(caps: NetworkCapabilities): Boolean =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)

    private fun transportSignature(
        network: Network,
        caps: NetworkCapabilities,
    ): String {
        val bits =
            (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) 1 else 0) or
                (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) 2 else 0) or
                (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) 4 else 0) or
                (if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) 8 else 0)
        return "${network.networkHandle}:$bits"
    }

    /**
     * 监听默认网络恢复或切换为可用互联网（兼容常驻 VPN 底层物理网断连→恢复场景）。
     *
     * @return 关闭句柄；调用方在不再需要监听时必须调 [AutoCloseable.close]。
     */
    fun observeAvailable(
        ctx: Context,
        onAvailable: () -> Unit,
    ): AutoCloseable? {
        val cm =
            runCatching { ctx.applicationContext.getSystemService(ConnectivityManager::class.java) }
                .getOrNull() ?: return null
        val closed = AtomicBoolean(false)
        val stateLock = Any()
        var lastOnline = isOnline(ctx)
        var lastSig: String? = null

        val callback =
            object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (closed.get()) return
                    val caps = runCatching { cm.getNetworkCapabilities(network) }.getOrNull() ?: return
                    handleCapabilities(network, caps)
                }

                override fun onCapabilitiesChanged(
                    network: Network,
                    networkCapabilities: NetworkCapabilities,
                ) {
                    if (closed.get()) return
                    handleCapabilities(network, networkCapabilities)
                }

                override fun onLost(network: Network) {
                    if (closed.get()) return
                    synchronized(stateLock) {
                        lastOnline = isOnline(ctx)
                        if (!lastOnline) lastSig = null
                    }
                }

                private fun handleCapabilities(
                    network: Network,
                    caps: NetworkCapabilities,
                ) {
                    val nowOnline = isOnlineCaps(caps)
                    val sig = transportSignature(network, caps)
                    val fire =
                        synchronized(stateLock) {
                            val shouldFire = shouldNotifyRecovery(lastOnline, nowOnline, lastSig, sig)
                            lastOnline = nowOnline
                            lastSig = if (nowOnline) sig else null
                            shouldFire
                        }
                    if (fire) onAvailable()
                }
            }
        val registered =
            runCatching {
                cm.registerDefaultNetworkCallback(callback)
                true
            }.onFailure {
                Timber.w(it, "注册网络监听失败，将退回定时重试")
            }.getOrDefault(false)
        if (!registered) return null
        return AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                runCatching { cm.unregisterNetworkCallback(callback) }
            }
        }
    }
}
