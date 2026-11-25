using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading.Tasks;
using NAudio.CoreAudioApi;
using NAudio.Wave;

namespace PhoneAudioLink.Pc;

internal static class Program
{
    private const int DefaultPort = 47820;
    private const int SampleRate = 48000;
    private const int Channels = 2;
    private const int BitsPerSample = 16;

    private static uint _sessionId;
    private static IPEndPoint? _remote;
    private static DateTime _lastPacketUtc = DateTime.MinValue;
    private static bool _streaming;
    private static long _lastSeq = -1;
    private static long _lostPackets;
    private static long _audioPackets;

    private static async Task Main(string[] args)
    {
        var port = DefaultPort;
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--port" && int.TryParse(args[i + 1], out var p)) port = p;
        }

        Console.OutputEncoding = Encoding.UTF8;
        Console.WriteLine("PhoneAudioLink PC 接收端 (M0)");
        Console.WriteLine($"监听 UDP 端口 {port}，音频 {SampleRate} Hz / {Channels} 声道 / {BitsPerSample} bit");
        Console.WriteLine("本机 IPv4 地址：");
        foreach (var ip in GetLocalIPv4())
            Console.WriteLine("  " + ip);
        Console.WriteLine("等待手机连接……");

        var buffer = new JitterBuffer(SampleRate, Channels, BitsPerSample, 200);
        var provider = new JitterProvider(buffer, SampleRate, Channels);

        using var output = new WasapiOut(AudioClientShareMode.Shared, 20);
        output.Init(provider);
        output.Play();

        using var udp = new UdpClient(new IPEndPoint(IPAddress.Any, port));
        _ = Task.Run(() => ReceiveLoop(udp, buffer));
        _ = Task.Run(() => HeartbeatLoop(udp));

        var lastReport = DateTime.UtcNow;
        while (true)
        {
            await Task.Delay(200);
            var now = DateTime.UtcNow;

            if (_streaming && (now - _lastPacketUtc).TotalSeconds > 3)
            {
                _streaming = false;
                buffer.Clear();
                Console.WriteLine($"[{now:HH:mm:ss}] 断线：3 秒未收到手机数据，已停止输出");
                _remote = null;
                _sessionId = 0;
            }

            if ((now - lastReport).TotalSeconds >= 1)
            {
                lastReport = now;
                if (_streaming)
                {
                    Console.WriteLine($"[{now:HH:mm:ss}] 播放中 缓冲 {buffer.BufferedMs}ms 包 {_audioPackets} 丢 {_lostPackets} 欠载 {buffer.UnderrunReads} 溢出丢 {buffer.OverrunDrops}");
                }
            }
        }
    }

    private static async Task ReceiveLoop(UdpClient udp, JitterBuffer buffer)
    {
        while (true)
        {
            UdpReceiveResult result;
            try
            {
                result = await udp.ReceiveAsync();
            }
            catch (Exception ex)
            {
                Console.WriteLine("接收异常：" + ex.Message);
                await Task.Delay(500);
                continue;
            }

            if (!Protocol.TryParse(result.Buffer, out var packet)) continue;

            switch (packet.Type)
            {
                case PacketType.Hello:
                    HandleHello(udp, result, packet);
                    break;

                case PacketType.Audio:
                    if (!_streaming || packet.SessionId != _sessionId) break;
                    if (_remote != null && !result.RemoteEndPoint.Equals(_remote)) break;
                    if (_lastSeq >= 0 && packet.Seq != _lastSeq + 1)
                    {
                        var gap = packet.Seq - _lastSeq - 1;
                        if (gap > 0 && gap < 1000) _lostPackets += gap;
                    }
                    _lastSeq = packet.Seq;
                    _audioPackets++;
                    _lastPacketUtc = DateTime.UtcNow;
                    buffer.Write(packet.Payload);
                    break;

                case PacketType.KeepAlive:
                    if (packet.SessionId == _sessionId) _lastPacketUtc = DateTime.UtcNow;
                    break;

                case PacketType.Bye:
                    if (packet.SessionId == _sessionId)
                    {
                        _streaming = false;
                        buffer.Clear();
                        Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] 手机已主动断开");
                    }
                    break;
            }
        }
    }

    private static void HandleHello(UdpClient udp, UdpReceiveResult result, Packet packet)
    {
        var info = packet.PayloadText;
        var isNew = packet.SessionId != _sessionId || _remote == null || !result.RemoteEndPoint.Equals(_remote);
        if (isNew)
        {
            bufferReset();
            _sessionId = packet.SessionId;
            _remote = result.RemoteEndPoint;
            _lastSeq = -1;
            _lostPackets = 0;
            _audioPackets = 0;
            Console.WriteLine($"[{DateTime.Now:HH:mm:ss}] 手机连接：{result.RemoteEndPoint} 参数 {info}");
        }

        _streaming = true;
        _lastPacketUtc = DateTime.UtcNow;

        var ack = Protocol.Build(PacketType.HelloAck, 0, NowUs(), packet.SessionId,
            Encoding.UTF8.GetBytes(Environment.MachineName));
        _ = udp.SendAsync(ack, ack.Length, result.RemoteEndPoint);
    }

    private static void bufferReset() { }

    private static async Task HeartbeatLoop(UdpClient udp)
    {
        while (true)
        {
            await Task.Delay(1000);
            var remote = _remote;
            if (remote == null || !_streaming) continue;
            var keepAlive = Protocol.Build(PacketType.KeepAlive, 0, NowUs(), _sessionId);
            try
            {
                await udp.SendAsync(keepAlive, keepAlive.Length, remote);
            }
            catch
            {
                // 忽略瞬时发送失败
            }
        }
    }

    private static long NowUs() => (long)(DateTime.UtcNow - DateTime.UnixEpoch).TotalMicroseconds;

    private static IEnumerable<string> GetLocalIPv4()
    {
        return Dns.GetHostAddresses(Dns.GetHostName())
            .Where(a => a.AddressFamily == AddressFamily.InterNetwork && !IPAddress.IsLoopback(a))
            .Select(a => a.ToString())
            .Distinct();
    }
}
