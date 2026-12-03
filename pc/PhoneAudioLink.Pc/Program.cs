using System;
using System.IO;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace PhoneAudioLink.Pc;

internal static class Program
{
    [DllImport("kernel32.dll")]
    private static extern bool AllocConsole();

    [STAThread]
    private static void Main(string[] args)
    {
        // 单实例限制：同一用户会话下只允许一个进程。已有实例时提示并退出，不启动新进程。
        using var mutex = new Mutex(true, @"Local\PhoneAudioLink.Pc.SingleInstance", out var createdNew);
        if (!createdNew)
        {
            MessageBox.Show("PhoneAudioLink PC 接收端已在运行，请勿重复启动。\n如需打开主界面，请在托盘图标上操作。",
                "程序已在运行", MessageBoxButtons.OK, MessageBoxIcon.Information);
            return;
        }

        var console = Array.Exists(args, a => a == "--console");
        MigrateLegacyData();
        var port = Config.Load().Port;
        for (var i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--port" && int.TryParse(args[i + 1], out var p) && p is >= 1024 and <= 65535)
                port = p;
        }

        Log.Init(Config.DataDir);
        var engine = new AudioEngine();

        if (console)
        {
            // 诊断模式：分配控制台输出日志，引擎逻辑与图形模式完全一致
            AllocConsole();
            Console.SetOut(new StreamWriter(Console.OpenStandardOutput()) { AutoFlush = true });
            engine.Start(port);
            Log.I("Start", "诊断模式：日志同时输出到控制台。结束进程即退出。");
            Thread.Sleep(Timeout.Infinite);
        }
        else
        {
            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            engine.Start(port);
            Application.Run(new MainForm(engine));
            engine.Stop();
        }
    }

    /// <summary>
    /// 旧版把 config.json 与 logs 直接放在 exe 同目录；归拢到 data 文件夹后，
    /// 首次启动把旧文件迁移过去，避免用户已有配置与日志丢失。迁移失败不影响运行。
    /// </summary>
    private static void MigrateLegacyData()
    {
        try
        {
            var baseDir = AppContext.BaseDirectory;
            var dataDir = Config.DataDir;
            var oldConfig = Path.Combine(baseDir, "config.json");
            var newConfig = Path.Combine(dataDir, "config.json");
            if (File.Exists(oldConfig) && !File.Exists(newConfig))
            {
                Directory.CreateDirectory(dataDir);
                File.Move(oldConfig, newConfig);
            }
            var oldLogs = Path.Combine(baseDir, "logs");
            var newLogs = Path.Combine(dataDir, "logs");
            if (Directory.Exists(oldLogs) && !Directory.Exists(newLogs))
            {
                Directory.CreateDirectory(dataDir);
                Directory.Move(oldLogs, newLogs);
            }
        }
        catch
        {
            // 迁移失败时按新目录全新开始，不阻断启动
        }
    }
}