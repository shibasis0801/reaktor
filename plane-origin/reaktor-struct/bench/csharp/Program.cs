using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Runtime.CompilerServices;
using System.Runtime.InteropServices;
using System.Text;
using System.Text.Json;
using System.Text.Json.Serialization;
using Google.FlatBuffers;
using Google.Protobuf;
using FbPerson = bench.fb.Person;
using FbPersonList = bench.fb.PersonList;
using PbPerson = Bench.Pb.Person;
using PbPersonList = Bench.Pb.PersonList;

public sealed class PersonClass
{
    [JsonPropertyName("id")] public long Id { get; set; }
    [JsonPropertyName("score")] public double Score { get; set; }
    [JsonPropertyName("balance")] public double Balance { get; set; }
    [JsonPropertyName("age")] public int Age { get; set; }
    [JsonPropertyName("level")] public int Level { get; set; }
    [JsonPropertyName("active")] public bool Active { get; set; }
    [JsonPropertyName("name")] public string Name { get; set; }
    [JsonPropertyName("email")] public string Email { get; set; }
}

public struct PersonStruct
{
    public long Id;
    public double Score;
    public double Balance;
    public int Age;
    public int Level;
    public bool Active;
    public string Name;
    public string Email;
}

public struct XorShift32
{
    private uint _s;
    public XorShift32(uint seed) => _s = seed;
    public uint Next()
    {
        uint x = _s;
        x ^= x << 13;
        x ^= x >> 17;
        x ^= x << 5;
        _s = x;
        return x;
    }
}

public static unsafe class Program
{
    private static readonly string[] FirstNames =
    {
        "Asha", "Ravi", "Meera", "Kabir", "Ananya", "Vikram", "Ishaan", "Priya",
        "Arjun", "Devika", "Rohan", "Sanjana", "Nikhil", "Tara", "Yusuf", "Zoya"
    };

    private const int RsArrayHdr = 64;
    private const int RsRowsOff = 72;
    private const int RsRowStride = 72;
    private const int OId = 0;
    private const int OScore = 8;
    private const int OBalance = 16;
    private const int OAge = 24;
    private const int OLevel = 28;
    private const int OActive = 32;
    private const int OName = 40;
    private const int OEmail = 56;

    private static long _sink;

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private static ulong IdMix(long id)
    {
        ulong u = (ulong)id;
        return ((u & 0xFFFFFFFFUL) ^ (u >> 32)) & 0xFFFFUL;
    }

    [MethodImpl(MethodImplOptions.AggressiveInlining)]
    private static long ScoreCheck(double s) => (long)Math.Round(s * 1000.0, MidpointRounding.AwayFromZero);

    private static PersonClass[] MakePeople(int n)
    {
        var rng = new XorShift32(42u);
        var arr = new PersonClass[n];
        for (int i = 0; i < n; i++)
        {
            uint r1 = rng.Next();
            uint r2 = rng.Next();
            uint r3 = rng.Next();
            uint r4 = rng.Next();
            string first = FirstNames[r4 & 15u];
            string name = ((r4 >> 4) & 3u) != 0u
                ? $"{first} {(char)('A' + ((r4 >> 6) % 26u))}"
                : first;
            string lower = char.ToLowerInvariant(first[0]) + first.Substring(1);
            arr[i] = new PersonClass
            {
                Id = 1000000000000L + (long)i * 7919L,
                Score = (r1 % 100000u) / 1000.0,
                Balance = (r2 % 10000000u) / 100.0,
                Age = 18 + (int)(r3 % 63u),
                Level = (int)((r3 >> 8) % 10u),
                Active = ((r3 >> 16) % 10u) < 7u,
                Name = name,
                Email = $"{lower}{(r4 >> 12) % 100000u}@example.com"
            };
        }
        return arr;
    }

    private static int[] MakePerm(int n)
    {
        var perm = new int[n];
        for (int i = 0; i < n; i++) perm[i] = i;
        var rng = new XorShift32(7u);
        for (int i = n; i > 1; i--)
        {
            int j = (int)(rng.Next() % (uint)i);
            (perm[i - 1], perm[j]) = (perm[j], perm[i - 1]);
        }
        return perm;
    }

    private static long RsBuild(byte[] buf, PersonClass[] src)
    {
        int n = src.Length;
        fixed (byte* b = buf)
        {
            Unsafe.InitBlockUnaligned(b, 0, RsRowsOff);
            b[0] = (byte)'R'; b[1] = (byte)'K'; b[2] = (byte)'S'; b[3] = (byte)'T';
            b[4] = (byte)'R'; b[5] = (byte)'U'; b[6] = (byte)'C'; b[7] = (byte)'T';
            Unsafe.WriteUnaligned(b + 24, 5u);
            Unsafe.WriteUnaligned(b + 28, 1u);
            Unsafe.WriteUnaligned(b + 32, (uint)(RsRowsOff >> 3));
            Unsafe.WriteUnaligned(b + 40, 1u);
            Unsafe.WriteUnaligned(b + RsArrayHdr, (uint)n);
            Unsafe.WriteUnaligned(b + RsArrayHdr + 4, (uint)n);

            int cur = (RsRowsOff + n * RsRowStride + 7) & ~7;
            byte* row = b + RsRowsOff;
            for (int i = 0; i < n; i++, row += RsRowStride)
            {
                var p = src[i];
                Unsafe.WriteUnaligned(row + OId, p.Id);
                Unsafe.WriteUnaligned(row + OScore, p.Score);
                Unsafe.WriteUnaligned(row + OBalance, p.Balance);
                Unsafe.WriteUnaligned(row + OAge, p.Age);
                Unsafe.WriteUnaligned(row + OLevel, p.Level);
                Unsafe.WriteUnaligned(row + OActive, p.Active ? 1UL : 0UL);

                // name
                string nm = p.Name;
                int nl = nm.Length;
                if (nl <= 12)
                {
                    Unsafe.WriteUnaligned(row + OName, 0UL);
                    Unsafe.WriteUnaligned(row + OName + 8, 0UL);
                    Unsafe.WriteUnaligned(row + OName, (uint)nl);
                    for (int k = 0; k < nl; k++) row[OName + 4 + k] = (byte)nm[k];
                }
                else
                {
                    int al = (nl + 7) & ~7;
                    Unsafe.WriteUnaligned(row + OName, (uint)nl);
                    for (int k = 0; k < 8; k++) row[OName + 4 + k] = (byte)nm[k];
                    Unsafe.WriteUnaligned(row + OName + 12, (uint)(cur >> 3));
                    for (int k = 0; k < nl; k++) b[cur + k] = (byte)nm[k];
                    for (int k = nl; k < al; k++) b[cur + k] = 0;
                    cur += al;
                }

                // email
                string em = p.Email;
                int el = em.Length;
                if (el <= 12)
                {
                    Unsafe.WriteUnaligned(row + OEmail, 0UL);
                    Unsafe.WriteUnaligned(row + OEmail + 8, 0UL);
                    Unsafe.WriteUnaligned(row + OEmail, (uint)el);
                    for (int k = 0; k < el; k++) row[OEmail + 4 + k] = (byte)em[k];
                }
                else
                {
                    int al = (el + 7) & ~7;
                    Unsafe.WriteUnaligned(row + OEmail, (uint)el);
                    for (int k = 0; k < 8; k++) row[OEmail + 4 + k] = (byte)em[k];
                    Unsafe.WriteUnaligned(row + OEmail + 12, (uint)(cur >> 3));
                    for (int k = 0; k < el; k++) b[cur + k] = (byte)em[k];
                    for (int k = el; k < al; k++) b[cur + k] = 0;
                    cur += al;
                }
            }
            Unsafe.WriteUnaligned(b + 16, (ulong)cur);
            return cur;
        }
    }

    private static long RsVerify(byte[] buf, int totalBytes)
    {
        if (totalBytes < RsRowsOff) return 1;
        fixed (byte* b = buf)
        {
            if (b[0] != (byte)'R' || b[1] != (byte)'K') return 1;
            if (Unsafe.ReadUnaligned<ulong>(b + 16) != (ulong)totalBytes) return 1;
            int n = (int)Unsafe.ReadUnaligned<uint>(b + RsArrayHdr);
            int rowsEnd = RsRowsOff + n * RsRowStride;
            if (rowsEnd > totalBytes) return 1;
            int heapLo = (rowsEnd + 7) & ~7;
            long bad = 0;
            byte* p = b + RsRowsOff;
            for (int i = 0; i < n; i++, p += RsRowStride)
            {
                if ((Unsafe.ReadUnaligned<ulong>(p + OActive) >> 1) != 0UL) bad = 1;
                int nl = (int)Unsafe.ReadUnaligned<uint>(p + OName);
                if (nl > 12)
                {
                    int at = (int)(Unsafe.ReadUnaligned<uint>(p + OName + 12) << 3);
                    if (at < heapLo || at + nl > totalBytes ||
                        Unsafe.ReadUnaligned<ulong>(p + OName + 4) != Unsafe.ReadUnaligned<ulong>(b + at)) bad = 1;
                }
                int el = (int)Unsafe.ReadUnaligned<uint>(p + OEmail);
                if (el > 12)
                {
                    int at = (int)(Unsafe.ReadUnaligned<uint>(p + OEmail + 12) << 3);
                    if (at < heapLo || at + el > totalBytes ||
                        Unsafe.ReadUnaligned<ulong>(p + OEmail + 4) != Unsafe.ReadUnaligned<ulong>(b + at)) bad = 1;
                }
            }
            return bad;
        }
    }

    private static void RunBench(string target, string fmt, string op, int n, long bytes, Func<long> fn)
    {
        long check = fn();
        double nsPerTick = 1e9 / Stopwatch.Frequency;
        long acc = 0;
        long w0 = Stopwatch.GetTimestamp();
        while ((Stopwatch.GetTimestamp() - w0) * nsPerTick < 2.0e8) acc += fn();

        long reps = 1;
        while (true)
        {
            long t0 = Stopwatch.GetTimestamp();
            for (long r = 0; r < reps; r++) acc += fn();
            if ((Stopwatch.GetTimestamp() - t0) * nsPerTick >= 2.0e7 || reps >= (1L << 20)) break;
            reps <<= 1;
        }

        double[] samples = new double[11];
        for (int k = 0; k < 11; k++)
        {
            long t0 = Stopwatch.GetTimestamp();
            for (long r = 0; r < reps; r++) acc += fn();
            samples[k] = ((Stopwatch.GetTimestamp() - t0) * nsPerTick) / (reps * (double)n);
        }
        Array.Sort(samples);
        Volatile.Write(ref _sink, Volatile.Read(ref _sink) + acc);
        Console.WriteLine($"RESULT,{target},csharp,{fmt},{op},{n},{samples[0]:F3},{samples[5]:F3},{bytes},{check}");
    }

    private static void RunSize(string target, int n)
    {
        var src = MakePeople(n);
        var perm = MakePerm(n);
        const string keyStr = "Asha K";
        byte[] keyBuf = new byte[16];
        BitConverter.TryWriteBytes(keyBuf.AsSpan(0, 4), 6u);
        Encoding.ASCII.GetBytes(keyStr, keyBuf.AsSpan(4, 6));
        ulong k0 = BitConverter.ToUInt64(keyBuf, 0);
        ulong k1 = BitConverter.ToUInt64(keyBuf, 8);
        byte[] keyAscii = Encoding.ASCII.GetBytes(keyStr);

        // 1a. RAW C# (PersonClass[] reference objects)
        {
            var nat = new PersonClass[n];
            for (int i = 0; i < n; i++)
            {
                var p = src[i];
                nat[i] = new PersonClass { Id = p.Id, Score = p.Score, Balance = p.Balance, Age = p.Age, Level = p.Level, Active = p.Active, Name = p.Name, Email = p.Email };
            }
            long estBytes = (long)n * 96L;
            RunBench(target, "raw-csharp", "scan", n, estBytes, () =>
            {
                double s = 0;
                for (int i = 0; i < n; i++) { var p = nat[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "raw-csharp", "filter", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { var p = nat[i]; if (p.Active && p.Level > 5) c++; }
                return c;
            });
            RunBench(target, "raw-csharp", "random", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { var p = nat[perm[i]]; c += (long)IdMix(p.Id) + p.Name.Length + p.Email[0]; }
                return c;
            });
            RunBench(target, "raw-csharp", "name_eq", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) if (nat[i].Name == keyStr) c++;
                return c;
            });
            RunBench(target, "raw-csharp", "update", n, estBytes, () =>
            {
                for (int i = 0; i < n; i++) { var p = nat[i]; p.Age += 1; p.Score += 0.5; }
                return n;
            });
            RunBench(target, "raw-csharp", "build", n, estBytes, () =>
            {
                var outArr = new PersonClass[n];
                for (int i = 0; i < n; i++)
                {
                    var p = src[i];
                    outArr[i] = new PersonClass { Id = p.Id, Score = p.Score, Balance = p.Balance, Age = p.Age, Level = p.Level, Active = p.Active, Name = p.Name, Email = p.Email };
                }
                return outArr.Length;
            });
        }

        // 1b. RAW C# VALUE STRUCT (PersonStruct[] contiguous value-type array)
        {
            var nat = new PersonStruct[n];
            for (int i = 0; i < n; i++)
            {
                var p = src[i];
                nat[i] = new PersonStruct { Id = p.Id, Score = p.Score, Balance = p.Balance, Age = p.Age, Level = p.Level, Active = p.Active, Name = p.Name, Email = p.Email };
            }
            long estBytes = (long)n * Unsafe.SizeOf<PersonStruct>();
            RunBench(target, "raw-csharp-struct", "scan", n, estBytes, () =>
            {
                double s = 0;
                for (int i = 0; i < n; i++) { ref var p = ref nat[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "raw-csharp-struct", "filter", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { ref var p = ref nat[i]; if (p.Active && p.Level > 5) c++; }
                return c;
            });
            RunBench(target, "raw-csharp-struct", "random", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { ref var p = ref nat[perm[i]]; c += (long)IdMix(p.Id) + p.Name.Length + p.Email[0]; }
                return c;
            });
            RunBench(target, "raw-csharp-struct", "name_eq", n, estBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) if (nat[i].Name == keyStr) c++;
                return c;
            });
            RunBench(target, "raw-csharp-struct", "update", n, estBytes, () =>
            {
                for (int i = 0; i < n; i++) { ref var p = ref nat[i]; p.Age += 1; p.Score += 0.5; }
                return n;
            });
        }

        // 2. REAKTOR-STRUCT (C# Span/Unsafe.ReadUnaligned over Rev 3 byte[])
        {
            byte[] buf = new byte[RsRowsOff + n * 144 + 4096];
            long rsBytes = RsBuild(buf, src);

            RunBench(target, "reaktor-struct", "scan", n, rsBytes, () =>
            {
                double s = 0;
                fixed (byte* b = buf)
                {
                    byte* p = b + RsRowsOff;
                    for (int i = 0; i < n; i++, p += RsRowStride)
                        s += Unsafe.ReadUnaligned<double>(p + OScore) + Unsafe.ReadUnaligned<int>(p + OAge);
                }
                return ScoreCheck(s);
            });
            RunBench(target, "reaktor-struct", "filter", n, rsBytes, () =>
            {
                long c = 0;
                fixed (byte* b = buf)
                {
                    byte* p = b + RsRowsOff;
                    for (int i = 0; i < n; i++, p += RsRowStride)
                        c += ((p[OActive] != 0) & (Unsafe.ReadUnaligned<int>(p + OLevel) > 5)) ? 1 : 0;
                }
                return c;
            });
            RunBench(target, "reaktor-struct", "random", n, rsBytes, () =>
            {
                long c = 0;
                fixed (byte* b = buf)
                {
                    byte* first = b + RsRowsOff;
                    for (int i = 0; i < n; i++)
                    {
                        byte* p = first + (nint)perm[i] * RsRowStride;
                        long id = Unsafe.ReadUnaligned<long>(p + OId);
                        uint nl = Unsafe.ReadUnaligned<uint>(p + OName);
                        uint el = Unsafe.ReadUnaligned<uint>(p + OEmail);
                        byte e0 = el <= 12u ? p[OEmail + 4] : b[(nint)(Unsafe.ReadUnaligned<uint>(p + OEmail + 12) << 3)];
                        c += (long)IdMix(id) + nl + e0;
                    }
                }
                return c;
            });
            RunBench(target, "reaktor-struct", "name_eq", n, rsBytes, () =>
            {
                long c = 0;
                fixed (byte* b = buf)
                {
                    byte* p = b + RsRowsOff;
                    for (int i = 0; i < n; i++, p += RsRowStride)
                        c += ((Unsafe.ReadUnaligned<ulong>(p + OName) == k0) & (Unsafe.ReadUnaligned<ulong>(p + OName + 8) == k1)) ? 1 : 0;
                }
                return c;
            });
            RunBench(target, "reaktor-struct", "verify", n, rsBytes, () => RsVerify(buf, (int)rsBytes));
            RunBench(target, "reaktor-struct", "wire_scan", n, rsBytes, () =>
            {
                if (RsVerify(buf, (int)rsBytes) != 0) return 0;
                double s = 0;
                fixed (byte* b = buf)
                {
                    byte* p = b + RsRowsOff;
                    for (int i = 0; i < n; i++, p += RsRowStride)
                        s += Unsafe.ReadUnaligned<double>(p + OScore) + Unsafe.ReadUnaligned<int>(p + OAge);
                }
                return ScoreCheck(s);
            });
            RunBench(target, "reaktor-struct", "build", n, rsBytes, () => RsBuild(buf, src));
            RsBuild(buf, src);
            RunBench(target, "reaktor-struct", "update", n, rsBytes, () =>
            {
                fixed (byte* b = buf)
                {
                    byte* p = b + RsRowsOff;
                    for (int i = 0; i < n; i++, p += RsRowStride)
                    {
                        Unsafe.WriteUnaligned(p + OAge, Unsafe.ReadUnaligned<int>(p + OAge) + 1);
                        Unsafe.WriteUnaligned(p + OScore, Unsafe.ReadUnaligned<double>(p + OScore) + 0.5);
                    }
                }
                return n;
            });
        }

        // 3. FLATBUFFERS (official flatc --csharp --gen-mutable + Google.FlatBuffers 25.12.19)
        {
            var fbb = new FlatBufferBuilder(n * 128 + 1024);
            var offs = new Offset<FbPerson>[n];
            byte[] BuildFb()
            {
                fbb.Clear();
                for (int i = 0; i < n; i++)
                {
                    var p = src[i];
                    var nm = fbb.CreateString(p.Name);
                    var em = fbb.CreateString(p.Email);
                    offs[i] = FbPerson.CreatePerson(fbb, p.Id, p.Score, p.Balance, p.Age, p.Level, p.Active, nm, em);
                }
                var vec = FbPersonList.CreatePeopleVector(fbb, offs);
                var root = FbPersonList.CreatePersonList(fbb, vec);
                FbPersonList.FinishPersonListBuffer(fbb, root);
                return fbb.SizedByteArray();
            }
            byte[] fbWire = BuildFb();
            long fbBytes = fbWire.Length;
            var bb = new ByteBuffer(fbWire);
            var list = FbPersonList.GetRootAsPersonList(bb);

            RunBench(target, "flatbuffers", "scan", n, fbBytes, () =>
            {
                double s = 0;
                for (int i = 0; i < n; i++) { var p = list.People(i).Value; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "flatbuffers", "filter", n, fbBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { var p = list.People(i).Value; if (p.Active && p.Level > 5) c++; }
                return c;
            });
            RunBench(target, "flatbuffers", "random", n, fbBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++)
                {
                    var p = list.People(perm[i]).Value;
                    c += (long)IdMix(p.Id) + p.GetNameBytes().Length + p.GetEmailBytes()[0];
                }
                return c;
            });
            RunBench(target, "flatbuffers", "name_eq", n, fbBytes, () =>
            {
                long c = 0;
                ReadOnlySpan<byte> ks = keyAscii;
                for (int i = 0; i < n; i++) if (list.People(i).Value.GetNameBytes().SequenceEqual(ks)) c++;
                return c;
            });
            // Note: upstream Google.FlatBuffers 25.12.19 FlatBufferVerify.cs:243 casts
            // (pos - ReadSOffsetT) via Convert.ToInt16, overflowing Int16 whenever
            // the buffer exceeds 32,767 bytes (printing OverflowException per table).
            // Run official Verifier where valid (<= 32 KiB); above that, skip verify
            // and measure unverified root+scan for wire_scan (same as Kotlin/TS/Python).
            if (fbBytes <= 32767)
            {
                var fbVerifyOpts = new Google.FlatBuffers.Options(64, Math.Max(1_000_000, n + 16), true, true);
                RunBench(target, "flatbuffers", "verify", n, fbBytes, () =>
                {
                    var b2 = new ByteBuffer(fbWire);
                    var v = new Google.FlatBuffers.Verifier(b2, fbVerifyOpts);
                    return v.VerifyBuffer(null, false, bench.fb.PersonListVerify.Verify) ? 0L : 1L;
                });
                RunBench(target, "flatbuffers", "wire_scan", n, fbBytes, () =>
                {
                    var b2 = new ByteBuffer(fbWire);
                    var v = new Google.FlatBuffers.Verifier(b2, fbVerifyOpts);
                    if (!v.VerifyBuffer(null, false, bench.fb.PersonListVerify.Verify)) return 0L;
                    var l2 = FbPersonList.GetRootAsPersonList(b2);
                    double s = 0;
                    for (int i = 0; i < n; i++) { var p = l2.People(i).Value; s += p.Score + p.Age; }
                    return ScoreCheck(s);
                });
            }
            else
            {
                RunBench(target, "flatbuffers", "wire_scan", n, fbBytes, () =>
                {
                    var b2 = new ByteBuffer(fbWire);
                    var l2 = FbPersonList.GetRootAsPersonList(b2);
                    double s = 0;
                    for (int i = 0; i < n; i++) { var p = l2.People(i).Value; s += p.Score + p.Age; }
                    return ScoreCheck(s);
                });
            }
            RunBench(target, "flatbuffers", "build", n, fbBytes, () => BuildFb().Length);
            byte[] fbMut = (byte[])fbWire.Clone();
            var mlist = FbPersonList.GetRootAsPersonList(new ByteBuffer(fbMut));
            RunBench(target, "flatbuffers", "update", n, fbBytes, () =>
            {
                for (int i = 0; i < n; i++)
                {
                    var p = mlist.People(i).Value;
                    p.MutateAge(p.Age + 1);
                    p.MutateScore(p.Score + 0.5);
                }
                return n;
            });
        }

        // 4. JSON (official System.Text.Json)
        {
            byte[] jsonWire = JsonSerializer.SerializeToUtf8Bytes(src);
            long jsonBytes = jsonWire.Length;
            var parsed = JsonSerializer.Deserialize<PersonClass[]>(jsonWire);

            RunBench(target, "json", "scan", n, jsonBytes, () =>
            {
                double s = 0;
                for (int i = 0; i < n; i++) { var p = parsed[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "json", "filter", n, jsonBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { var p = parsed[i]; if (p.Active && p.Level > 5) c++; }
                return c;
            });
            RunBench(target, "json", "random", n, jsonBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) { var p = parsed[perm[i]]; c += (long)IdMix(p.Id) + p.Name.Length + p.Email[0]; }
                return c;
            });
            RunBench(target, "json", "name_eq", n, jsonBytes, () =>
            {
                long c = 0;
                for (int i = 0; i < n; i++) if (parsed[i].Name == keyStr) c++;
                return c;
            });
            RunBench(target, "json", "decode", n, jsonBytes, () => JsonSerializer.Deserialize<PersonClass[]>(jsonWire).Length);
            RunBench(target, "json", "wire_scan", n, jsonBytes, () =>
            {
                var arr = JsonSerializer.Deserialize<PersonClass[]>(jsonWire);
                double s = 0;
                for (int i = 0; i < arr.Length; i++) { var p = arr[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "json", "build", n, jsonBytes, () => JsonSerializer.SerializeToUtf8Bytes(src).Length);
            RunBench(target, "json", "update", n, jsonBytes, () =>
            {
                for (int i = 0; i < n; i++) { var p = parsed[i]; p.Age += 1; p.Score += 0.5; }
                return n;
            });
        }

        // 5. PROTOBUF (official protoc 36.2 --csharp_out + Google.Protobuf)
        {
            byte[] BuildPb()
            {
                var list = new PbPersonList();
                list.People.Capacity = n;
                for (int i = 0; i < n; i++)
                {
                    var p = src[i];
                    list.People.Add(new PbPerson
                    {
                        Id = p.Id, Score = p.Score, Balance = p.Balance, Age = p.Age,
                        Level = p.Level, Active = p.Active, Name = p.Name, Email = p.Email
                    });
                }
                return list.ToByteArray();
            }
            byte[] pbWire = BuildPb();
            long pbBytes = pbWire.Length;
            var parsed = PbPersonList.Parser.ParseFrom(pbWire);

            RunBench(target, "protobuf", "scan", n, pbBytes, () =>
            {
                var ppl = parsed.People;
                double s = 0;
                for (int i = 0; i < n; i++) { var p = ppl[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "protobuf", "filter", n, pbBytes, () =>
            {
                var ppl = parsed.People;
                long c = 0;
                for (int i = 0; i < n; i++) { var p = ppl[i]; if (p.Active && p.Level > 5) c++; }
                return c;
            });
            RunBench(target, "protobuf", "random", n, pbBytes, () =>
            {
                var ppl = parsed.People;
                long c = 0;
                for (int i = 0; i < n; i++) { var p = ppl[perm[i]]; c += (long)IdMix(p.Id) + p.Name.Length + p.Email[0]; }
                return c;
            });
            RunBench(target, "protobuf", "name_eq", n, pbBytes, () =>
            {
                var ppl = parsed.People;
                long c = 0;
                for (int i = 0; i < n; i++) if (ppl[i].Name == keyStr) c++;
                return c;
            });
            RunBench(target, "protobuf", "decode", n, pbBytes, () => PbPersonList.Parser.ParseFrom(pbWire).People.Count);
            RunBench(target, "protobuf", "wire_scan", n, pbBytes, () =>
            {
                var l2 = PbPersonList.Parser.ParseFrom(pbWire);
                var ppl = l2.People;
                double s = 0;
                for (int i = 0; i < ppl.Count; i++) { var p = ppl[i]; s += p.Score + p.Age; }
                return ScoreCheck(s);
            });
            RunBench(target, "protobuf", "build", n, pbBytes, () => BuildPb().Length);
            RunBench(target, "protobuf", "update", n, pbBytes, () =>
            {
                var ppl = parsed.People;
                for (int i = 0; i < n; i++) { var p = ppl[i]; p.Age += 1; p.Score += 0.5; }
                return n;
            });
        }
    }

    public static void Main(string[] args)
    {
        string target = args.Length > 0 ? args[0] : "mac-dotnet11";
        int[] sizes = args.Length > 1
            ? Array.ConvertAll(args[1..], int.Parse)
            : new[] { 256, 20000, 200000 };
        foreach (int n in sizes) RunSize(target, n);
    }
}
