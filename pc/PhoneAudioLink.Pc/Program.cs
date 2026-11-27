using System;
using System.Collections.Generic;
using System.Linq;
using System.Net;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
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
    private static DateTime _lastAudioRecv = DateTime.MinValue;
    private static long _recvGapOver40;
    private static long _recvMaxGapMs;
    private static readonly byte[] Silence = new byte[FrameBytes * MaxGapPackets];

    private static SmoothPlayer? _player;
    private static WasapiOut? _output;
    private static bool _expectedStop;
    private static long _rebuildCount;
    private static bool _keepAwake;

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);
    private const uint ES_CONTINUOUS = 0x80000000;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002;

    /// <summary>
    /// 串流期间阻止电脑休眠与自动锁屏，避免锁屏/睡眠把网络与音频挂起导致断流；
    /// 停止串流时清除，恢复正常电源策略。这是现代 API，非弃用接口。
    /// </summary>
    private static void SyncKeepAwake(bool streaming)
    {
        if (streaming == _keepAwake) return;
        _keepAwake = streaming;
        if (streaming)
        {
            SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED | ES_DISPLAY_REQUIRED);
            Log.I("Power", "串流中：已阻止电脑休眠与自动锁屏");
        }
        else
        {
            SetThreadExecutionState(ES_CONTINUOUS);
            Log.I("Power", "已停止串流：恢复电脑正常电源策略");
        }
    }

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
        LogDevice();
        Log.I("Start", "支持手机端自动发现：同一局域网内收到发现请求即应答机器名与端口");
        Log.I("Start", "等待手机连接……");

        var buffer = new JitterBuffer(SampleRate, Channels, BitsPerSample, 600);
        _player = new SmoothPlayer(buffer, SampleRate, Channels, 90);
        CreateOutput();

        using var udp = new UdpClient(new IPEndPoint(IPAddress.Any, port));
        _ = Task.Run(() => ReceiveLoop(udp, buffer, port));
        _ = Task.Run(() => HeartbeatLoop(udp));

        var lastReport = DateTime.Now;
        var lastOutputRetry = DateTime.Now;
        while (true)
        {
            await Task.Delay(200);
            var now = DateTime.Now;

            // 输出启动失败（如设备被独占、默认设备缺失）时每秒重试，否则永远无声
            if (_output == null && (now - lastOutputRetry).TotalSeconds >= 1)
            {
                lastOutputRetry = now;
                CreateOutput();
            }

            if (_streaming && (now - _lastPacket).TotalSeconds > 3)
            {
                _streaming = false;
                ResetPipeline(buffer);
                Log.W("State", "断线：3 秒未收到手机数据，已停止输出并清空缓冲");
                _remote = null;
                _sessionId = 0;
            }

            if (_streaming && _output != null && _output.PlaybackState != PlaybackState.Playing)
            {
                Log.W("Out", $"输出流未在播放（状态 {_output.PlaybackState}），重建输出");
                RebuildOutput(buffer);
            }

            SyncKeepAwake(_streaming);

            if ((now - lastReport).TotalSeconds >= 2)
            {
                lastReport = now;
                if (_streaming)
                {
                    var level = _player?.LevelMs ?? buffer.BufferedMs;
                    var calls = 0L;
                    var readBytes = 0L;
                    var realBytes = 0L;
                    var pumpedBytes = 0L;
                    _player?.TakeDiag(out calls, out readBytes, out realBytes, out pumpedBytes);
                    var realPct = readBytes > 0 ? realBytes * 100.0 / readBytes : 100.0;
                    _player?.ReportGapBlock((int)_recvMaxGapMs);
                    Log.I("State",
                        $"缓冲 {buffer.BufferedMs}ms 合计水位 {level:F0}ms 目标 {_player?.TargetMs ?? 0}ms 包 {_audioPackets} 丢 {_lostPackets} " +
                        $"变速 {(_player?.Ratio ?? 1.0):F4} 估计 {(_player?.DriftEstimate ?? 1.0):F4} 欠载块 {_player?.UnderrunBlocks ?? 0} 溢出 {buffer.OverrunDrops} " +
                        $"读 {calls}次/2s 每块 {readBytes / Math.Max(1, calls)}B 实用 {realPct:F1}% 补入 {pumpedBytes / 1024.0:F1}KB " +
                        $"间隔>40ms {_recvGapOver40}次 最大间隔 {_recvMaxGapMs}ms " +
                        $"输出 {_output?.PlaybackState} 重建 {_rebuildCount}");
                    _recvGapOver40 = 0;
                    _recvMaxGapMs = 0;
                }
            }
        }
    }

    private static void LogDevice()
    {
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            var device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            var mix = device.AudioClient.MixFormat;
            Log.I("Out", $"默认输出设备 {device.FriendlyName}，混音格式 {mix.SampleRate}Hz/{mix.Channels}ch/{mix.BitsPerSample}bit");
        }
        catch (Exception ex)
        {
            Log.W("Out", "读取默认输出设备失败：" + ex.Message);
        }
    }

    private static void CreateOutput()
    {
        for (var attempt = 1; attempt <= 3; attempt++)
        {
            try
            {
                var output = new WasapiOut(AudioClientShareMode.Shared, 20);
                output.Init(_player!);
                output.PlaybackStopped += (_, e) =>
                {
                    if (_expectedStop) return;
                    Log.W("Out", e.Exception != null
                        ? "输出流被停止，异常：" + e.Exception.Message
                        : "输出流被停止");
                };
                output.Play();
                _output = output;
                Log.I("Out", $"输出已启动 状态 {output.PlaybackState}");
                return;
            }
            catch (Exception ex)
            {
                Log.W("Out", $"输出启动失败（第 {attempt} 次）：{ex.Message}");
                Thread.Sleep(400);
            }
        }
        Log.W("Out", "输出启动三次均失败，将每秒重试");
    }

    private static void RebuildOutput(JitterBuffer buffer)
    {
        _rebuildCount++;
        _expectedStop = true;
        try
        {
            _output?.Dispose();
        }
        catch
        {
        }
        _output = null;
        _expectedStop = false;
        ResetPipeline(buffer);
        CreateOutput();
    }

    /// <summary>清空抖动缓冲并重置变速播放器的相位与预缓冲状态</summary>
    private static void ResetPipeline(JitterBuffer buffer)
    {
        buffer.Clear();
        _player?.Reset();
    }

    private static async Task ReceiveLoop(UdpClient udp, JitterBuffer buffer, int port)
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
                            buffer.Write(new byte[gap * FrameBytes]);
                            _lostPackets += gap;
                            Log.W("Rx", $"丢包 {gap} 个（{gap * 5}ms），已补静音");
                        }
                        else if (gap > MaxGapPackets)
                        {
                            _lostPackets += gap;
                            Log.W("Rx", $"丢包过多 {gap} 个，已清空缓冲等待恢复");
                            ResetPipeline(buffer);
                        }
                    }
                    else if (_lastSeq >= 0 && packet.Seq <= _lastSeq)
                    {
                        break;
                    }

                    _lastSeq = packet.Seq;
                    _audioPackets++;
                    var recvNow = DateTime.Now;
                    if (_lastAudioRecv != DateTime.MinValue)
                    {
                        var gapMs = (recvNow - _lastAudioRecv).TotalMilliseconds;
                        if (gapMs > 40) _recvGapOver40++;
                        if (gapMs > _recvMaxGapMs) _recvMaxGapMs = (long)gapMs;
                    }
                    _lastAudioRecv = recvNow;
                    _lastPacket = recvNow;
                    buffer.Write(packet.Payload);
                    break;

                case PacketType.KeepAlive:
                    if (packet.SessionId == _sessionId) _lastPacket = DateTime.Now;
                    break;

                case PacketType.Discover:
                    HandleDiscover(udp, result, port);
                    break;

                case PacketType.Bye:
                    if (packet.SessionId == _sessionId)
                    {
                        _streaming = false;
                        ResetPipeline(buffer);
                        Log.I("Rx", "手机已主动断开");
                    }
                    break;
            }
        }
    }

    private static void HandleDiscover(UdpClient udp, UdpReceiveResult result, int port)
    {
        var text = $"{Environment.MachineName},{port},1.0.0";
        var announce = Protocol.Build(PacketType.Announce, 0, NowUs(), 0, Encoding.UTF8.GetBytes(text));
        try
        {
            _ = udp.SendAsync(announce, announce.Length, result.RemoteEndPoint);
            Log.I("Discover", $"收到发现请求 {result.RemoteEndPoint}，已应答 {text}");
        }
        catch (Exception ex)
        {
            Log.W("Discover", "应答发现请求失败：" + ex.Message);
        }
    }

    private static void HandleHello(UdpClient udp, UdpReceiveResult result, Packet packet, JitterBuffer buffer)
    {
        var info = packet.PayloadText;
        var isNew = packet.SessionId != _sessionId || _remote == null || !result.RemoteEndPoint.Equals(_remote);
        if (isNew)
        {
            ResetPipeline(buffer);
            _sessionId = packet.SessionId;
            _remote = result.RemoteEndPoint;
            _lastSeq = -1;
            _lostPackets = 0;
            _audioPackets = 0;
            // 接收间隔统计按会话清零，避免上一会话的旧空档抬高本会话的自适应水位
            _lastAudioRecv = DateTime.MinValue;
            _recvGapOver40 = 0;
            _recvMaxGapMs = 0;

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
