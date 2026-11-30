using System;
using NAudio.Wave;

namespace PhoneAudioLink.Pc;

/// <summary>
/// 抖动缓冲：只负责字节的存取与溢出保护，读取端不在缓冲里做丢插。
/// 变速与平滑由 SmoothPlayer 用相位插值完成。
/// </summary>
public sealed class JitterBuffer
{
    private readonly object _lock = new();
    private readonly byte[] _ring;
    private readonly int _bytesPerFrame;
    private int _readPos;
    private int _writePos;
    private int _count;

    public int TargetMs { get; set; } = 100;
    public int MaxMs { get; }
    public int BytesPerMs { get; }
    public long OverrunDrops { get; private set; }
    public long DroppedBytes { get; private set; }
    public long TotalWrittenBytes { get; private set; }

    public JitterBuffer(int sampleRate, int channels, int bitsPerSample, int maxMs)
    {
        BytesPerMs = sampleRate * channels * (bitsPerSample / 8) / 1000;
        _bytesPerFrame = channels * (bitsPerSample / 8);
        MaxMs = maxMs;
        _ring = new byte[BytesPerMs * maxMs];
    }

    public int BufferedMs
    {
        get { lock (_lock) return _count / BytesPerMs; }
    }

    public int BufferedBytes
    {
        get { lock (_lock) return _count; }
    }

    public void Write(byte[] data) => Write(data, data.Length);

    /// <summary>写入 data 的前 length 个字节。长度向下对齐到整帧，防止畸形包破坏声道/字节对齐。</summary>
    public void Write(byte[] data, int length)
    {
        var validLen = Math.Min(length, data.Length);
        validLen -= validLen % _bytesPerFrame;
        if (validLen <= 0) return;
        if (validLen > _ring.Length) return; // 单包超过整个缓冲容量，直接丢弃
        lock (_lock)
        {
            TotalWrittenBytes += validLen;
            var limit = _ring.Length - validLen;
            // 超容量时每次丢一半的超出量，避免一次丢掉几十上百毫秒造成明显断裂；
            // 必须循环到确实腾出空间为止，否则大负载包会把环形缓冲写穿。
            // 丢弃量向上对齐到整帧，否则读指针落到样本奇数字节上会导致全流声道/高低字节错位。
            while (_count > limit)
            {
                var target = Math.Min(BytesPerMs * TargetMs, limit);
                var excess = _count - target;
                var drop = Math.Max(((excess / 2 + _bytesPerFrame - 1) / _bytesPerFrame) * _bytesPerFrame, _bytesPerFrame);
                var dropped = Advance(drop);
                if (dropped <= 0) break;
                DroppedBytes += dropped;
                OverrunDrops++;
            }

            var remaining = validLen;
            var offset = 0;
            while (remaining > 0)
            {
                var space = _ring.Length - _writePos;
                var chunk = Math.Min(space, remaining);
                Buffer.BlockCopy(data, offset, _ring, _writePos, chunk);
                _writePos = (_writePos + chunk) % _ring.Length;
                _count += chunk;
                offset += chunk;
                remaining -= chunk;
            }
        }
    }

    /// <summary>读取至多 maxBytes，按帧对齐，返回实际字节数</summary>
    public int ReadUpTo(int maxBytes, byte[] dst)
    {
        lock (_lock)
        {
            var n = Math.Min(maxBytes, _count);
            n -= n % _bytesPerFrame;
            if (n <= 0) return 0;
            var remaining = n;
            var offset = 0;
            while (remaining > 0)
            {
                var space = _ring.Length - _readPos;
                var chunk = Math.Min(space, remaining);
                Buffer.BlockCopy(_ring, _readPos, dst, offset, chunk);
                _readPos = (_readPos + chunk) % _ring.Length;
                _count -= chunk;
                offset += chunk;
                remaining -= chunk;
            }
            return n;
        }
    }

    private int Advance(int bytes)
    {
        var n = Math.Min(bytes, _count);
        if (n <= 0) return 0;
        _readPos = (_readPos + n) % _ring.Length;
        _count -= n;
        return n;
    }

    public void Clear()
    {
        lock (_lock)
        {
            _readPos = 0;
            _writePos = 0;
            _count = 0;
        }
    }
}

/// <summary>
/// 变速播放器：以输出帧数为名义时间统计输入速率，估计两端时钟差并把输出速率缓慢跟随，
/// 用水位偏差做极缓慢修正；用相位线性插值取样，取代单样本丢插。
/// 关键约束：比例变化限速，避免音高周期性起伏；数据不足时只输出能取到的部分，不越界推进相位。
/// </summary>
public sealed class SmoothPlayer : IWaveProvider
{
    private const int PumpBytes = 3840; // 20 ms

    private readonly JitterBuffer _buffer;
    private readonly int _sampleRate;
    private readonly int _channels;
    private readonly int _bytesPerFrame;
    private readonly float[] _ring;
    private readonly int _ringSamples;
    private readonly byte[] _pump = new byte[PumpBytes];

    private int _readSample;
    private int _writeSample;
    private int _availSamples;
    private double _pos;
    private bool _primed;

    private double _slopeEma = 1.0;
    private bool _slopeInit;
    private long _outputFrames;
    private long _lastWrittenFrames;
    private long _lastOutputFrames;
    private bool _hasLevel;

    private double _ratio = 1.0;

    // Read 在 WASAPI 音频回调线程执行，Reset/ReportGapBlock/TakeDiag 在接收/监控/UI 线程执行，
    // 共享相位与水位状态必须互斥，避免并发清空/推进导致爆音或索引越界。
    private readonly object _stateLock = new();

    // 水位误差到速率的换算：每超出死区 1 ms 给 0.025% 的速率差，5 ms 内不动
    public double RatioGainPerMs = 0.00025;
    public double ErrorDeadbandMs = 5.0;

    private long _readCalls;
    private long _readBytes;
    private long _realOutBytes;
    private long _pumpedBytes;

    public int TargetMs;
    public double MaxDeviation = 0.005;
    public double Kp = 0.0002;
    public double Ki = 0.000008;
    public double MaxRatioStep = 0.00002;

    // 自适应目标水位：按最近包到达空档统计，突发时抬高、平稳后缓慢回落
    public int MinTargetMs = 75;
    public int MaxTargetMs = 240;
    private readonly int[] _gapShort = new int[5];   // 10 秒
    private readonly int[] _gapLong = new int[30];   // 60 秒
    private int _gapShortCount, _gapLongCount, _gapShortIdx, _gapLongIdx;
    public int LastGapMs { get; private set; }

    private const int SlopeWindowFrames = 144000; // 3 秒
    private const double SlopeSmoothing = 0.05;

    public long Underruns { get; private set; }
    public long UnderrunBlocks { get; private set; }
    public double Ratio => _ratio;
    public double DriftEstimate => _slopeEma;
    public int AvailSamplesNow => _availSamples;

    /// <summary>取走自上次调用以来的读统计，用于诊断日志</summary>
    public void TakeDiag(out long calls, out long readBytes, out long realOutBytes, out long pumpedBytes)
    {
        lock (_stateLock)
        {
            calls = _readCalls;
            readBytes = _readBytes;
            realOutBytes = _realOutBytes;
            pumpedBytes = _pumpedBytes;
            _readCalls = 0;
            _readBytes = 0;
            _realOutBytes = 0;
            _pumpedBytes = 0;
        }
    }

    public WaveFormat WaveFormat { get; }

    /// <summary>每 2 秒喂一次该窗口内的最大包到达间隔（ms），用于自适应目标水位</summary>
    public void ReportGapBlock(int maxGapMs)
    {
        // 切歌、暂停这类几百毫秒的长空档不属于网络抖动，不参与水位估算
        if (maxGapMs > 300) return;
        lock (_stateLock)
        {
            LastGapMs = maxGapMs;
            _gapShort[_gapShortIdx] = maxGapMs;
            _gapShortIdx = (_gapShortIdx + 1) % _gapShort.Length;
            if (_gapShortCount < _gapShort.Length) _gapShortCount++;
            _gapLong[_gapLongIdx] = maxGapMs;
            _gapLongIdx = (_gapLongIdx + 1) % _gapLong.Length;
            if (_gapLongCount < _gapLong.Length) _gapLongCount++;

            var need = ClampTarget(Peak(_gapShort, _gapShortCount));
            if (need > TargetMs)
            {
                // 突发事件：立即抬高，宁可多等一点也不要断音
                TargetMs = need;
            }
            else if (_gapShortCount >= _gapShort.Length)
            {
                // 平稳后缓慢回落，每 2 秒最多 5 ms；一分钟内取第三大的空档做下限，偶发一次极值不至于把延迟长期顶高
                var floor = ClampTarget(PeakN(_gapLong, _gapLongCount, 3));
                TargetMs = Math.Min(TargetMs, Math.Max(floor, TargetMs - 5));
            }
        }
    }

    /// <summary>由空档峰值推算需要的缓冲水位：留 20% 余量加 30 ms 底座</summary>
    private int ClampTarget(int peakGapMs) => (int)Math.Clamp(peakGapMs * 1.2 + 30, MinTargetMs, MaxTargetMs);

    private static int Peak(int[] samples, int count)
    {
        var peak = 0;
        for (var i = 0; i < count; i++)
            if (samples[i] > peak) peak = samples[i];
        return peak;
    }

    /// <summary>取第 n 大的样本，用于忽略偶发极值</summary>
    private static int PeakN(int[] samples, int count, int n)
    {
        var top = new int[n];
        for (var i = 0; i < count; i++)
        {
            var v = samples[i];
            for (var k = 0; k < n; k++)
            {
                if (v > top[k])
                {
                    for (var j = n - 1; j > k; j--) top[j] = top[j - 1];
                    top[k] = v;
                    break;
                }
            }
        }
        return top[n - 1];
    }

    public SmoothPlayer(JitterBuffer buffer, int sampleRate, int channels, int targetMs)
    {
        _buffer = buffer;
        _sampleRate = sampleRate;
        _channels = channels;
        _bytesPerFrame = channels * 2;
        TargetMs = targetMs;
        WaveFormat = new WaveFormat(sampleRate, 16, channels);
        _ringSamples = sampleRate * channels; // 1 秒
        _ring = new float[_ringSamples];
    }

    /// <summary>输入侧合计水位，毫秒：抖动缓冲里的加上已搬进本地环的</summary>
    public double LevelMs => LevelFrames * 1000.0 / _sampleRate;

    private double LevelFrames => _buffer.BufferedBytes / 4.0 + _availSamples / 2.0;

    public void Reset()
    {
        lock (_stateLock)
        {
            _buffer.Clear();
            _readSample = 0;
            _writeSample = 0;
            _availSamples = 0;
            _pos = 0;
            _primed = false;
            _slopeEma = 1.0;
            _slopeInit = false;
            _outputFrames = 0;
            _lastWrittenFrames = 0;
            _lastOutputFrames = 0;
            _hasLevel = false;
            _ratio = 1.0;
            _gapShortCount = 0;
            _gapLongCount = 0;
            _gapShortIdx = 0;
            _gapLongIdx = 0;
            LastGapMs = 0;
            TargetMs = MinTargetMs + 15;
            for (var i = 0; i < _ring.Length; i++) _ring[i] = 0f;
        }
    }

    public int Read(byte[] outBuf, int offset, int count)
    {
        lock (_stateLock)
        {
            var frames = count / _bytesPerFrame;
            if (frames <= 0)
            {
                Array.Clear(outBuf, offset, count);
                return count;
            }

            var levelFrames = LevelFrames;
            var levelMs = levelFrames * 1000.0 / _sampleRate;

            // 以输出帧数为名义时间，统计单位时间实际写入多少帧，即输入速率
            _outputFrames += frames;
            if (!_hasLevel)
            {
                _lastWrittenFrames = _buffer.TotalWrittenBytes / _bytesPerFrame;
                _lastOutputFrames = _outputFrames;
                _hasLevel = true;
            }
            else if (_outputFrames - _lastOutputFrames >= SlopeWindowFrames)
            {
                var written = _buffer.TotalWrittenBytes / _bytesPerFrame;
                var deltaWritten = written - _lastWrittenFrames;
                var deltaOutput = _outputFrames - _lastOutputFrames;
                if (deltaOutput > 0)
                {
                    var slope = Math.Clamp((double)deltaWritten / deltaOutput, 0.99, 1.01);
                    if (!_slopeInit)
                    {
                        _slopeEma = slope;
                        _slopeInit = true;
                    }
                    else
                    {
                        _slopeEma += (slope - _slopeEma) * SlopeSmoothing;
                    }
                }
                _lastWrittenFrames = written;
                _lastOutputFrames = _outputFrames;
            }

            if (!_primed)
            {
                if (levelMs >= TargetMs)
                {
                    _primed = true;
                    _lastWrittenFrames = _buffer.TotalWrittenBytes / _bytesPerFrame;
                    _lastOutputFrames = _outputFrames;
                }
                else
                {
                    Array.Clear(outBuf, offset, count);
                    return count;
                }
            }

            // 误差以毫秒计，留死区避免在目标附近来回摆动；实际追赶速度仍由 MaxRatioStep 限幅
            var errMs = levelMs - TargetMs;
            var adj = 0.0;
            if (errMs > ErrorDeadbandMs) adj = Math.Min((errMs - ErrorDeadbandMs) * RatioGainPerMs, MaxDeviation);
            else if (errMs < -ErrorDeadbandMs) adj = Math.Max((errMs + ErrorDeadbandMs) * RatioGainPerMs, -MaxDeviation);
            var targetRatio = Math.Clamp(_slopeEma + adj, 1 - MaxDeviation, 1 + MaxDeviation);
            var step = Math.Clamp(targetRatio - _ratio, -MaxRatioStep, MaxRatioStep);
            _ratio += step;

            // 溢出裁剪水位与自适应水位保持一致
            _buffer.TargetMs = TargetMs;

            // 按帧备料：输出 frames 帧约需 frames*ratio 帧输入，再留 4 帧余量
            Pump((int)(frames * _ratio) * _channels + 4 * _channels);

            // 先把上一块残留的相位推进掉（按整帧消费，保证左右声道始终对齐）
            var usedFrames = (int)_pos;
            if (usedFrames > 0)
            {
                Consume(usedFrames * _channels);
                _pos -= usedFrames;
            }

            // 只输出输入能支撑的部分，绝不越过可取数据的边界推进相位。
            // _pos 语义为帧索引：每帧对各声道分别插值，杜绝左右声道串音与反相。
            var availFrames = _availSamples / _channels;
            var maxOutFrames = (int)Math.Floor((availFrames - 1 - _pos) / _ratio);
            if (maxOutFrames < 0) maxOutFrames = 0;
            var realOutFrames = Math.Min(frames, maxOutFrames);

            var dst = offset;
            for (var f = 0; f < realOutFrames; f++)
            {
                var frameIdx = (int)_pos;
                var frac = (float)(_pos - frameIdx);
                var baseSample = frameIdx * _channels;
                for (var ch = 0; ch < _channels; ch++)
                {
                    var a = RingAt(baseSample + ch);
                    var b = RingAt(baseSample + _channels + ch);
                    var value = a + (b - a) * frac;
                    var s = (short)Math.Clamp(MathF.Round(value * 32767f), -32768f, 32767f);
                    outBuf[dst++] = (byte)(s & 0xFF);
                    outBuf[dst++] = (byte)((s >> 8) & 0xFF);
                }
                _pos += _ratio;
            }

            var consumedFrames = (int)_pos;
            if (consumedFrames > 0)
            {
                Consume(consumedFrames * _channels);
                _pos -= consumedFrames;
            }

            if (realOutFrames < frames)
            {
                var remainBytes = (frames - realOutFrames) * _bytesPerFrame;
                Array.Clear(outBuf, dst, remainBytes);
                UnderrunBlocks++;
                Underruns += (frames - realOutFrames) * _channels;
            }

            _readCalls++;
            _readBytes += count;
            _realOutBytes += realOutFrames * _bytesPerFrame;

            return count;
        }
    }

    private void Pump(int neededSamples)
    {
        while (_availSamples < neededSamples)
        {
            var freeSamples = _ringSamples - _availSamples;
            if (freeSamples <= 0) return;
            var maxBytes = Math.Min(PumpBytes, freeSamples * 2);
            var n = _buffer.ReadUpTo(maxBytes, _pump);
            if (n <= 0) return;
            _pumpedBytes += n;
            for (var i = 0; i < n / 2; i++)
            {
                var s = (short)(_pump[i * 2] | (_pump[i * 2 + 1] << 8));
                _ring[_writeSample] = s / 32768f;
                _writeSample = (_writeSample + 1) % _ringSamples;
            }
            _availSamples += n / 2;
        }
    }

    private float RingAt(int index) => _ring[(_readSample + index) % _ringSamples];

    private void Consume(int samples)
    {
        var n = Math.Min(samples, _availSamples);
        if (n <= 0) return;
        _readSample = (_readSample + n) % _ringSamples;
        _availSamples -= n;
    }
}
