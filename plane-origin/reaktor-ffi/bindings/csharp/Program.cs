using System;
using System.Buffers.Binary;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Text.Json;

internal static unsafe partial class NativeRffi
{
    private const string LibName = "ReaktorFFI_v2";

    [LibraryImport(LibName, EntryPoint = "rffi_runtime_create")]
    internal static partial ulong RuntimeCreate();

    [LibraryImport(LibName, EntryPoint = "rffi_runtime_close")]
    internal static partial uint RuntimeClose(ulong handle);

    [LibraryImport(LibName, EntryPoint = "rffi_register_builtin_ops")]
    internal static partial uint RegisterBuiltins(ulong handle);

    [LibraryImport(LibName, EntryPoint = "rffi_register_handler")]
    internal static partial uint RegisterHandler(ulong handle, uint opId, delegate* unmanaged[Cdecl]<void*, RffiSlice, RffiOutBuf*, uint> fn, void* ctx);

    [LibraryImport(LibName, EntryPoint = "rffi_call_sync_len")]
    internal static partial int CallSyncLen(ulong handle, uint opId, byte* reqPtr, uint reqLen, byte* respPtr, uint respCap);

    [LibraryImport(LibName, EntryPoint = "rffi_batch_call")]
    internal static partial uint BatchCall(ulong handle, RffiBatchItem* items, uint count, byte* reqSlab, uint reqSlabLen, byte* respSlab, uint respSlabCap);

    [StructLayout(LayoutKind.Sequential)]
    internal struct RffiSlice { public byte* Data; public uint Len; public uint Flags; }

    [StructLayout(LayoutKind.Sequential)]
    internal struct RffiOutBuf { public byte* Data; public uint Cap; public uint Len; }

    [StructLayout(LayoutKind.Sequential)]
    internal struct RffiBatchItem
    {
        public uint OpId, ReqOff, ReqLen, RespOff, RespLen, Status;
    }

    // Reverse P/Invoke: C++23 -> C# with zero delegate thunk via [UnmanagedCallersOnly]!
    [UnmanagedCallersOnly(CallConvs = new[] { typeof(CallConvCdecl) })]
    internal static uint ManagedAddHandler(void* ctx, RffiSlice req, RffiOutBuf* outResp)
    {
        if (req.Len < 16 || outResp->Cap < 8) return 102;
        long a = Unsafe.ReadUnaligned<long>(req.Data);
        long b = Unsafe.ReadUnaligned<long>(req.Data + 8);
        Unsafe.WriteUnaligned(outResp->Data, a + b);
        outResp->Len = 8;
        return 0;
    }
}

internal record struct PayloadDto(long A, long B, long C, long D);
internal record struct SumDto(long Sum);

internal static unsafe class Program
{
    private static void WriteRstrBlock(Span<byte> buf, long a, long b, long c, long d)
    {
        buf.Clear();
        BinaryPrimitives.WriteUInt32LittleEndian(buf[0..], 0x52535452u);
        buf[4] = 4; buf[6] = 64;
        BinaryPrimitives.WriteUInt32LittleEndian(buf[12..], 96u);
        BinaryPrimitives.WriteUInt32LittleEndian(buf[16..], 64u);
        BinaryPrimitives.WriteUInt32LittleEndian(buf[24..], 64u);
        BinaryPrimitives.WriteUInt32LittleEndian(buf[32..], 32u);
        BinaryPrimitives.WriteInt64LittleEndian(buf[64..], a);
        BinaryPrimitives.WriteInt64LittleEndian(buf[72..], b);
        BinaryPrimitives.WriteInt64LittleEndian(buf[80..], c);
        BinaryPrimitives.WriteInt64LittleEndian(buf[88..], d);
    }

    public static void Main(string[] args)
    {
        string libPath = Environment.GetEnvironmentVariable("RFFI_NATIVE_LIB") ?? throw new Exception("RFFI_NATIVE_LIB not set");
        NativeLibrary.SetDllImportResolver(typeof(NativeRffi).Assembly, (name, asm, sp) =>
            name == "ReaktorFFI_v2" ? NativeLibrary.Load(libPath) : IntPtr.Zero);

        ulong rt = NativeRffi.RuntimeCreate();
        NativeRffi.RegisterBuiltins(rt);
        // Register C# [UnmanagedCallersOnly] handler inside C++23 runtime!
        NativeRffi.RegisterHandler(rt, 50u, &NativeRffi.ManagedAddHandler, null);

        byte* req = (byte*)NativeMemory.AlignedAlloc(128, 64);
        byte* resp = (byte*)NativeMemory.AlignedAlloc(128, 64);
        WriteRstrBlock(new Span<byte>(req, 96), 10, 20, 30, 40);

        int n = NativeRffi.CallSyncLen(rt, 2u, req, 96u, resp, 128u);
        long v = BinaryPrimitives.ReadInt64LittleEndian(new ReadOnlySpan<byte>(resp + 64, 8));
        if (n != 72 || v != 100) throw new Exception($"Bad C++ response {n}/{v}");

        // Verify roundtrip C# -> C++23 -> C# [UnmanagedCallersOnly]
        Unsafe.WriteUnaligned(req, 123L);
        Unsafe.WriteUnaligned(req + 8, 456L);
        int rn = NativeRffi.CallSyncLen(rt, 50u, req, 16u, resp, 128u);
        long rv = Unsafe.ReadUnaligned<long>(resp);
        if (rn != 8 || rv != 579L) throw new Exception($"Bad reverse P/Invoke {rn}/{rv}");

        WriteRstrBlock(new Span<byte>(req, 96), 10, 20, 30, 40);
        // Warmup
        for (int i = 0; i < 100_000; i++) NativeRffi.CallSyncLen(rt, 2u, req, 96u, resp, 128u);

        const int iters = 1_000_000;
        var sw = Stopwatch.StartNew();
        long chk1 = 0;
        for (int i = 0; i < iters; i++)
        {
            int w = NativeRffi.CallSyncLen(rt, 2u, req, 96u, resp, 128u);
            chk1 += Unsafe.ReadUnaligned<long>(resp + 64) + w;
        }
        sw.Stop();
        double libImportNs = sw.Elapsed.TotalNanoseconds / iters;

        // Batched 64
        const int B = 64;
        byte* bReq = (byte*)NativeMemory.AlignedAlloc(B * 96, 64);
        byte* bResp = (byte*)NativeMemory.AlignedAlloc(B * 80, 64);
        var items = (NativeRffi.RffiBatchItem*)NativeMemory.AlignedAlloc((nuint)(B * sizeof(NativeRffi.RffiBatchItem)), 64);
        for (int j = 0; j < B; j++)
        {
            WriteRstrBlock(new Span<byte>(bReq + j * 96, 96), 10, 20, 30, 40);
            items[j] = new NativeRffi.RffiBatchItem { OpId = 2u, ReqOff = (uint)(j * 96), ReqLen = 96u };
        }
        const int bIters = 50_000;
        sw.Restart();
        long chk2 = 0;
        for (int i = 0; i < bIters; i++)
        {
            NativeRffi.BatchCall(rt, items, B, bReq, B * 96, bResp, B * 80);
            chk2 += Unsafe.ReadUnaligned<long>(bResp + items[0].RespOff + 64);
        }
        sw.Stop();
        double batchNs = sw.Elapsed.TotalNanoseconds / ((double)bIters * B);

        // Reverse P/Invoke C# -> C++23 -> C# UnmanagedCallersOnly
        Unsafe.WriteUnaligned(req, 123L);
        Unsafe.WriteUnaligned(req + 8, 456L);
        sw.Restart();
        long chk3 = 0;
        for (int i = 0; i < iters; i++)
        {
            NativeRffi.CallSyncLen(rt, 50u, req, 16u, resp, 128u);
            chk3 += Unsafe.ReadUnaligned<long>(resp);
        }
        sw.Stop();
        double reverseNs = sw.Elapsed.TotalNanoseconds / iters;

        // System.Text.Json baseline
        var dto = new PayloadDto(10, 20, 30, 40);
        const int jIters = 100_000;
        sw.Restart();
        long chkJ = 0;
        for (int i = 0; i < jIters; i++)
        {
            string s = JsonSerializer.Serialize(dto);
            var d = JsonSerializer.Deserialize<PayloadDto>(s);
            string o = JsonSerializer.Serialize(new SumDto(d.A + d.B + d.C + d.D));
            chkJ += JsonSerializer.Deserialize<SumDto>(o).Sum;
        }
        sw.Stop();
        double jsonNs = sw.Elapsed.TotalNanoseconds / jIters;

        Console.WriteLine($"CSHARP_TIER1 libimport_ns={libImportNs:F2} batch64_ns={batchNs:F2} reverse_uco_ns={reverseNs:F2} json_ns={jsonNs:F2} speedup={jsonNs / libImportNs:F1}x chk={chk1}:{chk2}:{chk3}:{chkJ}");

        NativeMemory.AlignedFree(items);
        NativeMemory.AlignedFree(bResp);
        NativeMemory.AlignedFree(bReq);
        NativeMemory.AlignedFree(resp);
        NativeMemory.AlignedFree(req);
        NativeRffi.RuntimeClose(rt);
    }
}
