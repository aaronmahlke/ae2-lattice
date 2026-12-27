package dev.ae2lattice.dev;

/**
 * Cheap counters for the developer benchmark. All updates are guarded by {@link #ON}, a static final constant, so the
 * JIT removes them entirely for players.
 */
public final class Perf {
    public static final boolean ON = DevMode.ENABLED;

    // ---- server thread
    /** Time spent in Lattice's per-tick server work (snapshot build + packet encode + send). */
    public static long serverTickNs;
    /** Part of serverTickNs spent building snapshots (the rest is encoding + sending). */
    public static long buildNs;
    /** Time spent in Lattice's AE2 hooks (push / return / finish observers). */
    public static long hookNs;
    public static long hookCalls;
    public static long packetsSent;
    public static long bytesSent;
    public static long encodeNs;

    // ---- client
    public static long decodeNs;
    public static long packetsReceived;
    public static long bytesReceived;
    public static long applyNs;
    public static long overlayNs;

    public static synchronized void reset() {
        serverTickNs = buildNs = hookNs = hookCalls = packetsSent = bytesSent = encodeNs = 0;
        decodeNs = packetsReceived = bytesReceived = applyNs = overlayNs = 0;
    }

    public static synchronized void addDecode(long ns, int bytes) {
        decodeNs += ns;
        packetsReceived++;
        bytesReceived += bytes;
    }

    public static synchronized void addEncode(long ns, int bytes) {
        encodeNs += ns;
        packetsSent++;
        bytesSent += bytes;
    }

    private Perf() {}
}
