using System;
using System.IO;
using System.Text;

namespace PhoneAudioLink.Pc;

/// <summary>日志同时写控制台和 exe 同目录 logs 下的文件。</summary>
public static class Log
{
    private static StreamWriter? _writer;
    private static readonly object Gate = new();

    public static string FilePath { get; private set; } = "";

    public static void Init(string baseDir)
    {
        try
        {
            var dir = Path.Combine(baseDir, "logs");
            Directory.CreateDirectory(dir);
            FilePath = Path.Combine(dir, $"pc-{DateTime.Now:yyyyMMdd-HHmmss}.log");
            _writer = new StreamWriter(FilePath, true, Encoding.UTF8) { AutoFlush = true };
        }
        catch
        {
            _writer = null;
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
                _writer?.WriteLine(line);
            }
            catch
            {
                // 日志失败不影响主流程
            }
        }
    }
}
