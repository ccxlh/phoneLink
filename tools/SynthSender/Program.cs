using System;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;

/// <summary>
/// 协议合成发送器：按 PhoneAudioLink 协议以固定节奏发送正弦 PCM，用于没有手机时复现与诊断。
/// 用法：SynthSender --port 47899 --seconds 20 --drift 1.002
/// </summary>
internal static class SynthSender
{
    private const int SampleRate = 48000;
    private const int Channels = 2;
    private const int FrameSamples = 240;           // 5 ms
    private static readonly int FrameBytes = FrameSamples * Channels * 2; // 960

    private static void Main(string[] args)
    {
        var port = 47899;
        var seconds = 20.0;
        var drift = 1.0;
        var host = "127.0.0.1";
        var gapMs = 0.0;        // 每次注入的空档长度，0 表示不注入
        var gapEvery = 20.0;    // 每隔多少秒注入一次
        var gapStart = 15.0;    // 第一次注入从第几秒开始

        for (var i = 0; i < args.Length - 1; i++)
        {
            switch (args[i])
            {
                case "--port": port = int.Parse(args[i + 1]); break;
                case "--seconds": seconds = double.Parse(args[i + 1]); break;
                case "--drift": drift = double.Parse(args[i + 1]); break;
                case "--host": host = args[i + 1]; break;
                case "--gap-ms": gapMs = double.Parse(args[i + 1]); break;
                case "--gap-every": gapEvery = double.Parse(args[i + 1]); break;
                case "--gap-start": gapStart = double.Parse(args[i + 1]); break;
            }
        }

        var session = 0x5A5A0001u;
        using var udp = new UdpClient();
        var target = new IPEndPoint(IPAddress.Parse(host), port);

        var pcm = BuildSine();
        var nowMs = DateTimeOffset.Now.ToUnixTimeMilliseconds();
        var hello = Build(1, 0, 0, $"48000,2,16,1.0.0,SYNTH,{nowMs}", session);
        udp.Send(hello, hello.Length, target);

        Console.WriteLine($"已连接 {host}:{port} 会话 {session} 速率 {drift:F4} 时长 {seconds:F1}s" +
                          (gapMs > 0 ? $" 空档 {gapMs:F0}ms/每 {gapEvery:F0}s" : ""));

        var sw = Stopwatch.StartNew();
        var seq = 0u;
        var sent = 0L;
        var nextGapAt = gapStart;
        while (sw.Elapsed.TotalSeconds < seconds)
        {
            // 模拟空口调度：暂停发送，恢复后按原计划把欠下的包一次连续补上
            if (gapMs > 0 && sw.Elapsed.TotalSeconds >= nextGapAt && sw.Elapsed.TotalSeconds < nextGapAt + 0.5)
            {
                nextGapAt += gapEvery;
                Thread.Sleep((int)gapMs);
            }

            var targetTime = sent * 0.005 / drift;
            while (sw.Elapsed.TotalSeconds < targetTime) Thread.SpinWait(8);
            var packet = Build(0, seq, (long)(sw.Elapsed.TotalMilliseconds * 1000), null, session, pcm);
            udp.Send(packet, packet.Length, target);
            seq++;
            sent++;
        }

        var bye = Build(4, seq, (long)(sw.Elapsed.TotalMilliseconds * 1000), null, session);
        udp.Send(bye, bye.Length, target);
        Console.WriteLine($"发送完毕 {sent} 包，实际 {sent / sw.Elapsed.TotalSeconds:F1} 包/秒");
    }

    private static byte[] Build(byte type, uint seq, long tsUs, string text, uint session, byte[] payload = null)
    {
        if (text != null) payload = Encoding.UTF8.GetBytes(text);
        payload ??= Array.Empty<byte>();
        var buf = new byte[23 + payload.Length];
        buf[0] = 0x44; buf[1] = 0x41; buf[2] = 0x4C; buf[3] = 0x31;
        buf[4] = type;
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(5, 4), seq);
        BinaryPrimitives.WriteInt64LittleEndian(buf.AsSpan(9, 8), tsUs);
        BinaryPrimitives.WriteUInt16LittleEndian(buf.AsSpan(17, 2), (ushort)payload.Length);
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(19, 4), session);
        payload.CopyTo(buf, 23);
        return buf;
    }

    private static byte[] BuildSine()
    {
        var pcm = new byte[FrameBytes];
        for (var i = 0; i < FrameSamples; i++)
        {
            var v = (short)Math.Round(600 * Math.Sin(2 * Math.PI * 1000 * i / SampleRate));
            pcm[i * 4] = (byte)(v & 0xFF);
            pcm[i * 4 + 1] = (byte)((v >> 8) & 0xFF);
            pcm[i * 4 + 2] = pcm[i * 4];
            pcm[i * 4 + 3] = pcm[i * 4 + 1];
        }
        return pcm;
    }
}
