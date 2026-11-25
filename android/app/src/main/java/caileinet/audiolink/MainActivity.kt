package caileinet.audiolink

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        private const val PREFS = "audiolink"
        private const val KEY_IP = "host"
        private const val KEY_MUTE = "mute_on_connect"
        private const val REQ_PERM = 1001
        private const val REQ_PROJECTION = 1002
        private val IP_PATTERN = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    }

    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var ipView: EditText
    private lateinit var actionButton: Button
    private lateinit var muteCheck: CheckBox
    private lateinit var setupView: TextView
    private val handler = Handler(Looper.getMainLooper())

    private val refreshTask = object : Runnable {
        override fun run() {
            val state = CaptureService.state
            statusView.text = CaptureService.status
            val mute = CaptureService.muteStatus
            detailView.text = buildString {
                if (mute.isNotEmpty()) append(mute)
                if (CaptureService.clockOffsetMs != 0L) {
                    if (isNotEmpty()) append("  ")
                    append("时钟差 ").append(CaptureService.clockOffsetMs).append(" 毫秒")
                }
            }
            actionButton.text = when (state) {
                CaptureState.IDLE, CaptureState.STOPPED -> "开始使用"
                CaptureState.CONNECTING -> "取消连接"
                CaptureState.STREAMING -> "停止"
            }
            actionButton.contentDescription = actionButton.text
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(applicationContext)
        VolumeGuard.restore(this, "应用启动自检")
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        updateSetupStatus()
        handler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTask)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
        })

        statusView = TextView(this).apply {
            text = CaptureService.status
            textSize = 18f
            setPadding(0, dp(16), 0, dp(4))
        }
        root.addView(statusView)

        detailView = TextView(this).apply {
            text = ""
            textSize = 15f
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(detailView)

        root.addView(TextView(this).apply {
            text = "电脑 IP 地址"
            textSize = 16f
        })

        ipView = EditText(this).apply {
            hint = "例如 192.168.1.100"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 18f
            setText(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, ""))
        }
        root.addView(ipView)

        muteCheck = CheckBox(this).apply {
            text = "连接成功后静音本机"
            textSize = 16f
            isChecked = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_MUTE, true)
        }
        root.addView(muteCheck)

        actionButton = Button(this).apply {
            text = "开始使用"
            textSize = 20f
            minHeight = dp(64)
            setOnClickListener { onActionClicked() }
        }
        root.addView(actionButton)

        setupView = TextView(this).apply {
            textSize = 14f
            setPadding(0, dp(14), 0, dp(6))
        }
        root.addView(setupView)

        root.addView(Button(this).apply {
            text = "检查后台设置"
            textSize = 16f
            minHeight = dp(52)
            setOnClickListener { checkBackgroundSettings() }
        })

        root.addView(Button(this).apply {
            text = "复制上次日志"
            textSize = 16f
            minHeight = dp(52)
            setOnClickListener { copyPreviousLog() }
        })

        root.addView(TextView(this).apply {
            text = "步骤：填好电脑 IP，点开始使用，在系统弹窗里点确认。连接成功后手机自动静音，声音从电脑出来。点停止会恢复音量，并把本次日志复制到剪贴板。"
            textSize = 14f
            setPadding(0, dp(18), 0, 0)
        })

        setContentView(root)
    }

    private fun onActionClicked() {
        when (CaptureService.state) {
            CaptureState.IDLE, CaptureState.STOPPED -> startFlow()
            else -> stopAndCopyLog()
        }
    }

    private fun startFlow() {
        val needed = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isNotEmpty()) {
            requestPermissions(needed.toTypedArray(), REQ_PERM)
            statusView.announceForAccessibility("请先允许录音和通知权限")
            return
        }
        requestProjection()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            val audioGranted = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (audioGranted) requestProjection()
            else showTip("没有录音权限无法采集音频，请在系统设置里授权后重试。")
        }
    }

    private fun requestProjection() {
        val ip = ipView.text.toString().trim()
        if (!IP_PATTERN.matches(ip)) {
            showTip("请输入正确的电脑 IP 地址，格式如 192.168.1.100")
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_IP, ip).apply()
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_MUTE, muteCheck.isChecked).apply()
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
        } catch (e: Exception) {
            Logger.e("Activity", "打开授权弹窗失败", e)
            showTip("无法打开授权弹窗：" + (e.message ?: ""))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            statusView.announceForAccessibility("未获得投屏授权，已取消")
            Logger.w("Activity", "用户取消了投屏授权")
            return
        }
        val ip = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, "").orEmpty()
        val intent = Intent(this, CaptureService::class.java).apply {
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_HOST, ip)
            putExtra(CaptureService.EXTRA_PORT, Protocol.PORT)
            putExtra(CaptureService.EXTRA_MUTE, muteCheck.isChecked)
        }
        startForegroundService(intent)
        statusView.announceForAccessibility("已开始，等待电脑应答")
    }

    private fun stopAndCopyLog() {
        startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        statusView.announceForAccessibility("正在停止")
        handler.postDelayed({
            val text = Logger.readAll()
            if (text.isNotEmpty()) {
                try {
                    val cm = getSystemService(ClipboardManager::class.java)
                    cm.setPrimaryClip(ClipData.newPlainText("PhoneAudioLink 日志", text))
                    Logger.clear()
                    statusView.announceForAccessibility("已停止，日志已复制到剪贴板，共 ${text.length} 字符")
                } catch (e: Exception) {
                    Logger.e("Activity", "复制日志失败", e)
                    showTip("日志已停止记录，但复制到剪贴板失败。日志文件：" + Logger.path())
                }
            } else {
                statusView.announceForAccessibility("已停止，本次没有日志")
            }
        }, 900)
    }

    private fun isIgnoringBattery(): Boolean = try {
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    } catch (e: Exception) {
        false
    }

    private fun updateSetupStatus() {
        setupView.text = if (isIgnoringBattery()) {
            "后台限制：已加入电池优化白名单。若仍被系统杀掉，还需在系统设置里允许自启动与后台运行。"
        } else {
            "后台限制：尚未加入电池优化白名单，息屏后系统可能断开连接，建议点下方按钮设置。"
        }
    }

    private fun checkBackgroundSettings() {
        if (!isIgnoringBattery()) {
            AlertDialog.Builder(this)
                .setTitle("后台保活设置")
                .setMessage("请允许本应用不受电池优化限制，否则息屏后系统可能断开采集。点去设置后，在系统弹窗里选允许。")
                .setPositiveButton("去设置") { _, _ ->
                    try {
                        startActivity(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName")
                            )
                        )
                    } catch (e: Exception) {
                        Logger.w("Activity", "打开电池优化设置失败：" + e.message)
                        openAppDetails()
                    }
                }
                .setNegativeButton("稍后", null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("后台保活设置")
                .setMessage("电池优化白名单已允许。若息屏后仍被断开，还需要在系统设置里把本应用设为允许自启动、后台运行不限制。")
                .setPositiveButton("打开应用详情") { _, _ -> openAppDetails() }
                .setNegativeButton("取消", null)
                .show()
        }
        statusView.announceForAccessibility(setupView.text)
    }

    private fun copyPreviousLog() {
        val item = Logger.readLatestPrevious(this)
        if (item == null) {
            statusView.announceForAccessibility("没有找到上一次的日志")
            showTip("没有找到带内容的历史日志。历史日志只在应用被系统停止、没有手动点停止时才会保留。")
            return
        }
        val (name, text) = item
        try {
            getSystemService(ClipboardManager::class.java)
                .setPrimaryClip(ClipData.newPlainText("PhoneAudioLink 历史日志", text))
            statusView.announceForAccessibility("已复制上次日志 $name，共 ${text.length} 个字符")
        } catch (e: Exception) {
            Logger.e("Activity", "复制历史日志失败", e)
            showTip("复制失败，日志文件在应用私有目录 files/logs/$name")
        }
    }

    private fun openAppDetails() {
        try {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            Logger.e("Activity", "打开应用详情失败", e)
            showTip("无法打开应用详情页，请手动到系统设置里找本应用。")
        }
    }

    private fun showTip(message: String) {
        statusView.announceForAccessibility(message)
        AlertDialog.Builder(this)
            .setTitle("提示")
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
