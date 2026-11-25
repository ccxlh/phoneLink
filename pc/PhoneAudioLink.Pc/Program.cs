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
    private const int FrameBytes = 960;
    private const int MaxGapPackets = 20;

    private static uint _sessionId;
    private static IPEndPoint? _remote;
    private static DateTime _lastPacket = DateTime.MinValue;
    private static bool _streaming;
    private static long _lastSeq = -1;
    private static long _lostPackets;
    private static long _audioPackets;
    private static long _phoneWallMs;
    private static long _clockOffsetMs;
    private static readonly byte[] Silence = new byte[FrameBytes * MaxGapPackets];

    private static async Task Main(string[] args)
    {
        var port = DefaultPort;
        for (int i = 0; i < args.Length - 1; i++)
        {
            if (args[i] == "--port" && int.TryParse(args[i + 1], out var p)) port = p;
        }

        Console.OutputEncoding = Encoding.UTF8;
        Log.Init(AppContext.BaseDirectory);
        Log.I("Start", $"PhoneAudioLink PC 接收端 1.0.0 监听 UDP {port}，音频 {SampleRate}Hz/{Channels}ch/{BitsPerSample}bit");
        Log.I("Start", "日志文件：" + Log.FilePath);
        foreach (var ip in GetLocalIPv4())
            Log.I("Start", "本机 IPv4 " + ip);
        Log.I("Start", "等待手机连接……");

        var buffer = new JitterBuffer(SampleRate, Channels, BitsPerSample, 200);
        var provider = new JitterProvider(buffer, SampleRate, Channels);

        using var output = new WasapiOut(AudioClientShareMode.Shared, 20);
        output.Init(provider);
        output.Play();

        using var udp = new UdpClient(new IPEndPoint(IPAddress.Any, port));
        _ = Task.Run(() => ReceiveLoop(udp, buffer));
        _ = Task.Run(() => HeartbeatLoop(udp));

        var lastReport = DateTime.Now;
        while (true)
        {
            await Task.Delay(200);
            var now = DateTime.Now;

            if (_streaming && (now - _lastPacket).TotalSeconds > 3)
            {
                _streaming = false;
                buffer.Clear();
                Log.W("State", "断线：3 秒未收到手机数据，已停止输出并清空缓冲");
                _remote = null;
                _sessionId = 0;
            }

            if ((now - lastReport).TotalSeconds >= 2)
            {
                lastReport = now;
                if (_streaming)
                {
                    var latency = buffer.BufferedMs + 20;
                    Log.I("State",
                        $"缓冲 {buffer.BufferedMs}ms 估算延迟 {latency}ms 包 {_audioPackets} 丢 {_lostPackets} " +
                        $"滑移 {buffer.SlipDrops}/{buffer.SlipInserts} 欠载 {buffer.UnderrunReads} 溢出 {buffer.OverrunDrops}");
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
                Log.W("Rx", "接收异常：" + ex.Message);
                await Task.Delay(500);
                continue;
            }

            if (!Protocol.TryParse(result.Buffer, out var packet)) continue;

            switch (packet.Type)
            {
                case PacketType.Hello:
                    HandleHello(udp, result, packet, buffer);
                    break;

                case PacketType.Audio:
                    if (!_streaming || packet.SessionId != _sessionId) break;
                    if (_remote != null && !result.RemoteEndPoint.Equals(_remote)) break;

                    if (_lastSeq >= 0 && packet.Seq > _lastSeq + 1)
                    {
                        var gap = (int)(packet.Seq - _lastSeq - 1);
                        if (gap > 0 && gap <= MaxGapPackets)
                        {
                            buffer.Write(Silence.AsSpan(0, gap * FrameBytes).ToArray());
                            _lostPackets += gap;
                            Log.W("Rx", $"丢包 {gap} 个（{gap * 5}ms），已补静音");
                        }
                        else if (gap > MaxGapPackets)
                        {
                            _lostPackets += gap;
                            Log.W("Rx", $"丢包过多 {gap} 个，已丢弃旧缓冲等待恢复");
                            buffer.Clear();
                        }
                    }
                    else if (_lastSeq >= 0 && packet.Seq <= _lastSeq)
                    {
                        break; // 乱序或重复，丢弃
                    }

                    _lastSeq = packet.Seq;
                    _audioPackets++;
                    _lastPacket = DateTime.Now;
                    buffer.Write(packet.Payload);
                    break;

                case PacketType.KeepAlive:
                    if (packet.SessionId == _sessionId) _lastPacket = DateTime.Now;
                    break;

                case PacketType.Bye:
                    if (packet.SessionId == _sessionId)
                    {
                        _streaming = false;
                        buffer.Clear();
                        Log.I("Rx", "手机已主动断开");
                    }
                    break;
            }
        }
    }

    private static void HandleHello(UdpClient udp, UdpReceiveResult result, Packet packet, JitterBuffer buffer)
    {
        var info = packet.PayloadText;
        var isNew = packet.SessionId != _sessionId || _remote == null || !result.RemoteEndPoint.Equals(_remote);
        if (isNew)
        {
            buffer.Clear();
            _sessionId = packet.SessionId;
            _remote = result.RemoteEndPoint;
            _lastSeq = -1;
            _lostPackets = 0;
            _audioPackets = 0;

            var parts = info.Split(',');
            _phoneWallMs = parts.Length >= 6 ? (long.TryParse(parts[5], out var t) ? t : 0) : 0;
            _clockOffsetMs = _phoneWallMs > 0
                ? DateTimeOffset.Now.ToUnixTimeMilliseconds() - _phoneWallMs
                : 0;

            Log.I("Connect", $"手机连接 {result.RemoteEndPoint} 参数 {info}");
            if (_phoneWallMs > 0)
            {
                Log.I("Sync", $"手机墙钟 {_phoneWallMs}，PC 墙钟 {DateTimeOffset.Now.ToUnixTimeMilliseconds()}，差值 {_clockOffsetMs}ms（含传输时延）");
            }
        }

        _streaming = true;
        _lastPacket = DateTime.Now;

        var ackText = Environment.MachineName + "," + DateTimeOffset.Now.ToUnixTimeMilliseconds();
        var ack = Protocol.Build(PacketType.HelloAck, 0, NowUs(), packet.SessionId,
            Encoding.UTF8.GetBytes(ackText));
        _ = udp.SendAsync(ack, ack.Length, result.RemoteEndPoint);
    }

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
