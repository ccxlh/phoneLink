using System;
using System.IO;
using System.Text.Json;

namespace PhoneAudioLink.Pc;

/// <summary>绿色配置：只写 exe 同目录 data 文件夹内的 config.json，不写注册表、不写用户目录。</summary>
public static class Config
{
    /// <summary>运行数据根目录：exe 同目录的 data 文件夹，配置与日志都归拢在其中。</summary>
    public static string DataDir => Path.Combine(AppContext.BaseDirectory, "data");

    private static string FilePath => Path.Combine(DataDir, "config.json");

    public sealed class Data
    {
        public int Port { get; set; } = AudioEngine.DefaultPort;
    }

    public static Data Load()
    {
        try
        {
            if (File.Exists(FilePath))
            {
                var data = JsonSerializer.Deserialize<Data>(File.ReadAllText(FilePath));
                if (data != null && data.Port is >= 1024 and <= 65535) return data;
            }
        }
        catch
        {
            // 配置损坏时回退默认，不影响运行
        }
        return new Data();
    }

    public static void Save(Data data)
    {
        try
        {
            Directory.CreateDirectory(DataDir);
            File.WriteAllText(FilePath, JsonSerializer.Serialize(data, new JsonSerializerOptions { WriteIndented = true }));
        }
        catch (Exception ex)
        {
            Log.W("Config", "保存配置失败：" + ex.Message);
        }
    }
}