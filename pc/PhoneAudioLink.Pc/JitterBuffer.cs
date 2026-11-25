using System;
using NAudio.Wave;

namespace PhoneAudioLink.Pc;

/// <summary>
/// 抖动缓冲：写入按包到达顺序，读取时不足目标水位就补静音，超上限丢最旧数据。
/// 线程安全，UDP 线程写、音频线程读。
/// </summary>
public sealed class JitterBuffer
{
    private readonly object _lock = new();
    private readonly byte[] _ring;
    private readonly int _bytesPerMs;
    private int _readPos;
    private int _writePos;
    private int _count;

    public int TargetMs { get; set; } = 60;
    public int UnderrunMs { get; set; } = 30;
    public int MaxMs { get; }

    public long TotalWrittenBytes { get; private set; }
    public long UnderrunReads { get; private set; }
    public long DroppedBytes { get; private set; }
    public long OverrunDrops { get; private set; }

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

    public void Write(byte[] data)
    {
        if (data.Length == 0) return;
        lock (_lock)
        {
            TotalWrittenBytes += data.Length;
            var excess = _count + data.Length - _ring.Length;
            if (excess > 0)
            {
                // 超过上限，丢弃最旧数据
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

    /// <summary>读取 count 字节，不足最小水位时整块补静音。</summary>
    public int Read(byte[] buffer, int offset, int count)
    {
        lock (_lock)
        {
            var minBytes = _bytesPerMs * UnderrunMs;
            if (_count < minBytes)
            {
                var take = Math.Min(_count, count);
                if (take > 0) CopyOut(buffer, offset, take);
                if (take < count)
                {
                    Array.Clear(buffer, offset + take, count - take);
                    UnderrunReads++;
                }
                return count;
            }

            CopyOut(buffer, offset, Math.Min(count, _count));
            return count;
        }
    }

    private void CopyOut(byte[] buffer, int offset, int count)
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
