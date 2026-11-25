using System;
using NAudio.Wave;

namespace PhoneAudioLink.Pc;

/// <summary>
/// 抖动缓冲：
/// 1) 攒够目标水位才开播，开播前输出静音，避免刚连接时断续；
/// 2) 播放中不足最小水位就补静音，防止欠载爆音；
/// 3) 水位偏离目标时做单样本滑移，吸收两端时钟漂移，单样本跳变听不出来；
/// 4) 超过上限丢最旧数据。
/// </summary>
public sealed class JitterBuffer
{
    private readonly object _lock = new();
    private readonly byte[] _ring;
    private readonly int _bytesPerMs;
    private int _readPos;
    private int _writePos;
    private int _count;
    private bool _primed;

    public int TargetMs { get; set; } = 60;
    public int UnderrunMs { get; set; } = 30;
    public int MaxMs { get; }
    public int DriftHighMs { get; set; } = 75;
    public int DriftLowMs { get; set; } = 45;

    public long UnderrunReads { get; private set; }
    public long OverrunDrops { get; private set; }
    public long DroppedBytes { get; private set; }
    public long SlipDrops { get; private set; }
    public long SlipInserts { get; private set; }

    public JitterBuffer(int sampleRate, int channels, int bitsPerSample, int maxMs)
    {
        _bytesPerMs = sampleRate * channels * (bitsPerSample / 8) / 1000;
        MaxMs = maxMs;
        _ring = new byte[_bytesPerMs * maxMs];
    }

    public int BytesPerMs => _bytesPerMs;

    public int BufferedMs
    {
        get { lock (_lock) return _count / _bytesPerMs; }
    }

    public bool Primed
    {
        get { lock (_lock) return _primed; }
    }

    public void Write(byte[] data)
    {
        if (data.Length == 0) return;
        lock (_lock)
        {
            var excess = _count + data.Length - _ring.Length;
            if (excess > 0)
            {
                var drop = Math.Min(excess, _count);
                _readPos = (_readPos + drop) % _ring.Length;
                _count -= drop;
                DroppedBytes += drop;
                OverrunDrops++;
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

    public int Read(byte[] buffer, int offset, int count)
    {
        lock (_lock)
        {
            if (!_primed)
            {
                if (_count >= _bytesPerMs * TargetMs)
                {
                    _primed = true;
                }
                else
                {
                    Array.Clear(buffer, offset, count);
                    return count;
                }
            }

            if (_count <= 0)
            {
                Array.Clear(buffer, offset, count);
                UnderrunReads++;
                return count;
            }

            var minBytes = _bytesPerMs * UnderrunMs;
            if (_count < minBytes)
            {
                var take = Math.Min(_count, count);
                if (take > 0) CopyOut(buffer, offset, take, 0);
                if (take < count)
                {
                    Array.Clear(buffer, offset + take, count - take);
                    UnderrunReads++;
                }
                return count;
            }

            var bufferedMs = _count / _bytesPerMs;

            if (bufferedMs > DriftHighMs && _count >= count + 4)
            {
                // 水位偏高，丢一个样本（4 字节），约 0.05% 速率修正
                CopyOut(buffer, offset, count, 4);
                SlipDrops++;
                return count;
            }

            if (bufferedMs < DriftLowMs && _count >= 4 && count >= 8)
            {
                // 水位偏低，重复一个样本
                CopyOut(buffer, offset, count - 4, 0);
                Buffer.BlockCopy(buffer, offset + count - 8, buffer, offset + count - 4, 4);
                SlipInserts++;
                return count;
            }

            CopyOut(buffer, offset, Math.Min(count, _count), 0);
            return count;
        }
    }

    private void CopyOut(byte[] buffer, int offset, int count, int extraDrop)
    {
        var remaining = count;
        var dst = offset;
        while (remaining > 0)
        {
            var space = _ring.Length - _readPos;
            var chunk = Math.Min(space, remaining);
            Buffer.BlockCopy(_ring, _readPos, buffer, dst, chunk);
            _readPos = (_readPos + chunk) % _ring.Length;
            _count -= chunk;
            dst += chunk;
            remaining -= chunk;
        }

        if (extraDrop > 0 && _count >= extraDrop)
        {
            _readPos = (_readPos + extraDrop) % _ring.Length;
            _count -= extraDrop;
        }
    }

    public void Clear()
    {
        lock (_lock)
        {
            _readPos = 0;
            _writePos = 0;
            _count = 0;
            _primed = false;
        }
    }
}

public sealed class JitterProvider : IWaveProvider
{
    private readonly JitterBuffer _buffer;
    public WaveFormat WaveFormat { get; }

    public JitterProvider(JitterBuffer buffer, int sampleRate, int channels)
    {
        _buffer = buffer;
        WaveFormat = new WaveFormat(sampleRate, 16, channels);
    }

    public int Read(byte[] buffer, int offset, int count) => _buffer.Read(buffer, offset, count);
}
