using System;
using System.Buffers.Binary;
using System.Text;

namespace PhoneAudioLink.Pc;

public enum PacketType : byte
{
    Audio = 0x00,
    Hello = 0x01,
    HelloAck = 0x02,
    KeepAlive = 0x03,
    Bye = 0x04,
    Discover = 0x05,
    Announce = 0x06,
}

public sealed class Packet
{
    public PacketType Type { get; init; }
    public uint Seq { get; init; }
    public long TimestampUs { get; init; }
    public uint SessionId { get; init; }
    public byte[] Payload { get; init; } = Array.Empty<byte>();

    public string PayloadText => Encoding.UTF8.GetString(Payload);
}

public static class Protocol
{
    public const int HeaderSize = 23;
    private static readonly byte[] Magic = { 0x44, 0x41, 0x4C, 0x31 }; // DAL1

    public static bool TryParse(byte[] data, out Packet packet)
    {
        packet = null!;
        if (data.Length < HeaderSize) return false;
        for (int i = 0; i < Magic.Length; i++)
            if (data[i] != Magic[i]) return false;

        var type = (PacketType)data[4];
        var seq = BinaryPrimitives.ReadUInt32LittleEndian(data.AsSpan(5, 4));
        var ts = BinaryPrimitives.ReadInt64LittleEndian(data.AsSpan(9, 8));
        var payloadLen = BinaryPrimitives.ReadUInt16LittleEndian(data.AsSpan(17, 2));
        var session = BinaryPrimitives.ReadUInt32LittleEndian(data.AsSpan(19, 4));

        if (HeaderSize + payloadLen > data.Length) return false;

        packet = new Packet
        {
            Type = type,
            Seq = seq,
            TimestampUs = ts,
            SessionId = session,
            Payload = payloadLen == 0 ? Array.Empty<byte>() : data.AsSpan(HeaderSize, payloadLen).ToArray(),
        };
        return true;
    }

    public static byte[] Build(PacketType type, uint seq, long timestampUs, uint sessionId, byte[]? payload = null)
    {
        payload ??= Array.Empty<byte>();
        var buf = new byte[HeaderSize + payload.Length];
        Magic.CopyTo(buf, 0);
        buf[4] = (byte)type;
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(5, 4), seq);
        BinaryPrimitives.WriteInt64LittleEndian(buf.AsSpan(9, 8), timestampUs);
        BinaryPrimitives.WriteUInt16LittleEndian(buf.AsSpan(17, 2), (ushort)payload.Length);
        BinaryPrimitives.WriteUInt32LittleEndian(buf.AsSpan(19, 4), sessionId);
        payload.CopyTo(buf, HeaderSize);
        return buf;
    }
}
