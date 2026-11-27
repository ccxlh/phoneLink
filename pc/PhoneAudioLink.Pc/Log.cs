using System;
using System.IO;
using System.Linq;
using System.Text;

namespace PhoneAudioLink.Pc;

/// <summary>
/// 日志同时写控制台和 exe 同目录 logs 下的文件。
/// 自动轮换保护：单文件超过 2 MB 滚到新文件；日志文件总数超过 8 个时删除最旧的，
/// 避免长期运行或多次启动导致日志无限累积。
/// </summary>
public static class Log
{
    private const long MaxFileBytes = 2 * 1024 * 1024;
    private const int MaxFiles = 8;

    private static StreamWriter? _writer;
    private static readonly object Gate = new();
    private static string _dir = "";
    private static string _baseName = "";
    private static int _index = 1;
    private static long _bytes;

    public static string FilePath { get; private set; } = "";

    public static void Init(string baseDir)
    {
        lock (Gate)
        {
            try
            {
                _dir = Path.Combine(baseDir, "logs");
                Directory.CreateDirectory(_dir);
                _baseName = $"pc-{DateTime.Now:yyyyMMdd-HHmmss}";
                _index = 1;
                PruneLocked();
                OpenLocked();
            }
            catch
            {
                _writer = null;
            }
        }
    }

    private static void OpenLocked()
    {
        var name = _index == 1 ? $"{_baseName}.log" : $"{_baseName}-{_index}.log";
        FilePath = Path.Combine(_dir, name);
        _writer = new StreamWriter(FilePath, true, Encoding.UTF8) { AutoFlush = true };
        _bytes = new FileInfo(FilePath).Length;
    }

    private static void RotateLocked()
    {
        try
        {
            _writer?.Dispose();
            _index++;
            PruneLocked();
            OpenLocked();
        }
        catch
        {
            _writer = null;
        }
    }

    /// <summary>按修改时间删除最旧的文件，使总数不超过上限（不含即将新建的当前文件）。</summary>
    private static void PruneLocked()
    {
        try
        {
            var files = new DirectoryInfo(_dir).GetFiles("pc-*.log")
                .OrderBy(f => f.LastWriteTimeUtc)
                .ToList();
            // 轮换时新文件尚未创建，这里保留 MaxFiles-1 个旧文件，给新文件留位
            while (files.Count >= MaxFiles)
            {
                try { files[0].Delete(); } catch { }
                files.RemoveAt(0);
            }
        }
        catch
        {
            // 清理失败不影响日志写入
        }
    }

    public static void I(string tag, string message) => Write("I", tag, message);
    public static void W(string tag, string message) => Write("W", tag, message);

    private static void Write(string level, string tag, string message)
    {
        var line = $"{DateTime.Now:HH:mm:ss.fff} {level} [{tag}] {message}";
        Console.WriteLine(line);
        lock (Gate)
        {
            try
            {
                if (_writer == null) return;
                _writer.WriteLine(line);
                _bytes += Encoding.UTF8.GetByteCount(line) + Environment.NewLine.Length;
                if (_bytes >= MaxFileBytes) RotateLocked();
            }
            catch
            {
                // 日志失败不影响主流程
            }
        }
    }
}