package caileinet.audiolink

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.app.RemoteInput
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 无线调试首次配对服务（specialUse 前台 + 通知栏 RemoteInput 直接回复）。
 *
 * 关键设计：通知一开始就带「输入配对码」动作，不再先等 mDNS 发现端口才显示输入框
 * （旧逻辑发现失败/超时会永远卡在「正在查找」，读屏用户尤其难打开配对子对话框）。
 * 用户下拉通知输入配对码并发送时，系统「使用配对码配对设备」对话框仍在后台开着，
 * 此刻再即时发现配对端口并配对，成功率最高。下拉通知不会让配对弹窗切后台，6 位码不变。
 * 配对成功后密钥永久保留，日常转发无需再配对。
 */
class AdbPairingService : Service() {

    companion object {
        const val ACTION_START = "caileinet.audiolink.action.START_PAIR"
        const val ACTION_PAIR_CODE = "caileinet.audiolink.action.PAIR_CODE"
        const val ACTION_CANCEL = "caileinet.audiolink.action.PAIR_CANCEL"
        const val KEY_CODE = "key_pair_code"
        const val CHANNEL = "adb_pair"
        const val NOTIF = 1002
        // 成功提示用独立 ID：stopSelf 会移除前台通知（NOTIF），同 ID 的成功消息会被一并带走
        const val SUCCESS_NOTIF = 1004

        @Volatile var lastResult: String? = null

        /** 启动配对服务；失败（如后台启动受限）返回 false，由调用方提示用户。 */
        fun start(ctx: android.content.Context): Boolean {
            lastResult = null
            return try {
                ctx.startForegroundService(Intent(ctx, AdbPairingService::class.java).setAction(ACTION_START))
                true
            } catch (e: Exception) {
                Logger.e("AdbPair", "启动配对服务失败", e)
                false
            }
        }
    }

    private val pairing = AtomicBoolean(false)
    @Volatile private var cancelled = false
    @Volatile private var pairThread: Thread? = null

    override fun onCreate() {
        super.onCreate()
        Logger.init(applicationContext)
        val ch = NotificationChannel(CHANNEL, "无线调试配对", NotificationManager.IMPORTANCE_HIGH)
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                cancelled = false
                startForegroundCompat(buildNotification(
                    "第1步：在开发者选项打开「无线调试」，点「使用配对码配对设备」，听读屏播报的 6 位配对码。" +
                        "第2步：下拉本通知，点「输入配对码」，输入并发送（配对弹窗保持开着，不要关闭）。"
                ))
            }
            ACTION_PAIR_CODE -> {
                // 先复位取消标志：否则上次取消后本次非法配对码的提示会被 notify 的 cancelled 守卫吞掉，
                // 通知卡在「正在配对…」；随后进前台（回复经 getForegroundService 拉起，防后台启动被杀）
                cancelled = false
                startForegroundCompat(buildNotification("正在配对，请保持「使用配对码配对设备」弹窗开着…"))
                val raw = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_CODE)?.toString()
                // 容错：提取纯数字并校验 6 位，避免「123 456」「配对码：123456」等白等 mDNS 后才失败
                val code = raw?.filter { it.isDigit() }
                if (code == null || code.length != 6) {
                    notify(buildNotification("配对码须为 6 位数字，请重新点「输入配对码」输入。"))
                    return START_NOT_STICKY
                }
                if (!pairing.compareAndSet(false, true)) {
                    return START_NOT_STICKY
                }
                val t = Thread {
                    try {
                        if (cancelled) return@Thread
                        // 组播锁已统一收进 WirelessAdb.discoverPort，此处无需重复加锁
                        val port = WirelessAdb.discoverPort(this, pairing = true, timeoutMs = 10000)
                        if (cancelled) return@Thread
                        if (port == null) {
                            Logger.w("AdbPair", "未发现配对端口")
                            notify(buildNotification(
                                "未检测到配对窗口。请确认已点开「使用配对码配对设备」且弹窗未关闭，" +
                                    "再点「输入配对码」重新发送同一个 6 位码。"
                            ))
                            return@Thread
                        }
                        Logger.i("AdbPair", "发现配对端口 $port，开始配对")
                        if (cancelled) return@Thread
                        val ok = WirelessAdb.pair(this, port, code)
                        // 取消后即便配对已完成，也不再弹成功通知/改 lastResult（密钥已持久化属正常）
                        if (cancelled) return@Thread
                        if (ok) {
                            lastResult = "配对成功"
                            // 先撤前台通知并停服务，再用独立 ID 发成功提示，避免被 stopSelf 一并移除
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                            try {
                                getSystemService(NotificationManager::class.java).notify(
                                    SUCCESS_NOTIF,
                                    Notification.Builder(this, CHANNEL)
                                        .setContentTitle("手机音频转发 · 无线调试配对")
                                        .setContentText("无线调试配对成功！返回应用即可使用全通道转发。")
                                        .setSmallIcon(android.R.drawable.ic_menu_manage)
                                        .setOngoing(false)
                                        .setAutoCancel(true)
                                        .build()
                                )
                            } catch (_: Exception) {}
                        } else {
                            lastResult = "配对失败"
                            notify(buildNotification(
                                "配对失败：配对码错误或弹窗已刷新。请重新点开「使用配对码配对设备」获取新配对码，" +
                                    "再点「输入配对码」输入新码发送。"
                            ))
                        }
                    } catch (e: Exception) {
                        Logger.e("AdbPair", "配对异常", e)
                        if (!cancelled) notify(buildNotification("配对出错：" + (e.message ?: "") + "。请重试。"))
                    } finally {
                        pairing.set(false)
                        pairThread = null
                    }
                }
                pairThread = t
                t.start()
            }
            ACTION_CANCEL -> {
                // 用户放弃配对：中断配对线程、撤通知并停服务，避免常驻通知与前台服务永远挂着。
                // 取消按钮经 getForegroundService 拉起，须先进前台再退出，防 FGS 超时崩溃。
                Logger.i("AdbPair", "用户取消配对")
                cancelled = true
                pairThread?.interrupt()
                startForegroundCompat(buildNotification("已取消配对"))
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** SPECIAL_USE 为 API 34 新增类型，低版本走两参 startForeground，与 VolumeRecoveryService 一致。 */
    private fun startForegroundCompat(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF, n)
        }
    }

    private fun notify(n: Notification) {
        if (cancelled) return
        try { getSystemService(NotificationManager::class.java).notify(NOTIF, n) } catch (_: Exception) {}
    }

    private fun buildNotification(text: String): Notification {
        val remoteInput = RemoteInput.Builder(KEY_CODE).setLabel("输入 6 位配对码").build()
        val replyIntent = Intent(this, AdbPairingService::class.java).setAction(ACTION_PAIR_CODE)
        val mut = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        // 回复走 getForegroundService：进程被回收后重新拉起也能进前台，配对中途不被系统杀
        val pending = PendingIntent.getForegroundService(this, 1, replyIntent, PendingIntent.FLAG_UPDATE_CURRENT or mut)
        // 动作必须带图标，部分系统（ColorOS 等）无图标时不渲染内联回复按钮
        val action = Notification.Action.Builder(
            android.R.drawable.ic_menu_edit, "输入配对码", pending
        ).addRemoteInput(remoteInput).build()
        // 取消同样走 getForegroundService：进程被回收后点残留通知仍能生效（getService 会被后台启动限制拒绝）
        val cancelPending = PendingIntent.getForegroundService(
            this, 2, Intent(this, AdbPairingService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("手机音频转发 · 无线调试配对")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .addAction(action)
            .addAction(Notification.Action.Builder(
                android.R.drawable.ic_menu_close_clear_cancel, "取消配对", cancelPending
            ).build())
            .build()
    }

    override fun onDestroy() {
        cancelled = true
        pairThread?.interrupt()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}