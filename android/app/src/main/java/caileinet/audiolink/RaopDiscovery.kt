package caileinet.audiolink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * AirPlay（RAOP）设备发现：mDNS 浏览 _raop._tcp，
 * 服务名形如「MAC@设备名」。调用方必须在后台线程执行。
 */
object RaopDiscovery {

    data class Device(val name: String, val host: String, val port: Int)

    fun scan(ctx: Context, timeoutMs: Long = 3500): List<Device> {
        val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
        val pending = ConcurrentLinkedQueue<NsdServiceInfo>()
        val devices = CopyOnWriteArrayList<Device>()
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
                val host = info.host?.hostAddress
                if (host != null) {
                    val name = info.serviceName.substringAfter('@', info.serviceName)
                    devices.add(Device(name, host, info.port))
                    Logger.i("Raop", "发现设备 $name $host:${info.port}")
                }
                resolveNext()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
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
        Logger.i("Raop", "发现结束，共 ${devices.size} 台")
        return devices.distinctBy { it.host + ":" + it.port }
    }
}