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

/// <summary>
/// 接收与播放引擎。从 Program 抽出，供控制台诊断模式与图形界面共用。
/// 逻辑与原先保持一致：UDP 接收、抖动缓冲、变速平滑播放、输出重建、防休眠、自动发现应答。
/// </summary>
public sealed class AudioEngine
{
    public const int DefaultPort = 47820;
    private const int SampleRate = 48000;
    private const int Channels = 2;
    private const int BitsPerSample = 16;
    private const int FrameBytes = 960;
    private const int MaxGapPackets = 20;

    private uint _sessionId;
    private IPEndPoint? _remote;
    private DateTime _lastPacket = DateTime.MinValue;
    private volatile bool _streaming;
    private long _lastSeq = -1;
    private long _lostPackets;
    private long _audioPackets;
    private long _phoneWallMs;
    private long _clockOffsetMs;
    private DateTime _lastAudioRecv = DateTime.MinValue;
    private long _recvGapOver40;
    private long _recvMaxGapMs;
    private static readonly byte[] Silence = new byte[FrameBytes * MaxGapPackets];

    private SmoothPlayer? _player;
    private WasapiOut? _output;
    private bool _expectedStop;
    private long _rebuildCount;
    private bool _keepAwake;

    private UdpClient? _udp;
    private JitterBuffer? _buffer;
    private volatile bool _running;
    private string _deviceName = "";

    public int Port { get; private set; } = DefaultPort;
    public bool IsStreaming => _streaming;
    public string DeviceName => _deviceName;

    [DllImport("kernel32.dll")]
    private static extern uint SetThreadExecutionState(uint esFlags);
    private const uint ES_CONTINUOUS = 0x80000000;
    private const uint ES_SYSTEM_REQUIRED = 0x00000001;
    private const uint ES_DISPLAY_REQUIRED = 0x00000002;

    /// <summary>UI 用的状态快照。</summary>
    public readonly record struct Status(
        bool Streaming, string Remote, int LevelMs, int TargetMs,
        long AudioPackets, long LostPackets, long UnderrunBlocks, long OverrunDrops,
        string PlaybackState, long RebuildCount, string Device);

    public Status GetStatus()
    {
        var level = (int)(_player?.LevelMs ?? (_buffer?.BufferedMs ?? 0));
        var target = _player?.TargetMs ?? 0;
        return new Status(
            _streaming,
            _remote?.ToString() ?? "",
            level, target,
            Interlocked.Read(ref _audioPackets),
            Interlocked.Read(ref _lostPackets),
            _player?.UnderrunBlocks ?? 0,
            _buffer?.OverrunDrops ?? 0,
            _output?.PlaybackState.ToString() ?? "无输出",
            Interlocked.Read(ref _rebuildCount),
            _deviceName);
    }

    public void Start(int port)
    {
        if (_running) return;
        Port = port;
        _running = true;
        Log.I("Start", $"PhoneAudioLink PC 接收端 1.0.0 监听 UDP {port}，音频 {SampleRate}Hz/{Channels}ch/{BitsPerSample}bit");
        Log.I("Start", "日志文件：" + Log.FilePath);
        foreach (var ip in GetLocalIPv4())
            Log.I("Start", "本机 IPv4 " + ip);
        LogDevice();
        Log.I("Start", "支持手机端自动发现：同一局域网内收到发现请求即应答机器名与端口");
        Log.I("Start", "等待手机连接……");

        _buffer = new JitterBuffer(SampleRate, Channels, BitsPerSample, 600);
        _player = new SmoothPlayer(_buffer, SampleRate, Channels, 90);
        CreateOutput();

        _udp = new UdpClient(new IPEndPoint(IPAddress.Any, port));
        var udp = _udp;
        var buffer = _buffer;
        _ = Task.Run(() => ReceiveLoop(udp, buffer, port));
        _ = Task.Run(() => HeartbeatLoop(udp));
        _ = Task.Run(() => MonitorLoop(buffer));
    }

    public void Stop()
    {
        if (!_running) return;
        _running = false;
        _streaming = false;
        SyncKeepAwake(false);
        try { _udp?.Dispose(); } catch { }
        _udp = null;
        _expectedStop = true;
        try { _output?.Dispose(); } catch { }
        _output = null;
        _player = null;
        _buffer = null;
        _remote = null;
        _sessionId = 0;
    }

    public void Restart(int port)
    {
        Stop();
        Start(port);
    }

    /// <summary>手动断开当前连接（等价于收到结束包）。</summary>
    public void Disconnect()
    {
        if (!_streaming) return;
        var remote = _remote;
        var sid = _sessionId;
        _streaming = false;
        if (_buffer != null) ResetPipeline(_buffer);
        // 主动通知手机结束，让手机立即停止采集并恢复媒体音量（不必等 3 秒超时）
        if (remote != null && _udp != null)
        {
            try
            {
                var bye = Protocol.Build(PacketType.Bye, 0, NowUs(), sid);
                _ = _udp.SendAsync(bye, bye.Length, remote);
            }
            catch
            {
            }
        }
        Log.I("Rx", "已在 PC 端手动断开，并通知手机恢复音量");
        _remote = null;
        _sessionId = 0;
    }

    private void SyncKeepAwake(bool streaming)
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

    private void LogDevice()
    {
        try
        {
            using var enumerator = new MMDeviceEnumerator();
            var device = enumerator.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
            var mix = device.AudioClient.MixFormat;
            _deviceName = device.FriendlyName;
            Log.I("Out", $"默认输出设备 {device.FriendlyName}，混音格式 {mix.SampleRate}Hz/{mix.Channels}ch/{mix.BitsPerSample}bit");
        }
        catch (Exception ex)
        {
            _deviceName = "";
            Log.W("Out", "读取默认输出设备失败：" + ex.Message);
        }
    }

    private void CreateOutput()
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

    private void RebuildOutput(JitterBuffer buffer)
    {
        Interlocked.Increment(ref _rebuildCount);
        _expectedStop = true;
        try { _output?.Dispose(); } catch { }
        _output = null;
        _expectedStop = false;
        ResetPipeline(buffer);
        CreateOutput();
    }

    private void ResetPipeline(JitterBuffer buffer)
    {
        buffer.Clear();
        _player?.Reset();
    }

    private async Task MonitorLoop(JitterBuffer buffer)
    {
        var lastReport = DateTime.Now;
        var lastOutputRetry = DateTime.Now;
        while (_running)
        {
            await Task.Delay(200);
            var now = DateTime.Now;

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

    private async Task ReceiveLoop(UdpClient udp, JitterBuffer buffer, int port)
    {
        while (_running)
        {
            UdpReceiveResult result;
            try
            {
                result = await udp.ReceiveAsync();
            }
            catch (Exception ex)
            {
                if (!_running) break;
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

    private void HandleDiscover(UdpClient udp, UdpReceiveResult result, int port)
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

    private void HandleHello(UdpClient udp, UdpReceiveResult result, Packet packet, JitterBuffer buffer)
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

    private async Task HeartbeatLoop(UdpClient udp)
    {
        while (_running)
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