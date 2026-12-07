package caileinet.audiolink

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbPrivateKeyStore
import com.flyfishxu.kadb.shell.AdbShellPacket
import com.flyfishxu.kadb.shell.AdbShellStream
import kotlinx.coroutines.runBlocking
import java.io.File
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * 内置无线调试 ADB 客户端封装（基于纯 Kotlin 库 Kadb，免装 Shizuku）。
 * - 密钥持久化在 files/adb_key/private_key.pem，配对终身一次；
 * - 经 mDNS 发现本机 _adb-tls-pairing / _adb-tls-connect 端口；
 * - 配对成功后用同一密钥 TLS 连接 adbd，openShell 拉起 ShellAudioServer 并保持流打开作为存活心跳。
 */
object WirelessAdb {

    private const val PREFS = "audiolink"
    private const val KEY_PAIRED = "adb_paired"

    /** 配置 Kadb 密钥存储（应用私有目录）。每次配对/连接前调用，幂等。 */
    fun init(ctx: Context) {
        val dir = File(ctx.filesDir, "adb_key").apply { mkdirs() }
        val keyFile = File(dir, "private_key.pem")
        KadbCert.configure(object : KadbPrivateKeyStore {
            override fun readPrivateKeyPem(): ByteArray? =
                if (keyFile.exists()) keyFile.readBytes() else null

            override fun writePrivateKeyPemAtomic(privateKeyPem: ByteArray) {
                val tmp = File(dir, "private_key.tmp")
                tmp.writeBytes(privateKeyPem)
                if (!tmp.renameTo(keyFile)) {
                    keyFile.writeBytes(privateKeyPem)
                    tmp.delete()
                }
            }

            override fun clear() {
                keyFile.delete()
            }
        })
    }

    fun isPaired(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_PAIRED, false)

    fun setPaired(ctx: Context, value: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PAIRED, value).apply()
    }

    /**
     * 发现本机无线调试端口。pairing=true 找配对端口，false 找连接端口。
     * 返回端口号（连接一律走 127.0.0.1），超时未发现返回 null。调用方须在后台线程。
     */
    fun discoverPort(ctx: Context, pairing: Boolean, timeoutMs: Long): Int? {
        val serviceType = if (pairing) "_adb-tls-pairing._tcp." else "_adb-tls-connect._tcp."
        val nsd = ctx.applicationContext.getSystemService(NsdManager::class.java)
        val found = AtomicInteger(-1)
        val startFailed = AtomicInteger(0)
        val callbacks = CopyOnWriteArrayList<NsdManager.ServiceInfoCallback>()
        // 组播锁：避免 Wi-Fi 芯片过滤 mDNS 组播包导致发现不到本机服务。
        // 配对与日常连接两个入口统一在此持有/释放，调用方无需各自加锁。
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        val multicast = try {
            wm.createMulticastLock("adb_mdns").apply { setReferenceCounted(false); acquire() }
        } catch (_: Exception) { null }
        // 局域网里其他开了无线调试的设备也会广播同类服务；只认本机地址。
        // 枚举本机全部 IPv4/IPv6（API<34 的 NsdServiceInfo.host 可能是 IPv6），去掉 %iface 后缀。
        val localAddrs = HashSet<String>()
        try {
            val nifs = NetworkInterface.getNetworkInterfaces()
            if (nifs != null) {
                while (nifs.hasMoreElements()) {
                    val addrs = nifs.nextElement().inetAddresses
                    while (addrs.hasMoreElements()) {
                        val h = addrs.nextElement().hostAddress ?: continue
                        localAddrs.add(h.substringBefore('%'))
                    }
                }
            }
        } catch (_: Exception) {}
        fun isSelf(host: String?): Boolean {
            // 枚举不到本机地址时无法判定，保守放行（含 host 非空但本机集合为空的情形）
            if (localAddrs.isEmpty()) return true
            if (host == null) return false
            val h = host.substringBefore('%')
            return h == "127.0.0.1" || h == "::1" || h in localAddrs
        }

        val listener = if (Build.VERSION.SDK_INT >= 34) {
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    val cb = object : NsdManager.ServiceInfoCallback {
                        override fun onServiceUpdated(resolved: NsdServiceInfo) {
                            // 多网卡/VPN/仅 IPv6 环境：校验全部地址而非仅首个，避免漏判本机
                            val self = if (resolved.hostAddresses.isEmpty()) isSelf(null)
                            else resolved.hostAddresses.any { isSelf(it.hostAddress) }
                            if (resolved.port > 0 && self) {
                                found.compareAndSet(-1, resolved.port)
                            }
                        }
                        override fun onServiceLost() {}
                        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                            Logger.w("Adb", "mDNS 服务信息回调注册失败 code=$errorCode")
                        }
                        override fun onServiceInfoCallbackUnregistered() {}
                    }
                    callbacks.add(cb)
                    try { nsd.registerServiceInfoCallback(info, ctx.mainExecutor, cb) } catch (_: Exception) {}
                }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Logger.w("Adb", "mDNS 发现启动失败 code=$errorCode")
                    startFailed.set(1)
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
        } else {
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) {}
                override fun onServiceFound(info: NsdServiceInfo) {
                    try {
                        @Suppress("DEPRECATION")
                        nsd.resolveService(info, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(i: NsdServiceInfo, errorCode: Int) {
                                Logger.w("Adb", "mDNS 解析失败 code=$errorCode")
                            }
                            override fun onServiceResolved(i: NsdServiceInfo) {
                                @Suppress("DEPRECATION")
                                val host = i.host?.hostAddress
                                if (i.port > 0 && isSelf(host)) found.compareAndSet(-1, i.port)
                            }
                        })
                    } catch (_: Exception) {}
                }
                override fun onServiceLost(info: NsdServiceInfo) {}
                override fun onDiscoveryStopped(serviceType: String) {}
                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Logger.w("Adb", "mDNS 发现启动失败 code=$errorCode")
                    startFailed.set(1)
                }
                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            }
        }

        return try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline && found.get() < 0 && startFailed.get() == 0) Thread.sleep(100)
            found.get().takeIf { it > 0 }
        } catch (_: InterruptedException) {
            // 取消配对会 interrupt 本线程：恢复中断标志后静默返回，不打误导性错误堆栈
            Thread.currentThread().interrupt()
            null
        } catch (e: Exception) {
            Logger.e("Adb", "mDNS 发现失败", e)
            null
        } finally {
            try { nsd.stopServiceDiscovery(listener) } catch (_: Exception) {}
            if (Build.VERSION.SDK_INT >= 34) {
                for (cb in callbacks) try { nsd.unregisterServiceInfoCallback(cb) } catch (_: Exception) {}
            }
            try { multicast?.release() } catch (_: Exception) {}
        }
    }

    /** 与本机 adbd 配对（SPAKE2 + TLS）。成功持久化 paired 标志。调用方须在后台线程。 */
    fun pair(ctx: Context, port: Int, code: String): Boolean {
        init(ctx)
        return try {
            val result: Any? = runBlocking { Kadb.pair("127.0.0.1", port, code) }
            // start() 可能返回 Boolean 或 Unit；返回 false 视为失败，其余无异常即成功
            if (result is Boolean && !result) {
                Logger.w("Adb", "配对失败（配对码错误或端口已刷新）")
                false
            } else {
                setPaired(ctx, true)
                Logger.i("Adb", "无线调试配对成功")
                true
            }
        } catch (e: Exception) {
            Logger.e("Adb", "配对异常", e)
            false
        }
    }

    /** 持有 ADB 连接与 shell 流；关闭即终止 ShellAudioServer（stdin EOF + 套接字断开）。 */
    class ShellHandle(private val kadb: Kadb, private val stream: AdbShellStream) : AutoCloseable {
        override fun close() {
            try { stream.close() } catch (_: Exception) {}
            try { kadb.close() } catch (_: Exception) {}
        }
    }

    /**
     * 经无线调试连接本机 adbd，拉起 ShellAudioServer 并保持 shell 流打开。
     * connectPort 为 mDNS 发现的连接端口；serverPort/token 为 CaptureService 本地监听参数。
     * 调用方须在后台线程。
     */
    fun launchShellServer(
        ctx: Context,
        connectPort: Int,
        serverPort: Int,
        token: String,
        sampleRate: Int,
        frameBytes: Int,
    ): ShellHandle {
        init(ctx)
        val kadb = try {
            Kadb.create("127.0.0.1", connectPort, 5000, 0)
        } catch (e: Exception) {
            // TLS 握手 / ADB 认证失败：多为本机无线调试授权被撤销，给出明确引导而非底层异常文本
            throw IllegalStateException("无线调试连接失败，授权可能已失效，请点「配对无线调试」重新配对（${e.message}）", e)
        }
        try {
            // 只执行 pm path，在 Kotlin 侧解析 package: 行，避免 shell 管道混入 stderr 告警误取
            val apkPath = kadb.shell("pm path caileinet.audiolink").allOutput
                .lineSequence().firstOrNull { it.trim().startsWith("package:") }
                ?.substringAfter("package:")?.trim() ?: ""
            if (apkPath.isEmpty()) {
                throw IllegalStateException("未取得本应用 APK 路径")
            }
            val cmd = "CLASSPATH=$apkPath app_process / caileinet.audiolink.ShellAudioServer " +
                    "$serverPort $token $sampleRate $frameBytes"
            // 日志脱敏：token 为本机鉴权凭据，不写入可分享日志
            Logger.i("Adb", "拉起全通道采集进程：端口=$serverPort 采样=$sampleRate 帧=$frameBytes")
            val stream = kadb.openShell(cmd)
            // 读取采集进程的 stdout/stderr/exit 并记日志，暴露 app_process 崩溃 / REMOTE_SUBMIX 初始化失败等真实原因
            Thread {
                try {
                    while (true) {
                        when (val p = stream.read()) {
                            is AdbShellPacket.StdOut -> {
                                val s = String(p.payload).trim()
                                if (s.isNotEmpty()) Logger.i("ShellSrv", s)
                            }
                            is AdbShellPacket.StdError -> {
                                val s = String(p.payload).trim()
                                if (s.isNotEmpty()) Logger.w("ShellSrv", s)
                            }
                            is AdbShellPacket.Exit -> {
                                val code = p.payload.firstOrNull()?.toUByte()?.toInt() ?: -1
                                Logger.w("ShellSrv", "采集进程退出 code=$code")
                                break
                            }
                        }
                    }
                } catch (_: Exception) {
                    // 流关闭（停止）时 read 抛异常，正常退出
                }
            }.apply { isDaemon = true; name = "shell-srv-log" }.start()
            return ShellHandle(kadb, stream)
        } catch (e: Exception) {
            // shell/openShell 抛异常时连接已建立，必须关闭，否则重试会泄漏 TLS 连接
            try { kadb.close() } catch (_: Exception) {}
            throw e
        }
    }

    fun randomToken(): String {
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }
}