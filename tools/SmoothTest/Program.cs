using System;
using System.Diagnostics;
using PhoneAudioLink.Pc;

internal static class SmoothTest
{
    private const int SampleRate = 48000;
    private const int Channels = 2;
    private const int FrameBytes = 240 * 4; // 5 ms

    private static void Main()
    {
        foreach (var writeRatio in new[] { 1.0, 1.005, 0.995, 1.0025 })
        {
            Run(writeRatio);
        }
    }

    private static void Run(double writeRatio)
    {
        var buffer = new JitterBuffer(SampleRate, Channels, 16, 200);
        var player = new SmoothPlayer(buffer, SampleRate, Channels, 60);

        var pcm = BuildSine();
        var readBuf = new byte[3840]; // 20 ms
        var accum = 0.0;
        var steps = 3000; // 60 秒
        var minLevel = double.MaxValue;
        var maxLevel = 0.0;
        var maxRatio = 0.0;
        var minRatio = 2.0;
        var silenceFrames = 0;
        var discontinuity = 0;
        var lastTail = short.MinValue;
        var sw = Stopwatch.StartNew();

        for (var step = 0; step < steps; step++)
        {
            // 这 20 ms 内手机发出的包数按 writeRatio 漂移
            accum += 4 * writeRatio;
            while (accum >= 1.0)
            {
                buffer.Write(pcm);
                accum -= 1.0;
            }

            var before = player.LevelMs;
            minLevel = Math.Min(minLevel, before);
            maxLevel = Math.Max(maxLevel, before);

            player.Read(readBuf, 0, readBuf.Length);

            maxRatio = Math.Max(maxRatio, player.Ratio);
            minRatio = Math.Min(minRatio, player.Ratio);

            if (step % 100 == 99)
                Console.WriteLine($"    step {step + 1} 水位 {before:F1}ms 斜率 {player.Slope:F5} 比例 {player.Ratio:F5}");

            // 输出连续性：相邻块首尾差异不应突变（正弦 1 kHz 每样本变化有界）
            var head = (short)(readBuf[0] | (readBuf[1] << 8));
            var tail = (short)(readBuf[readBuf.Length - 4] | (readBuf[readBuf.Length - 3] << 8));
            if (head == 0 && tail == 0) silenceFrames++;
            if (lastTail != short.MinValue)
            {
                var delta = Math.Abs(head - lastTail);
                if (delta > 4000) discontinuity++;
            }
            lastTail = tail;
        }

        sw.Stop();
        Console.WriteLine($"写入比例 {writeRatio:F4}：水位 {minLevel:F0}-{maxLevel:F0}ms 比例 {minRatio:F5}-{maxRatio:F5} 静音块 {silenceFrames} 突变 {discontinuity} 溢出 {buffer.OverrunDrops} 欠载 {player.Underruns} 耗时 {sw.ElapsedMilliseconds}ms");
    }

    private static byte[] BuildSine()
    {
        var pcm = new byte[FrameBytes];
        for (var i = 0; i < 240; i++)
        {
            var v = (short)Math.Round(12000 * Math.Sin(2 * Math.PI * 1000 * i / SampleRate));
            pcm[i * 4] = (byte)(v & 0xFF);
            pcm[i * 4 + 1] = (byte)((v >> 8) & 0xFF);
            pcm[i * 4 + 2] = pcm[i * 4];
            pcm[i * 4 + 3] = pcm[i * 4 + 1];
        }
        return pcm;
    }
}
