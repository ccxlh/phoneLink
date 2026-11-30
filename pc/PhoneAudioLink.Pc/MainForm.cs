using System;
using System.Diagnostics;
using System.Drawing;
using System.IO;
using System.Windows.Forms;

namespace PhoneAudioLink.Pc;

/// <summary>
/// 设置与状态窗口。读屏友好：控件均有可访问名称与助记符，状态用固定标签呈现。
/// 关闭按钮最小化到托盘，托盘菜单或“退出”按钮才真正退出。
/// </summary>
public sealed class MainForm : Form
{
    private readonly AudioEngine _engine;
    private readonly System.Windows.Forms.Timer _timer = new() { Interval = 500 };
    private readonly NotifyIcon _tray;
    private bool _reallyExit;

    private readonly Label _lblConn = new() { AutoSize = true, Text = "连接状态：未连接" };
    private readonly Label _lblRemote = new() { AutoSize = true, Text = "手机地址：—" };
    private readonly Label _lblLevel = new() { AutoSize = true, Text = "水位 / 目标：—" };
    private readonly Label _lblErr = new() { AutoSize = true, Text = "欠载块 / 溢出：0 / 0" };
    private readonly Label _lblOutput = new() { AutoSize = true, Text = "输出状态：—" };
    private readonly Label _lblDevice = new() { AutoSize = true, Text = "输出设备：—" };
    private readonly NumericUpDown _numPort = new() { Minimum = 1024, Maximum = 65535, Width = 100 };
    private readonly Button _btnDisconnect = new() { Text = "断开连接(&D)", Size = new Size(140, 32), Enabled = false };

    public MainForm(AudioEngine engine)
    {
        _engine = engine;
        Text = "PhoneAudioLink PC 接收端";
        FormBorderStyle = FormBorderStyle.FixedSingle;
        MaximizeBox = false;
        StartPosition = FormStartPosition.CenterScreen;
        ClientSize = new Size(500, 360);
        Font = new Font("Microsoft YaHei UI", 9F);

        var grpStatus = new GroupBox { Text = "运行状态", Location = new Point(12, 12), Size = new Size(476, 150) };
        _lblConn.Location = new Point(16, 28);
        _lblRemote.Location = new Point(16, 52);
        _lblLevel.Location = new Point(16, 76);
        _lblErr.Location = new Point(16, 100);
        _lblOutput.Location = new Point(16, 124);
        _lblConn.AccessibleName = "连接状态";
        _lblRemote.AccessibleName = "手机地址";
        _lblLevel.AccessibleName = "水位与目标";
        _lblErr.AccessibleName = "欠载块与溢出";
        _lblOutput.AccessibleName = "输出状态";
        grpStatus.Controls.AddRange(new Control[] { _lblConn, _lblRemote, _lblLevel, _lblErr, _lblOutput });

        var grpSettings = new GroupBox { Text = "设置", Location = new Point(12, 170), Size = new Size(476, 92) };
        var lblPort = new Label { Text = "监听端口(&P)：", AutoSize = true, Location = new Point(16, 30) };
        _numPort.Location = new Point(120, 26);
        _numPort.Value = Math.Clamp(engine.Port, 1024, 65535);
        _numPort.AccessibleName = "监听端口";
        var btnApply = new Button { Text = "应用端口(&A)", Location = new Point(240, 24), Size = new Size(110, 28) };
        btnApply.Click += (_, _) => ApplyPort();
        _lblDevice.Location = new Point(16, 62);
        _lblDevice.AccessibleName = "输出设备";
        grpSettings.Controls.AddRange(new Control[] { lblPort, _numPort, btnApply, _lblDevice });

        _btnDisconnect.Location = new Point(12, 272);
        _btnDisconnect.Click += (_, _) => _engine.Disconnect();
        var btnOpenLog = new Button { Text = "打开日志文件夹(&L)", Location = new Point(160, 272), Size = new Size(170, 32) };
        btnOpenLog.Click += (_, _) => OpenLogFolder();
        var btnExit = new Button { Text = "退出(&X)", Location = new Point(338, 272), Size = new Size(150, 32) };
        btnExit.Click += (_, _) => RealExit();

        var lblHint = new Label
        {
            Text = "关闭按钮或 ESC 隐藏到托盘；托盘菜单可显示窗口或退出。",
            AutoSize = true,
            Location = new Point(12, 318)
        };

        Controls.AddRange(new Control[] { grpStatus, grpSettings, _btnDisconnect, btnOpenLog, btnExit, lblHint });

        var menu = new ContextMenuStrip();
        menu.Items.Add("显示主窗口(&S)", null, (_, _) => ShowWindow());
        menu.Items.Add("退出(&X)", null, (_, _) => RealExit());
        _tray = new NotifyIcon
        {
            Icon = SystemIcons.Application,
            Text = "PhoneAudioLink PC 接收端",
            ContextMenuStrip = menu,
            Visible = true
        };
        _tray.DoubleClick += (_, _) => ShowWindow();
        // 读屏软件的“激活”（回车）通常派发为单击而非双击，这里单击左键也打开主界面，
        // 保证键盘回车能打开窗口；右键仍弹出菜单。
        _tray.MouseClick += (_, e) => { if (e.Button == MouseButtons.Left) ShowWindow(); };

        _timer.Tick += (_, _) => RefreshStatus();
        _timer.Start();
        RefreshStatus();
    }

    private void ApplyPort()
    {
        var port = (int)_numPort.Value;
        if (port == _engine.Port)
        {
            MessageBox.Show(this, "端口未变化。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }
        var oldPort = _engine.Port;
        try
        {
            _engine.Restart(port);
        }
        catch (Exception ex)
        {
            // 新端口绑定失败（如被占用）：恢复原端口监听，避免引擎停在无监听状态
            try { _engine.Restart(oldPort); } catch { }
            _numPort.Value = Math.Clamp(oldPort, 1024, 65535);
            RefreshStatus();
            MessageBox.Show(this, $"改用端口 {port} 失败：{ex.Message}\n已恢复原端口 {oldPort}。", "错误", MessageBoxButtons.OK, MessageBoxIcon.Error);
            return;
        }
        var data = Config.Load();
        data.Port = port;
        Config.Save(data);
        RefreshStatus();
        MessageBox.Show(this, $"已改用端口 {port} 重新监听。", "提示", MessageBoxButtons.OK, MessageBoxIcon.Information);
    }

    private void OpenLogFolder()
    {
        try
        {
            var dir = Path.Combine(AppContext.BaseDirectory, "logs");
            Directory.CreateDirectory(dir);
            Process.Start(new ProcessStartInfo { FileName = dir, UseShellExecute = true });
        }
        catch (Exception ex)
        {
            MessageBox.Show(this, "打开日志文件夹失败：" + ex.Message, "错误", MessageBoxButtons.OK, MessageBoxIcon.Error);
        }
    }

    private void RefreshStatus()
    {
        if (IsDisposed) return;
        var s = _engine.GetStatus();
        _lblConn.Text = s.Streaming ? "连接状态：串流中" : "连接状态：未连接";
        _lblRemote.Text = "手机地址：" + (string.IsNullOrEmpty(s.Remote) ? "—" : s.Remote);
        _lblLevel.Text = s.Streaming ? $"水位 / 目标：{s.LevelMs} / {s.TargetMs} ms" : "水位 / 目标：—";
        _lblErr.Text = $"欠载块 / 溢出：{s.UnderrunBlocks} / {s.OverrunDrops}";
        _lblOutput.Text = "输出状态：" + s.PlaybackState;
        _lblDevice.Text = "输出设备：" + (string.IsNullOrEmpty(s.Device) ? "—" : s.Device);
        _btnDisconnect.Enabled = s.Streaming;
        _tray.Text = s.Streaming ? "PhoneAudioLink：串流中" : "PhoneAudioLink：未连接";
    }

    /// <summary>按 ESC 隐藏到托盘（与关闭按钮一致）。</summary>
    protected override bool ProcessCmdKey(ref Message msg, Keys keyData)
    {
        if (keyData == Keys.Escape)
        {
            Hide();
            return true;
        }
        return base.ProcessCmdKey(ref msg, keyData);
    }

    private void ShowWindow()
    {
        Show();
        WindowState = FormWindowState.Normal;
        Activate();
    }

    private void RealExit()
    {
        _reallyExit = true;
        _timer.Stop();
        _tray.Visible = false;
        _tray.Dispose();
        _engine.Stop();
        Application.Exit();
    }

    protected override void OnFormClosing(FormClosingEventArgs e)
    {
        // 仅用户主动关闭时隐藏到托盘；Windows 关机/注销等系统关闭必须放行，否则会阻止系统关机
        if (!_reallyExit && e.CloseReason == CloseReason.UserClosing)
        {
            e.Cancel = true;
            Hide();
            return;
        }
        base.OnFormClosing(e);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _timer.Dispose();
            if (!_reallyExit)
            {
                _tray.Visible = false;
                _tray.Dispose();
            }
        }
        base.Dispose(disposing);
    }
}