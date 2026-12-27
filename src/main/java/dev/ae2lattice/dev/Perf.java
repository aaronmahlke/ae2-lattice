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
    /** The longest single tick. */
    public static long serverMaxNs;

    public static void addServer(long ns) {
        serverTickNs += ns;
        serverMaxNs = Math.max(serverMaxNs, ns);
    }
    /** Part of serverTickNs spent building snapshots (the rest is encoding + sending). */
    public static long buildNs;
    /** Time spent in Lattice's AE2 hooks (push / return / finish observers). */
    public static long hookNs;
    public static long hookCalls;
    public static long packetsSent;
    public static long bytesSent;
    public static long encodeNs;

    // ---- where a snapshot build spends its time (bench marker with sections=1; adds timer overhead)
    public static final boolean SECTIONS = ON && DevMode.intParam("sections", 0) != 0;
    private static final java.util.Map<String, long[]> SECTION_NS = new java.util.LinkedHashMap<>();
    private static long lapAt;

    public static void lapStart() {
        if (SECTIONS) lapAt = System.nanoTime();
    }

    /** Books the time since the previous lap under this name. Server thread only. */
    public static void lap(String name) {
        if (!SECTIONS) return;
        long now = System.nanoTime();
        SECTION_NS.computeIfAbsent(name, k -> new long[1])[0] += now - lapAt;
        lapAt = System.nanoTime();
    }

    private static final java.util.Map<String, long[]> FRAME_NS = new java.util.LinkedHashMap<>();
    private static long frameLapAt;

    /** Parts of the current frame that took over 1 ms, to explain a slow one. */
    private static final StringBuilder LAPS = new StringBuilder();
    private static long slowLapAt, gcAt;

    private static long gcMs() {
        long sum = 0;
        for (var gc : java.lang.management.ManagementFactory.getGarbageCollectorMXBeans()) sum += gc.getCollectionTime();
        return sum;
    }

    public static void frameStart() {
        if (!ON) return;
        LAPS.setLength(0);
        gcAt = gcMs();
        slowLapAt = System.nanoTime();
        if (SECTIONS) frameLapAt = System.nanoTime();
    }

    /** Like {@link #lap} for the parts of a frame. Render thread only. */
    public static void frameLap(String name) {
        if (!ON) return;
        long at = System.nanoTime();
        if (at - slowLapAt > 1_000_000) LAPS.append(' ').append(name).append(' ').append((at - slowLapAt) / 100_000 / 10.0);
        slowLapAt = at;
        if (!SECTIONS) return;
        FRAME_NS.computeIfAbsent(name, k -> new long[1])[0] += System.nanoTime() - frameLapAt;
        frameLapAt = System.nanoTime();
    }

    public static String frameSections(double frames) {
        var sb = new StringBuilder();
        FRAME_NS.forEach((k, v) -> sb.append(String.format("    %-14s %8.3f ms/frame%n", k, v[0] / 1e6 / frames)));
        return sb.toString();
    }

    public static String sections(double ticks) {
        var sb = new StringBuilder();
        SECTION_NS.forEach((k, v) -> sb.append(String.format("    %-14s %8.3f ms/tick%n", k, v[0] / 1e6 / ticks)));
        SECTION_NS.values().forEach(v -> v[0] = 0);
        return sb.toString();
    }

    // ---- client
    public static long decodeNs;
    public static long packetsReceived;
    public static long bytesReceived;
    public static long applyNs;
    public static long overlayNs;
    /** The longest single frame of the overlay. */
    public static long overlayMaxNs;

    public static void addOverlay(long ns) {
        overlayNs += ns;
        overlayMaxNs = Math.max(overlayMaxNs, ns);
        if (ns > 7_000_000) dev.ae2lattice.Lattice.LOG.info("Lattice slow frame: {} ms, garbage collection {} ms, parts over 1 ms:{}", ns / 1e6, gcMs() - gcAt, LAPS);
    }

    public static synchronized void reset() {
        serverMaxNs = 0;
        serverTickNs = buildNs = hookNs = hookCalls = packetsSent = bytesSent = encodeNs = 0;
        decodeNs = packetsReceived = bytesReceived = applyNs = overlayNs = overlayMaxNs = 0;
        SECTION_NS.values().forEach(v -> v[0] = 0);
        FRAME_NS.values().forEach(v -> v[0] = 0);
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
