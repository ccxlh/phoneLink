package caileinet.audiolink

import android.content.Context
import android.content.ContextWrapper
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.Looper
import android.os.Process
import java.net.Socket

/**
 * 二期全通道采集端：经 app_process 在 UID 2000（com.android.shell）下运行，
 * 用 REMOTE_SUBMIX 捕获系统全部输出（媒体 + 游戏 + 无障碍读屏 + 系统提示音），
 * 把原始 PCM 经本机 127.0.0.1 套接字回送给 CaptureService。
 *
 * 不随应用进程运行：由内置无线调试 ADB 客户端执行
 *   CLASSPATH=<本APK> app_process / caileinet.audiolink.ShellAudioServer <port> <token> <rate> <frameBytes>
 * 拉起。shell UID 默认持有 CAPTURE_AUDIO_OUTPUT，REMOTE_SUBMIX 启动即把系统输出
 * 路由到虚拟设备（本机原生静音），手动锁屏不中断。
 *
 * 仅依赖 Android 框架 + JDK + kotlin-stdlib（均在 APK 内），不引用应用层类。
 */
object ShellAudioServer {

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 4) {
            System.err.println("ShellAudioServer 参数不足，需要 port token rate frameBytes")
            return
        }
        val port = args[0].toInt()
        val token = args[1]
        val sampleRate = args[2].toInt()
        val frameBytes = args[3].toInt()

        var record: AudioRecord? = null
        var socket: Socket? = null
        try {
            System.err.println("ShellAudioServer 启动 port=$port rate=$sampleRate frame=$frameBytes uid=${Process.myUid()}")
            // ActivityThread.systemMain() 与部分 ROM 音频框架依赖 getMainLooper()，
            // 须 prepareMainLooper（scrcpy/sndcpy 同款），仅 prepare() 会使主 Looper 仍为 null
            Looper.prepareMainLooper()
            val ctx = shellContext()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val minBuf = AudioRecord.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
            )
            val bufSize = maxOf(minBuf * 4, frameBytes * 20)
            val rec = try {
                val builder = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(bufSize)
                // setContext 为隐藏 API，shell UID 下不受隐藏 API 限制，反射调用
                try {
                    AudioRecord.Builder::class.java
                        .getMethod("setContext", Context::class.java)
                        .invoke(builder, ctx)
                } catch (_: Throwable) {
                }
                val r = builder.build()
                if (r.state == AudioRecord.STATE_INITIALIZED) {
                    r
                } else {
                    try { r.release() } catch (_: Exception) {}
                    System.err.println("Builder 未初始化，回退旧构造器")
                    newLegacyRecord(sampleRate, bufSize)
                }
            } catch (e: Throwable) {
                System.err.println("Builder 异常，回退旧构造器：${e.message}")
                newLegacyRecord(sampleRate, bufSize)
            }
            record = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                System.err.println("REMOTE_SUBMIX 初始化失败 state=${rec.state}")
                return
            }
            System.err.println("REMOTE_SUBMIX 就绪，连接 127.0.0.1:$port")

            val sock = Socket("127.0.0.1", port).apply { tcpNoDelay = true }
            socket = sock
            // 直接写套接字输出流（已 tcpNoDelay），免去每帧缓冲拷贝与冗余 flush
            val out = sock.getOutputStream()
            // 一次性 Token 鉴权，防本机其他进程连入
            out.write((token + "\n").toByteArray(Charsets.US_ASCII))
            out.flush()

            rec.startRecording()

            // 双保险：监听 ADB shell stdin EOF，应用崩溃/连接断开时立即退出，杜绝残留静音
            Thread {
                try {
                    while (System.`in`.read() != -1) {
                        // 丢弃 stdin 内容，只关心 EOF
                    }
                } catch (_: Exception) {
                }
                try { rec.stop() } catch (_: Exception) {}
                // 退出前释放 AudioRecord，促使 audioserver 尽快释放 REMOTE_SUBMIX 路由、恢复本机出声
                try { rec.release() } catch (_: Exception) {}
                try { sock.close() } catch (_: Exception) {}
                System.exit(0)
            }.apply { isDaemon = true }.start()

            val buf = ByteArray(frameBytes)
            while (!Thread.currentThread().isInterrupted) {
                val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                if (n > 0) {
                    out.write(buf, 0, n)
                } else if (n < 0) {
                    break
                }
            }
        } catch (e: Exception) {
            // 套接字断开（CaptureService 停止）会触发 Broken pipe；其余异常打印堆栈便于定位
            System.err.println("ShellAudioServer 异常：${e.message}")
            e.printStackTrace()
        } finally {
            try { record?.stop() } catch (_: Exception) {}
            try { record?.release() } catch (_: Exception) {}
            try { socket?.close() } catch (_: Exception) {}
            System.exit(0)
        }
    }

    /** sndcpy 式旧构造器回退：Builder 在部分系统下初始化失败时用。 */
    @Suppress("DEPRECATION")
    private fun newLegacyRecord(sampleRate: Int, bufSize: Int): AudioRecord =
        AudioRecord(
            MediaRecorder.AudioSource.REMOTE_SUBMIX,
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufSize
        )

    /** 伪造 com.android.shell 上下文：packageName/opPackageName/AttributionSource 均为 shell。 */
    private fun shellContext(): Context {
        val atClass = Class.forName("android.app.ActivityThread")
        val at = atClass.getMethod("systemMain").invoke(null)
        val sysCtx = atClass.getMethod("getSystemContext").invoke(at) as Context
        return object : ContextWrapper(sysCtx) {
            override fun getPackageName(): String = "com.android.shell"
            override fun getOpPackageName(): String = "com.android.shell"
            // 防止框架经 getApplicationContext() 逃逸回 android 系统上下文，破坏 shell 身份伪装
            override fun getApplicationContext(): Context = this
            override fun getAttributionSource(): android.content.AttributionSource {
                return if (Build.VERSION.SDK_INT >= 31) {
                    android.content.AttributionSource.Builder(Process.myUid())
                        .setPackageName("com.android.shell")
                        .build()
                } else {
                    @Suppress("DEPRECATION")
                    super.getAttributionSource()
                }
            }
        }
    }
}