package caileinet.audiolink

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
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
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

    companion object {
        private const val PREFS = "audiolink"
        private const val KEY_IP = "host"
    private const val KEY_PORT = "port"
        private const val KEY_MUTE = "mute_on_connect"
    private const val KEY_KEEP_AWAKE = "keep_awake"
        private const val KEY_PENDING_ACTIVE = "pending_active"
        private const val KEY_PENDING_MODE = "pending_mode"
        private const val KEY_PENDING_NAME = "pending_name"
        private const val KEY_PENDING_HOST = "pending_host"
        private const val KEY_PENDING_PORT = "pending_port"
        private const val KEY_PENDING_CONTROL = "pending_control"
        private const val KEY_PENDING_AP2 = "pending_ap2"
        private const val REQ_PERM = 1001
        private const val REQ_PROJECTION = 1002
        private val IP_PATTERN = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")
    }

    private lateinit var statusView: TextView
    private lateinit var detailView: TextView
    private lateinit var ipView: EditText
    private lateinit var findButton: Button
    private lateinit var actionButton: Button
    private lateinit var muteCheck: CheckBox
    private lateinit var wakeCheck: CheckBox
    private lateinit var setupView: TextView
    private lateinit var genericStatusView: TextView
    private lateinit var genericStopButton: Button
    private lateinit var dlnaButton: Button
    private lateinit var airplayButton: Button
    private lateinit var pcPage: View
    private lateinit var genericPage: View
    private lateinit var pcTabButton: Button
    private lateinit var genericTabButton: Button
    private lateinit var announcer: TextView
    private var announceToggle = false
    private var foundHost: String? = null
    private var foundPort = Protocol.PORT
    private val handler = Handler(Looper.getMainLooper())

    /** 通用连接目标：一个协议一个入口，选中设备后按该协议发起连接 */
    private data class GenericTarget(
        val mode: String,
        val name: String,
        val host: String,
        val port: Int,
        val control: String,
        val ap2: Boolean = false,
    )

    private var pendingGeneric: GenericTarget? = null
    private var afterPermission: (() -> Unit)? = null

    private var lastAnnouncedStatus: String? = null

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
            genericStatusView.text = CaptureService.status
            // 状态变化时同步播报，避免读屏停留在「等待应答」不跟随连接结果
            val curStatus = CaptureService.status
            if (curStatus != lastAnnouncedStatus) {
                lastAnnouncedStatus = curStatus
                announce(curStatus)
            }
            val active = state == CaptureState.CONNECTING || state == CaptureState.STREAMING
            genericStopButton.isEnabled = active
            handler.postDelayed(this, 400)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.init(applicationContext)
        // 清理上次分享遗留的导出文件：重启程序时分享目标早已读取完毕，删除安全。
        Logger.cleanupOldExports(this)
        VolumeGuard.restore(this, "应用启动自检")
        // 读回上次保存的 IP 与端口：自动发现到的端口可能不是默认值，进程重启后不能丢
        val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
        foundHost = prefs.getString(KEY_IP, "")?.ifBlank { null }
        foundPort = prefs.getInt(KEY_PORT, Protocol.PORT)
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
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        pcPage = buildPcPage()
        genericPage = buildGenericPage()

        val tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        pcTabButton = Button(this).apply {
            text = "PC连接"
            textSize = 17f
            minHeight = dp(52)
            setOnClickListener { selectTab(true) }
        }
        genericTabButton = Button(this).apply {
            text = "通用连接"
            textSize = 17f
            minHeight = dp(52)
            setOnClickListener { selectTab(false) }
        }
        tabBar.addView(pcTabButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        tabBar.addView(genericTabButton, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(tabBar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val content = FrameLayout(this)
        content.addView(pcPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        content.addView(genericPage, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        selectTab(true)

        // 无障碍播报：Android 16 起 announceForAccessibility 已弃用，
        // 改用 assertive 实时区域（live region），文本变化即由读屏播报，12-17 通用。
        announcer = TextView(this).apply {
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_ASSERTIVE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            textSize = 1f
        }
        root.addView(announcer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1))

        setContentView(root)
    }

    /** 通过实时区域播报一条消息；交替附加零宽字符保证重复内容也能再次播报 */
    private fun announce(message: CharSequence) {
        val msg = message.toString()
        announceToggle = !announceToggle
        announcer.text = if (announceToggle) msg else msg + "\u200B"
    }

    /** 切换「PC连接 / 通用连接」标签；选中态供读屏播报 */
    private fun selectTab(pc: Boolean) {
        pcPage.visibility = if (pc) View.VISIBLE else View.GONE
        genericPage.visibility = if (pc) View.GONE else View.VISIBLE
        pcTabButton.isSelected = pc
        genericTabButton.isSelected = !pc
        (if (pc) genericPage else pcPage).clearFocus()
    }

    private fun buildPcPage(): ScrollView {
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
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            textSize = 18f
            setText(getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, ""))
        }
        root.addView(ipView)

        findButton = Button(this).apply {
            text = "自动查找电脑"
            textSize = 16f
            minHeight = dp(52)
            setOnClickListener { startDiscovery() }
        }
        root.addView(findButton)

        muteCheck = CheckBox(this).apply {
            text = "连接成功后静音本机"
            textSize = 16f
            isChecked = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_MUTE, true)
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_MUTE, checked).apply()
            }
        }
        root.addView(muteCheck)

        wakeCheck = CheckBox(this).apply {
            text = "串流期间保持屏幕常亮（避免自动锁屏断开）"
            textSize = 16f
            isChecked = getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean(KEY_KEEP_AWAKE, true)
            setOnCheckedChangeListener { _, checked ->
                getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_KEEP_AWAKE, checked).apply()
            }
        }
        root.addView(wakeCheck)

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
            text = "分享日志"
            textSize = 16f
            minHeight = dp(52)
            setOnClickListener { shareLogsAndClear() }
        })

        root.addView(TextView(this).apply {
            text = "步骤：填好电脑 IP，点开始使用，在系统弹窗里点确认。连接成功后手机自动静音，声音从电脑出来。勾选保持屏幕常亮时，屏幕变暗但一直点亮，不会自动锁屏；按电源键手动锁屏仍会断开并恢复音量。点停止只停止连接，不会自动清空日志；需要日志时点分享日志，会合并成一个文件唤起系统分享，本地日志保留不删除。"
            textSize = 14f
            setPadding(0, dp(18), 0, 0)
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun buildGenericPage(): ScrollView {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(24))
        }

        root.addView(TextView(this).apply {
            text = "把手机声音推给电视、音箱等支持通用协议的设备。点协议按钮查找设备，找到后点设备名即连接；连接成功后手机自动静音，声音从设备出来。是否静音与保持常亮沿用 PC连接 页的勾选。"
            textSize = 15f
            setPadding(0, 0, 0, dp(12))
        })

        dlnaButton = Button(this).apply {
            text = "DLNA（电视 / 音箱）"
            textSize = 18f
            minHeight = dp(60)
            setOnClickListener { onProtocolClicked(CaptureService.MODE_DLNA) }
        }
        root.addView(dlnaButton)

        airplayButton = Button(this).apply {
            text = "AirPlay（音箱 / 接收端）"
            textSize = 18f
            minHeight = dp(60)
            setOnClickListener { onProtocolClicked(CaptureService.MODE_AIRPLAY) }
        }
        root.addView(airplayButton)

        genericStatusView = TextView(this).apply {
            text = CaptureService.status
            textSize = 18f
            setPadding(0, dp(16), 0, dp(8))
        }
        root.addView(genericStatusView)

        genericStopButton = Button(this).apply {
            text = "停止连接"
            textSize = 18f
            minHeight = dp(56)
            isEnabled = false
            setOnClickListener { stopOnly() }
        }
        root.addView(genericStopButton)

        root.addView(TextView(this).apply {
            text = "说明：DLNA 设备自身缓冲较大，延迟比 PC 连接高，适合听音乐。AirPlay 同时支持 AirPlay 1（shairport-sync、旧款 AirPort Express 等）与 AirPlay 2（小米 Sound 2 Pro 等新款音箱）；强制苹果认证或要求配对码的设备可能连不上。所有模式的声音都来自投屏采集，按电源键手动锁屏仍会断开并恢复音量。"
            textSize = 14f
            setPadding(0, dp(18), 0, 0)
        })

        return ScrollView(this).apply { addView(root) }
    }

    private fun onActionClicked() {
        when (CaptureService.state) {
            CaptureState.IDLE, CaptureState.STOPPED -> startFlow()
            else -> stopOnly()
        }
    }

    private fun startDiscovery() {
        val state = CaptureService.state
        if (state != CaptureState.IDLE && state != CaptureState.STOPPED) {
            showTip("当前正在连接或串流，请先停止再查找电脑。")
            return
        }
        findButton.isEnabled = false
        announce("正在局域网里查找电脑，大约需要几秒")
        Thread {
            val list = try {
                Discovery.scan()
            } catch (e: Exception) {
                Logger.e("Discover", "查找失败", e)
                emptyList()
            }
            handler.post {
                // 扫描期间页面可能已销毁/旋转，此时弹窗会 BadTokenException 崩溃
                if (isFinishing || isDestroyed) return@post
                findButton.isEnabled = true
                findButton.requestFocus()
                when {
                    list.isEmpty() -> {
                        announce("没有找到电脑")
                        showTip(
                            "没有找到电脑。请确认电脑端程序已启动、手机和电脑在同一局域网、电脑防火墙允许 UDP 47820 端口。也可以手动输入 IP。"
                        )
                    }
                    list.size == 1 -> applyPc(list[0])
                    else -> {
                        val labels = list.map { "${it.name}  ${it.host}" }
                        AlertDialog.Builder(this)
                            .setTitle("选择电脑")
                            .setItems(labels.toTypedArray()) { _, which -> applyPc(list[which]) }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun applyPc(pc: Discovery.Pc) {
        ipView.setText(pc.host)
        foundHost = pc.host
        foundPort = pc.port
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putString(KEY_IP, pc.host)
            .putInt(KEY_PORT, pc.port)
            .apply()
        announce("找到电脑 ${pc.name}，地址 ${pc.host}，端口 ${pc.port}，已填入输入框")
    }

    private fun startFlow() {
        ensurePermissions { requestProjection() }
    }

    private fun ensurePermissions(then: () -> Unit) {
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
            afterPermission = then
            requestPermissions(needed.toTypedArray(), REQ_PERM)
            announce("请先允许录音和通知权限")
            return
        }
        then()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM) {
            // 按权限名找录音结果：录音已授权时本次可能只申请了通知权限，
            // 固定取 grantResults[0] 会把通知被拒误判成录音被拒
            val audioIndex = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
            val audioGranted = audioIndex < 0 ||
                grantResults.getOrNull(audioIndex) == PackageManager.PERMISSION_GRANTED
            if (audioGranted) {
                val then = afterPermission
                afterPermission = null
                then?.invoke()
            } else {
                afterPermission = null
                showTip("没有录音权限无法采集音频，请在系统设置里授权后重试。")
            }
        }
    }

    /** 通用连接入口：一个协议一个按钮，点击即查找设备并发起连接 */
    private fun onProtocolClicked(mode: String) {
        val state = CaptureService.state
        if (state != CaptureState.IDLE && state != CaptureState.STOPPED) {
            showTip("当前正在连接或串流，请先停止再切换协议。")
            return
        }
        ensurePermissions { scanGeneric(mode) }
    }

    private fun scanGeneric(mode: String) {
        val label = if (mode == CaptureService.MODE_DLNA) "DLNA" else "AirPlay"
        dlnaButton.isEnabled = false
        airplayButton.isEnabled = false
        announce("正在局域网里查找 $label 设备，大约需要几秒")
        Thread {
            val targets: List<GenericTarget> = try {
                if (mode == CaptureService.MODE_DLNA) {
                    DlnaDiscovery.scan(this).map {
                        GenericTarget(mode, it.name, it.host, it.port, it.controlPath)
                    }
                } else {
                    RaopDiscovery.scan(this).map {
                        GenericTarget(mode, it.name, it.host, it.port, "", it.ap2)
                    }
                }
            } catch (e: Exception) {
                Logger.e("Generic", "$label 查找失败", e)
                emptyList()
            }
            handler.post {
                // 扫描期间页面可能已销毁/旋转，此时弹窗会 BadTokenException 崩溃
                if (isFinishing || isDestroyed) return@post
                dlnaButton.isEnabled = true
                airplayButton.isEnabled = true
                when {
                    targets.isEmpty() -> {
                        announce("没有找到 $label 设备")
                        showTip(
                            "没有找到 $label 设备。请确认设备已开机、和手机在同一局域网，且支持 $label。" +
                                    if (mode == CaptureService.MODE_AIRPLAY)
                                        "支持 AirPlay 1 与 AirPlay 2；强制苹果认证或要求配对码的设备可能连不上。" else ""
                        )
                    }
                    targets.size == 1 -> connectGeneric(targets[0])
                    else -> {
                        val labels = targets.map {
                            "${it.name}  ${it.host}" + if (it.ap2) "（AirPlay 2）" else ""
                        }
                        AlertDialog.Builder(this)
                            .setTitle("选择 $label 设备")
                            .setItems(labels.toTypedArray()) { _, which -> connectGeneric(targets[which]) }
                            .setNegativeButton("取消", null)
                            .show()
                    }
                }
            }
        }.start()
    }

    private fun connectGeneric(target: GenericTarget) {
        pendingGeneric = target
        // 持久化待连接目标：授权弹窗期间旋转/进程重建后仍能恢复，避免误当 PC 连接
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putBoolean(KEY_PENDING_ACTIVE, true)
            .putString(KEY_PENDING_MODE, target.mode)
            .putString(KEY_PENDING_NAME, target.name)
            .putString(KEY_PENDING_HOST, target.host)
            .putInt(KEY_PENDING_PORT, target.port)
            .putString(KEY_PENDING_CONTROL, target.control)
            .putBoolean(KEY_PENDING_AP2, target.ap2)
            .apply()
        try {
            val manager = getSystemService(MediaProjectionManager::class.java)
            @Suppress("DEPRECATION")
            startActivityForResult(manager.createScreenCaptureIntent(), REQ_PROJECTION)
        } catch (e: Exception) {
            pendingGeneric = null
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_PENDING_ACTIVE, false).apply()
            Logger.e("Activity", "打开授权弹窗失败", e)
            showTip("无法打开授权弹窗：" + (e.message ?: ""))
        }
    }

    private fun requestProjection() {
        pendingGeneric = null
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_PENDING_ACTIVE, false).apply()
        val ip = ipView.text.toString().trim()
        if (!IP_PATTERN.matches(ip)) {
            showTip("请输入正确的电脑 IP 地址，格式如 192.168.1.100")
            return
        }
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(KEY_IP, ip).apply()
        val port = if (foundHost == ip) foundPort else Protocol.PORT
        getSharedPreferences(PREFS, MODE_PRIVATE).edit()
            .putInt(KEY_PORT, port)
            .putBoolean(KEY_MUTE, muteCheck.isChecked)
            .putBoolean(KEY_KEEP_AWAKE, wakeCheck.isChecked)
            .apply()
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
            pendingGeneric = null
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putBoolean(KEY_PENDING_ACTIVE, false).apply()
            announce("未获得投屏授权，已取消")
            Logger.w("Activity", "用户取消了投屏授权")
            return
        }
        // 旋转/进程重建会丢失内存里的 pendingGeneric，从持久化恢复，避免误走 PC 连接
        if (pendingGeneric == null) {
            val p = getSharedPreferences(PREFS, MODE_PRIVATE)
            if (p.getBoolean(KEY_PENDING_ACTIVE, false)) {
                pendingGeneric = GenericTarget(
                    mode = p.getString(KEY_PENDING_MODE, CaptureService.MODE_PC) ?: CaptureService.MODE_PC,
                    name = p.getString(KEY_PENDING_NAME, "").orEmpty(),
                    host = p.getString(KEY_PENDING_HOST, "").orEmpty(),
                    port = p.getInt(KEY_PENDING_PORT, Protocol.PORT),
                    control = p.getString(KEY_PENDING_CONTROL, "").orEmpty(),
                    ap2 = p.getBoolean(KEY_PENDING_AP2, false),
                )
            }
        }
        val pending = pendingGeneric
        if (pending != null) {
            pendingGeneric = null
            val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
            prefs.edit().putBoolean(KEY_PENDING_ACTIVE, false).apply()
            val intent = Intent(this, CaptureService::class.java).apply {
                putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                putExtra(CaptureService.EXTRA_RESULT_DATA, data)
                putExtra(CaptureService.EXTRA_MODE, pending.mode)
                putExtra(CaptureService.EXTRA_HOST, pending.host)
                putExtra(CaptureService.EXTRA_PORT, pending.port)
                putExtra(CaptureService.EXTRA_TARGET_NAME, pending.name)
                putExtra(CaptureService.EXTRA_DLNA_CONTROL, pending.control)
                putExtra(CaptureService.EXTRA_AP2, pending.ap2)
                putExtra(CaptureService.EXTRA_MUTE, prefs.getBoolean(KEY_MUTE, true))
                putExtra(CaptureService.EXTRA_KEEP_AWAKE, prefs.getBoolean(KEY_KEEP_AWAKE, true))
            }
            startForegroundService(intent)
            announce("已开始，等待 ${pending.name} 应答")
            return
        }
        val ip = getSharedPreferences(PREFS, MODE_PRIVATE).getString(KEY_IP, "").orEmpty()
        val port = getSharedPreferences(PREFS, MODE_PRIVATE).getInt(KEY_PORT, Protocol.PORT)
        val intent = Intent(this, CaptureService::class.java).apply {
            putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
            putExtra(CaptureService.EXTRA_RESULT_DATA, data)
            putExtra(CaptureService.EXTRA_HOST, ip)
            putExtra(CaptureService.EXTRA_PORT, port)
            putExtra(CaptureService.EXTRA_MUTE, muteCheck.isChecked)
            putExtra(CaptureService.EXTRA_KEEP_AWAKE, wakeCheck.isChecked)
        }
        startForegroundService(intent)
        announce("已开始，等待电脑应答")
    }

    private fun stopOnly() {
        startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
        announce("正在停止。日志不会清空，需要时点分享日志")
    }

    private fun shareLogsAndClear() {
        // 日志合并/读取可能达数 MB，放后台线程，避免主线程 IO 触发 ANR
        announce("正在准备日志…")
        Thread {
            // 先清理超过保护期的历史导出文件；保护期内的可能仍被上次的分享目标读取，不能删。
            Logger.cleanupOldExports(this)
            val export = Logger.prepareShareFile(this)
            // 超过 300KB 的导出不读进内存（EXTRA_TEXT 上限 10 万字符，读了也用不上）
            val text = if (export != null && export.length() <= 300_000) try { export.readText() } catch (_: Exception) { "" } else ""
            handler.post {
                if (isFinishing || isDestroyed) return@post
                if (export == null) {
                    announce("暂无可分享的日志")
                    showTip("应用私有目录里还没有日志。连接过一次之后才会有。")
                    return@post
                }
                val rel = export.relativeTo(filesDir).path.replace('\\', '/')
                val uri = Uri.parse("content://caileinet.audiolink.logfiles/$rel")
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, "PhoneAudioLink 日志")
                    // 聊天类应用收 text/plain 时只读 EXTRA_TEXT，不读文件流；
                    // 内容不大时把全文一并带上，文件类应用仍走 EXTRA_STREAM。
                    // 超过 10 万字符不带，避免超出 Binder 事务上限导致分享整体失败。
                    if (text.isNotEmpty() && text.length <= 100_000) {
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    clipData = ClipData.newRawUri("PhoneAudioLink 日志", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                try {
                    startActivity(Intent.createChooser(intent, "分享日志"))
                } catch (e: Exception) {
                    Logger.e("Activity", "唤起系统分享失败", e)
                    showTip("唤起系统分享失败，日志保留在 files/logs。")
                    return@post
                }
                // 原始日志与导出副本都保留：系统分享无法确认目标是否读到，提前删除会丢日志。
                announce("已唤起系统分享，本地日志保留。导出副本超过 5 分钟后自动清理")
            }
        }.start()
    }

    private fun isIgnoringBattery(): Boolean = try {
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    } catch (e: Exception) {
        false
    }

    private fun canDrawOverlays(): Boolean = try {
        Settings.canDrawOverlays(this)
    } catch (e: Exception) {
        false
    }

    private fun updateSetupStatus() {
        val battery = if (isIgnoringBattery()) {
            "后台限制：已加入电池优化白名单。若仍被系统杀掉，还需在系统设置里允许自启动与后台运行。"
        } else {
            "后台限制：尚未加入电池优化白名单，息屏后系统可能断开连接，建议点下方按钮设置。"
        }
        val overlay = if (canDrawOverlays()) {
            "防止锁屏：悬浮窗权限已允许，串流时可保持屏幕常亮。"
        } else {
            "防止锁屏：尚未允许悬浮窗权限，开启防止锁屏开关也不会生效，建议点下方按钮设置。"
        }
        setupView.text = battery + "\n" + overlay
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
        } else if (!canDrawOverlays()) {
            AlertDialog.Builder(this)
                .setTitle("防止锁屏设置")
                .setMessage("防止锁屏需要一个不可见的悬浮窗保持屏幕常亮。点去设置后，允许本应用显示在其他应用上层。")
                .setPositiveButton("去设置") { _, _ -> openOverlaySettings() }
                .setNegativeButton("稍后", null)
                .show()
        } else {
            AlertDialog.Builder(this)
                .setTitle("后台保活设置")
                .setMessage("电池优化白名单与悬浮窗权限都已允许。若息屏后仍被断开，还需要在系统设置里把本应用设为允许自启动、后台运行不限制。")
                .setPositiveButton("打开应用详情") { _, _ -> openAppDetails() }
                .setNegativeButton("取消", null)
                .show()
        }
        announce(setupView.text)
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            Logger.w("Activity", "打开悬浮窗设置失败：" + e.message)
            openAppDetails()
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
        announce(message)
        AlertDialog.Builder(this)
            .setTitle("提示")
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
