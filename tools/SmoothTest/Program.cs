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
        Console.WriteLine("== 均匀到达 ==");
        foreach (var writeRatio in new[] { 1.0, 1.0025, 0.9950, 1.0050 })
        {
            Run(writeRatio, false);
        }

        Console.WriteLine("== 突发到达（每块 2-6 包抖动）==");
        foreach (var writeRatio in new[] { 1.0, 1.0025, 0.9950 })
        {
            Run(writeRatio, true);
        }

        Console.WriteLine("== 立体声串道检验（左 +12000 / 右 -12000，变速下不应混音）==");
        foreach (var writeRatio in new[] { 1.0, 1.0025, 0.9950, 1.0050 })
        {
            RunStereo(writeRatio);
        }
    }

    private static void RunStereo(double writeRatio)
    {
        var buffer = new JitterBuffer(SampleRate, Channels, 16, 200);
        var player = new SmoothPlayer(buffer, SampleRate, Channels, 100);
        var pcm = BuildStereoDc();
        var readBuf = new byte[3840];
        var accum = 0.0;
        long sumL = 0, sumR = 0;
        var n = 0;
        for (var step = 0; step < 3000; step++)
        {
            accum += 4.0 * writeRatio;
            while (accum >= 1.0)
            {
                buffer.Write(pcm);
                accum -= 1.0;
            }
            player.Read(readBuf, 0, readBuf.Length);
            if (step < 100) continue; // 跳过启动 priming 阶段
            for (var i = 0; i < readBuf.Length / 4; i++)
            {
                short l = (short)(readBuf[i * 4] | (readBuf[i * 4 + 1] << 8));
                short r = (short)(readBuf[i * 4 + 2] | (readBuf[i * 4 + 3] << 8));
                sumL += l;
                sumR += r;
                n++;
            }
        }
        var avgL = (double)sumL / n;
        var avgR = (double)sumR / n;
        var ok = avgL > 10000 && avgR < -10000;
        Console.WriteLine($"速率 {writeRatio:F4}：左均值 {avgL:F0}（应≈+12000）右均值 {avgR:F0}（应≈-12000）欠载块 {player.UnderrunBlocks} => {(ok ? "通过" : "失败：存在串道/反相")}");
    }

    private static byte[] BuildStereoDc()
    {
        var pcm = new byte[FrameBytes];
        short l = 12000, r = -12000;
        for (var i = 0; i < 240; i++)
        {
            pcm[i * 4] = (byte)(l & 0xFF);
            pcm[i * 4 + 1] = (byte)((l >> 8) & 0xFF);
            pcm[i * 4 + 2] = (byte)(r & 0xFF);
            pcm[i * 4 + 3] = (byte)((r >> 8) & 0xFF);
        }
        return pcm;
    }

    private static void Run(double writeRatio, bool bursty)
    {
        var buffer = new JitterBuffer(SampleRate, Channels, 16, 200);
        var player = new SmoothPlayer(buffer, SampleRate, Channels, 100);

        var pcm = BuildSine();
        var readBuf = new byte[3840]; // 20 ms
        var accum = 0.0;
        var steps = 3000; // 60 秒
        var minLevel = double.MaxValue;
        var maxLevel = 0.0;
        var maxRatio = 0.0;
        var minRatio = 2.0;
        var discontinuity = 0;
        var lastTail = short.MinValue;
        var sw = Stopwatch.StartNew();
        int[] pattern = { 3, 5, 4, 3, 5, 4, 2, 6 };

        for (var step = 0; step < steps; step++)
        {
            var packets = bursty ? (double)pattern[step % pattern.Length] : 4.0;
            accum += packets * writeRatio;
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

            var head = (short)(readBuf[0] | (readBuf[1] << 8));
            var tail = (short)(readBuf[readBuf.Length - 4] | (readBuf[readBuf.Length - 3] << 8));
            if (lastTail != short.MinValue)
            {
                var delta = Math.Abs(head - lastTail);
                if (delta > 4000) discontinuity++;
            }
            lastTail = tail;
        }

        sw.Stop();
        Console.WriteLine($"速率 {writeRatio:F4} 突发={bursty}：水位 {minLevel:F0}-{maxLevel:F0}ms 比例 {minRatio:F5}-{maxRatio:F5} 估计 {player.DriftEstimate:F5} 欠载块 {player.UnderrunBlocks} 溢出 {buffer.OverrunDrops} 跳变 {discontinuity} 耗时 {sw.ElapsedMilliseconds}ms");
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
