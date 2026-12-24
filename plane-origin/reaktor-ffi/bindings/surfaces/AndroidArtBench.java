import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class AndroidArtBench {
    static native long nativeInit();
    static native void nativeClose(long rt);
    static native int nativeCallDirect(long rt, int opId, ByteBuffer req, int reqLen, ByteBuffer resp, int respCap);
    static native int nativeCallCritical(long rt, int opId, byte[] req, int reqLen, byte[] resp, int respCap);
    static native int nativeBatchDirect(long rt, int opId, int count, int reqStride, ByteBuffer req, int respStride, ByteBuffer resp);
    static native String nativeJsonReduce(String jsonReq);
    static native int nativeRunHermesCodePush(String jsPath, String hbcPath);

    private static void putI32LE(byte[] b, int off, int v) {
        b[off] = (byte) (v & 0xFF);
        b[off + 1] = (byte) ((v >>> 8) & 0xFF);
        b[off + 2] = (byte) ((v >>> 16) & 0xFF);
        b[off + 3] = (byte) ((v >>> 24) & 0xFF);
    }

    private static void putI64LE(byte[] b, int off, long v) {
        putI32LE(b, off, (int) v);
        putI32LE(b, off + 4, (int) (v >>> 32));
    }

    private static long getI64LE(byte[] b, int off) {
        long lo = (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8) | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
        long hi = (b[off + 4] & 0xFFL) | ((b[off + 5] & 0xFFL) << 8) | ((b[off + 6] & 0xFFL) << 16) | ((b[off + 7] & 0xFFL) << 24);
        return lo | (hi << 32);
    }

    private static byte[] makeBlock96() {
        byte[] b = new byte[96];
        putI32LE(b, 0, 0x52535452);
        b[4] = 4;
        b[6] = 64;
        putI32LE(b, 12, 96);
        putI32LE(b, 16, 64);
        putI32LE(b, 24, 64);
        putI32LE(b, 32, 32);
        putI64LE(b, 64, 11L);
        putI64LE(b, 72, 22L);
        putI64LE(b, 80, 33L);
        putI64LE(b, 88, 44L);
        return b;
    }

    public static void main(String[] args) {
        System.load(args[0]);
        long rt = nativeInit();
        if (rt == 0L) throw new RuntimeException("nativeInit failed");

        byte[] block = makeBlock96();
        byte[] respArr = new byte[128];
        ByteBuffer reqDir = ByteBuffer.allocateDirect(64 * 96).order(ByteOrder.LITTLE_ENDIAN);
        ByteBuffer respDir = ByteBuffer.allocateDirect(64 * 72).order(ByteOrder.LITTLE_ENDIAN);
        for (int b = 0; b < 64; b++) {
            reqDir.position(b * 96);
            reqDir.put(block);
        }
        reqDir.position(0);

        // Warmup ART JIT
        for (int i = 0; i < 20_000; i++) {
            nativeCallDirect(rt, 2, reqDir, 96, respDir, 128);
            nativeCallCritical(rt, 2, block, 96, respArr, 128);
        }

        // 1. DirectByteBuffer zero-copy JNI -> C++23 rffi_call_sync_len
        int iters = 500_000;
        long acc = 0L;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            int n = nativeCallDirect(rt, 2, reqDir, 96, respDir, 128);
            if (n != 72) throw new RuntimeException("direct bad len " + n);
            acc += respDir.getLong(64);
        }
        long t1 = System.nanoTime();
        if (acc != (long) iters * 110L) throw new RuntimeException("direct checksum mismatch");
        double directNs = (double) (t1 - t0) / iters;

        // 2. GetPrimitiveArrayCritical byte[] JNI -> C++23 rffi_call_sync_len
        acc = 0L;
        t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            int n = nativeCallCritical(rt, 2, block, 96, respArr, 128);
            if (n != 72) throw new RuntimeException("critical bad len " + n);
            acc += getI64LE(respArr, 64);
        }
        t1 = System.nanoTime();
        if (acc != (long) iters * 110L) throw new RuntimeException("critical checksum mismatch");
        double criticalNs = (double) (t1 - t0) / iters;

        // 3. DirectByteBuffer Batch-64 amortized/call
        int batches = 20_000;
        for (int i = 0; i < 500; i++) nativeBatchDirect(rt, 2, 64, 96, reqDir, 72, respDir);
        acc = 0L;
        t0 = System.nanoTime();
        for (int i = 0; i < batches; i++) {
            int ok = nativeBatchDirect(rt, 2, 64, 96, reqDir, 72, respDir);
            if (ok != 64) throw new RuntimeException("batch bad ok " + ok);
            acc += respDir.getLong(63 * 72 + 64);
        }
        t1 = System.nanoTime();
        if (acc != (long) batches * 110L) throw new RuntimeException("batch checksum mismatch");
        double batchNs = (double) (t1 - t0) / (batches * 64L);

        // 4. Legacy JNI JSON String round-trip baseline
        int jsonIters = 100_000;
        for (int i = 0; i < 2000; i++) nativeJsonReduce("{\"words\":[11,22,33,44]}");
        acc = 0L;
        t0 = System.nanoTime();
        for (int i = 0; i < jsonIters; i++) {
            String req = "{\"words\":[" + 11 + "," + 22 + "," + 33 + "," + 44 + "]}";
            String out = nativeJsonReduce(req);
            int colon = out.indexOf(':');
            int brace = out.indexOf('}', colon);
            acc += Long.parseLong(out.substring(colon + 1, brace));
        }
        t1 = System.nanoTime();
        if (acc != (long) jsonIters * 110L) throw new RuntimeException("json checksum mismatch");
        double jsonNs = (double) (t1 - t0) / jsonIters;

        System.out.printf(
            "ANDROID_ART_JNI direct_buf_ns=%.2f critical_arr_ns=%.2f batch64_ns=%.2f json_jni_ns=%.2f speedup_direct=%.1fx speedup_batch=%.1fx%n",
            directNs, criticalNs, batchNs, jsonNs, jsonNs / directNs, jsonNs / batchNs
        );
        nativeClose(rt);

        // 5. Run real Android Hermes V1 (Prefab 260318099.0.8) Kotlin/JS Graph OTA Code Push inside ART!
        if (args.length >= 3) {
            int rc = nativeRunHermesCodePush(args[1], args[2]);
            if (rc != 0) throw new RuntimeException("Android Hermes V1 Code Push failed rc=" + rc);
        }
    }
}
