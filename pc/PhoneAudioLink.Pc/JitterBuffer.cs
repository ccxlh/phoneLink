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

    public void Write(byte[] data)
    {
        if (data.Length == 0) return;
        lock (_lock)
        {
            TotalWrittenBytes += data.Length;
            var limit = _ring.Length - data.Length;
            if (_count > limit)
            {
                // 超容量时先丢一半的超出量，避免一次丢掉几十上百毫秒造成明显断裂
                var target = Math.Min(BytesPerMs * TargetMs, limit);
                var excess = _count - target;
                var drop = Math.Max(excess / 2, _bytesPerFrame);
                if (drop > 0)
                {
                    Advance(drop);
                    DroppedBytes += drop;
                    OverrunDrops++;
                }
            }

            var remaining = data.Length;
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

    private void Advance(int bytes)
    {
        var n = Math.Min(bytes, _count);
        if (n <= 0) return;
        _readPos = (_readPos + n) % _ring.Length;
        _count -= n;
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

    private long _readCalls;
    private long _readBytes;
    private long _realOutBytes;
    private long _pumpedBytes;

    public int TargetMs;
    public double MaxDeviation = 0.005;
    public double Kp = 0.0002;
    public double Ki = 0.000015;
    public double MaxRatioStep = 0.00002;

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
        calls = _readCalls;
        readBytes = _readBytes;
        realOutBytes = _realOutBytes;
        pumpedBytes = _pumpedBytes;
        _readCalls = 0;
        _readBytes = 0;
        _realOutBytes = 0;
        _pumpedBytes = 0;
    }

    public WaveFormat WaveFormat { get; }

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
        for (var i = 0; i < _ring.Length; i++) _ring[i] = 0f;
    }

    public int Read(byte[] outBuf, int offset, int count)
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
            _lastWrittenFrames = _buffer.TotalWrittenBytes / 4;
            _lastOutputFrames = _outputFrames;
            _hasLevel = true;
        }
        else if (_outputFrames - _lastOutputFrames >= SlopeWindowFrames)
        {
            var written = _buffer.TotalWrittenBytes / 4;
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
                _lastWrittenFrames = _buffer.TotalWrittenBytes / 4;
                _lastOutputFrames = _outputFrames;
            }
            else
            {
                Array.Clear(outBuf, offset, count);
                return count;
            }
        }

        var err = Math.Clamp((levelMs - TargetMs) / Math.Max(1.0, TargetMs), -1.0, 1.0);
        var targetRatio = Math.Clamp(_slopeEma + err * Kp, 1 - MaxDeviation, 1 + MaxDeviation);
        var step = Math.Clamp(targetRatio - _ratio, -MaxRatioStep, MaxRatioStep);
        _ratio += step;

        var outSamples = frames * _channels;
        Pump((int)(outSamples * _ratio) + 4);

        // 先把上一块残留的相位推进掉
        var used = (int)_pos;
        if (used > 0)
        {
            Consume(used);
            _pos -= used;
        }

        // 只输出输入能支撑的部分，绝不越过可取数据的边界推进相位
        var maxOut = (int)Math.Floor((_availSamples - 1 - _pos) / _ratio);
        if (maxOut < 0) maxOut = 0;
        var realOut = Math.Min(outSamples, maxOut);

        var dst = offset;
        for (var i = 0; i < realOut; i++)
        {
            var idx = (int)_pos;
            var frac = (float)(_pos - idx);
            var a = RingAt(idx);
            var b = RingAt(idx + 1);
            var value = a + (b - a) * frac;
            var s = (short)Math.Clamp(value * 32767f, -32768f, 32767f);
            outBuf[dst++] = (byte)(s & 0xFF);
            outBuf[dst++] = (byte)((s >> 8) & 0xFF);
            _pos += _ratio;
        }

        var consumed = (int)_pos;
        if (consumed > 0)
        {
            Consume(consumed);
            _pos -= consumed;
        }

        if (realOut < outSamples)
        {
            var remainBytes = (outSamples - realOut) * 2;
            Array.Clear(outBuf, dst, remainBytes);
            UnderrunBlocks++;
            Underruns += outSamples - realOut;
        }

        _readCalls++;
        _readBytes += count;
        _realOutBytes += realOut * 2;

        return count;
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
