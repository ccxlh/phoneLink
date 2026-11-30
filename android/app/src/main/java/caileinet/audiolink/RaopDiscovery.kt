package caileinet.audiolink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AirPlay（RAOP）设备发现：mDNS 浏览 _raop._tcp，
 * 服务名形如「MAC@设备名」。调用方必须在后台线程执行。
 *
 * Android 14（API 34）起改用 registerServiceInfoCallback 与 hostAddresses，
 * 旧的 resolveService / NsdServiceInfo.host 已弃用；14 以下沿用旧解析流程。
 */
object RaopDiscovery {

    data class Device(val name: String, val host: String, val port: Int, val ap2: Boolean = false)

    /**
     * 从 TXT 的 ft（features，64 位，格式「低32位,高32位」十六进制）判断 AirPlay 2：
     * 位 38/43/46/48 任一置位即支持 HomeKit/CoreUtils 配对加密（与 owntone 判定一致）。
     * 注意 parts[0] 是低 32 位、parts[1] 是高 32 位（已用 /info 的 features 整数交叉验证）。
     */
    private fun isAp2(attrs: Map<String, ByteArray>): Boolean {
        val ft = attrs["ft"]?.toString(Charsets.US_ASCII) ?: return false
        return try {
            fun hex(s: String): Long = s.trim().removePrefix("0x").removePrefix("0X").toLong(16)
            val parts = ft.split(",")
            val low = hex(parts[0]) and 0xFFFFFFFFL
            val high = if (parts.size >= 2) hex(parts[1]) and 0xFFFFFFFFL else 0L
            val features = (high shl 32) or low
            val mask = (1L shl 38) or (1L shl 43) or (1L shl 46) or (1L shl 48)
            (features and mask) != 0L
        } catch (e: Exception) {
            false
        }
    }

    fun scan(ctx: Context, timeoutMs: Long = 3500): List<Device> {
        val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
        val devices = CopyOnWriteArrayList<Device>()

        fun addDevice(info: NsdServiceInfo, host: String?) {
            if (host == null) return
            val name = info.serviceName.substringAfter('@', info.serviceName)
            val ap2 = isAp2(info.attributes)
            val ft = info.attributes["ft"]?.toString(Charsets.US_ASCII) ?: ""
            devices.add(Device(name, host, info.port, ap2))
            Logger.i("Raop", "发现设备 $name $host:${info.port} AirPlay2=$ap2 ft=$ft")
        }

        val discoveryListener: NsdManager.DiscoveryListener
        val callbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()

        if (Build.VERSION.SDK_INT >= 34) {
            discoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    Logger.i("Raop", "开始 mDNS 浏览 $serviceType")
                }

                override fun onServiceFound(info: NsdServiceInfo) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceUpdated(resolved: NsdServiceInfo) {
                            // 双栈局域网优先 IPv4，避免拿到 fe80:: 链路本地 IPv6 导致连接失败
                            val addr = resolved.hostAddresses.firstOrNull { it is java.net.Inet4Address }
                                ?: resolved.hostAddresses.firstOrNull()
                            addDevice(resolved, addr?.hostAddress)
                        }

                        override fun onServiceLost() {}

                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            Logger.w("Raop", "解析 ${info.serviceName} 失败 代码 $errorCode")
                        }

                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                    callbacks.add(cb)
                    try {
                        nsd.registerServiceInfoCallback(info, ctx.mainExecutor, cb)
                    } catch (e: Exception) {
                        Logger.w("Raop", "注册解析回调失败：${e.message}")
                    }
                }

                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Logger.w("Raop", "mDNS 浏览启动失败 代码 $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
        } else {
            val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
            val resolving = AtomicBoolean(false)
            lateinit var resolveListener: NsdManager.ResolveListener
            fun resolveNext() {
                val next = pending.poll()
                if (next == null) {
                    resolving.set(false)
                    if (pending.isNotEmpty() && resolving.compareAndSet(false, true)) resolveNext()
                    return
                }
                try {
                    @Suppress("DEPRECATION")
                    nsd.resolveService(next, resolveListener)
                } catch (e: Exception) {
                    Logger.w("Raop", "解析失败：${e.message}")
                    resolving.set(false)
                }
            }
            resolveListener = object : NsdManager.ResolveListener {
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    Logger.w("Raop", "解析 ${info.serviceName} 失败 代码 $errorCode")
                    resolveNext()
                }

                override fun onServiceResolved(info: NsdServiceInfo) {
                    @Suppress("DEPRECATION")
                    val host = info.host?.hostAddress
                    addDevice(info, host)
                    resolveNext()
                }
            }
            discoveryListener = object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {
                    Logger.i("Raop", "开始 mDNS 浏览 $serviceType")
                }

                override fun onServiceFound(info: NsdServiceInfo) {
                    pending.add(info)
                    if (resolving.compareAndSet(false, true)) resolveNext()
                }

                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Logger.w("Raop", "mDNS 浏览启动失败 代码 $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
        }

        try {
            nsd.discoverServices("_raop._tcp.", NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Logger.e("Raop", "启动设备发现失败", e)
            return emptyList()
        }
        Thread.sleep(timeoutMs)
        try {
            nsd.stopServiceDiscovery(discoveryListener)
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= 34) {
            for (cb in callbacks) {
                try {
                    nsd.unregisterServiceInfoCallback(cb)
                } catch (_: Exception) {
                }
            }
        }
        Logger.i("Raop", "发现结束，共 ${devices.size} 台")
        return devices.distinctBy { it.host + ":" + it.port }
    }
}