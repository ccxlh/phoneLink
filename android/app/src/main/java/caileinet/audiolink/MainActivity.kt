package caileinet.audiolink

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
    private lateinit var ipView: EditText
    private lateinit var startButton: Button
    private lateinit var muteCheck: CheckBox
    private val handler = Handler(Looper.getMainLooper())

    private val refreshTask = object : Runnable {
        override fun run() {
            statusView.text = CaptureService.status
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 自检残留静音：上一次可能被系统杀掉，音量停在 0
        VolumeGuard.restore(this)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        handler.post(refreshTask)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(refreshTask)
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(24))
        }

        val title = TextView(this).apply {
            text = getString(R.string.app_name)
            textSize = 24f
            gravity = Gravity.START
        }
        root.addView(title)

        statusView = TextView(this).apply {
            text = CaptureService.status
            textSize = 18f
            setPadding(0, dp(16), 0, dp(16))
        }
        root.addView(statusView)

        val label = TextView(this).apply {
            text = "电脑 IP 地址"
            textSize = 16f
        }
        root.addView(label)

        ipView = EditText(this).apply {
            hint = "例如 192.168.1.100"
            inputType = InputType.TYPE_CLASS_TEXT
            textSize = 18f
            setText(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, ""))
        }
        root.addView(ipView)

        startButton = Button(this).apply {
            text = "开始使用"
            textSize = 20f
            minHeight = dp(64)
            setOnClickListener { onStartClicked() }
        }
        root.addView(startButton)

        muteCheck = CheckBox(this).apply {
            text = "连接成功后静音本机（实验开关）"
            textSize = 16f
            isChecked = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_MUTE, true)
        }
        root.addView(muteCheck)

        val stopButton = Button(this).apply {
            text = "停止"
            textSize = 18f
            minHeight = dp(56)
            setOnClickListener {
                startService(Intent(this@MainActivity, CaptureService::class.java)
                    .setAction(CaptureService.ACTION_STOP))
                statusView.announceForAccessibility("已请求停止")
            }
        }
        root.addView(stopButton)

        val tip = TextView(this).apply {
            text = "使用步骤：填好电脑 IP，点开始使用，在系统弹窗里点确认。连接成功后手机自动静音，声音从电脑出来。停止或断开后手机会自动恢复声音。"
            textSize = 14f
            setPadding(0, dp(20), 0, 0)
        }
        root.addView(tip)

        setContentView(root)
    }

    private fun onStartClicked() {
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
            if (audioGranted) {
                requestProjection()
            } else {
                showTip("没有录音权限无法采集音频，请在系统设置里授权后重试。")
            }
        }
    }

    private fun requestProjection() {
        val ip = ipView.text.toString().trim()
        if (!IP_PATTERN.matches(ip)) {
            showTip("请输入正确的电脑 IP 地址，格式如 192.168.1.100")
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_IP, ip).apply()
        val manager = getSystemService(MediaProjectionManager::class.java)
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
        } catch (e: Exception) {
            showTip("无法打开授权弹窗：" + (e.message ?: ""))
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PROJECTION) return
        if (resultCode != RESULT_OK || data == null) {
            statusView.announceForAccessibility("未获得投屏授权，已取消")
            return
        }
        val ip = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, "").orEmpty()
        val mute = muteCheck.isChecked
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_MUTE, mute).apply()
        val intent = Intent(this, CaptureService::class.java).apply {
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_HOST, ip)
            putExtra(CaptureService.EXTRA_PORT, Protocol.PORT)
            putExtra(CaptureService.EXTRA_MUTE, mute)
        }
        startForegroundService(intent)
        statusView.announceForAccessibility("已开始，等待电脑应答")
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
