using System;
using System.Buffers.Binary;

namespace RffiSdk
{
public sealed class RemoteFailure : Exception
{
    public uint Status { get; }
    public RemoteFailure(uint status) : base($"RFFI status {status}") { Status = status; }
}

public sealed class Binding
{
// BEGIN RFD1
    public const ulong ServiceHash = 0xf28e90691cccd775UL;
    public const ulong ContractHash = 0xbc83468f523923aaUL;
    public const uint Op_echo = 0x05abc90fU;
    public const uint Op_timed = 0x2c49abb9U;
    public const uint Op_Ze7Za9Zba = 0x76c57594U;
    public const uint Op_watch = 0x7bd149adU;
    private static bool Supported(uint op) => op == Op_echo || op == Op_Ze7Za9Zba;
// END RFD1
    private readonly int limit;

    public Binding(ulong service, ulong contract, int maxBytes)
    {
        Check(service == ServiceHash && contract == ContractHash && maxBytes >= 64 && maxBytes <= 16777216);
        limit = maxBytes;
    }

    private static void Check(bool ok)
    {
        if (!ok) throw new ArgumentException("Invalid RFFI contract or envelope");
    }

    private static void RequireOperation(uint op)
    {
        if (!Supported(op)) throw new NotSupportedException("Unsupported RFFI operation or required capability");
    }

    private byte[] Encode(byte kind, uint call, uint word, ReadOnlySpan<byte> payload)
    {
        Check(call != 0 && payload.Length <= limit - 16);
        var frame = new byte[16 + payload.Length];
        BinaryPrimitives.WriteUInt32LittleEndian(frame, 0x4652u | ((uint)kind << 16));
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(4), call);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(8), word);
        BinaryPrimitives.WriteUInt32LittleEndian(frame.AsSpan(12), (uint)payload.Length);
        payload.CopyTo(frame.AsSpan(16));
        return frame;
    }

    private uint Decode(byte kind, uint call, ReadOnlySpan<byte> frame)
    {
        Check(call != 0 && frame.Length >= 16 && frame.Length <= limit);
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame) == (0x4652u | ((uint)kind << 16)));
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.Slice(4)) == call);
        Check(BinaryPrimitives.ReadUInt32LittleEndian(frame.Slice(12)) == (uint)(frame.Length - 16));
        return BinaryPrimitives.ReadUInt32LittleEndian(frame.Slice(8));
    }

    public byte[] Request(uint op, uint call, ReadOnlySpan<byte> payload)
    {
        RequireOperation(op);
        return Encode(0x11, call, op, payload);
    }

    public byte[] ReadRequest(uint op, uint call, ReadOnlySpan<byte> frame)
    {
        RequireOperation(op);
        Check(Decode(0x11, call, frame) == op);
        return frame.Slice(16).ToArray();
    }

    public byte[] Answer(uint call, ReadOnlySpan<byte> payload) => Encode(0x12, call, 0, payload);

    public byte[] ReadAnswer(uint call, ReadOnlySpan<byte> frame)
    {
        uint status = Decode(0x12, call, frame);
        if (status != 0) throw new RemoteFailure(status);
        return frame.Slice(16).ToArray();
    }
}
}
