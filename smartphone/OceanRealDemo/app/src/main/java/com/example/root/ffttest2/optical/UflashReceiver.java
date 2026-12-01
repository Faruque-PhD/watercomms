package com.example.root.ffttest2.optical;

import android.graphics.ImageFormat;
import android.util.Log;
import androidx.annotation.NonNull;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * CameraX rolling-shutter optical receiver using the UFlash reliable decoding chain:
 * row profile -> one bright-strip observation per camera frame -> preamble phase lock ->
 * soft slot extraction -> RLL + CRC-verified Viterbi decode.
 */
public final class UflashReceiver implements ImageAnalysis.Analyzer {
    private static final String TAG = "UflashRx";

    public interface Listener {
        void onStatus(String status);
        void onDecoded(byte[] bytes);
    }

    private static final class RowSample {
        final long t;
        final int luma;
        RowSample(long t, int luma) { this.t = t; this.luma = luma; }
    }

    private final Listener listener;
    private final int expectedPayloadBits;
    private final long bitPeriodNs;
    private final int[] puncture;
    private final int frameSlots;
    private final ExecutorService decodeExecutor = Executors.newSingleThreadExecutor();

    private volatile boolean decoding;
    private volatile long epochNs = -1;
    private volatile long lockedT = -1;
    private volatile int lockedScore = 0;
    private volatile double threshold = 128;
    private volatile double swing = 0;
    private double ambientOffset = 0;
    private double stripRow = -1;
    private volatile long rollingSkewNs = 0;
    private boolean skewLogged = false;
    private boolean debugLogged = false;
    private long lastFrameNs = 0;
    private long lastDecodeTryMs = 0;
    private volatile boolean decodeBusy;
    private final Object samplesLock = new Object();
    private final List<RowSample> samples = new ArrayList<>();

    public UflashReceiver(int expectedPayloadBits, long bitPeriodMs, int[] puncture, Listener listener) {
        this.expectedPayloadBits = expectedPayloadBits;
        this.bitPeriodNs = bitPeriodMs * 1000000L;
        this.puncture = puncture.clone();
        this.listener = listener;
        this.frameSlots = UflashCodec.frameSlots(expectedPayloadBits, puncture);
    }

    public void setDecoding(boolean on) {
        decoding = on;
        if (!on) reset();
    }

    public void setRollingShutterSkewNs(long skewNs) {
        if (skewNs <= 0 || rollingSkewNs == skewNs) return;
        rollingSkewNs = skewNs;
        if (!skewLogged) {
            skewLogged = true;
            Log.i(TAG, "rolling shutter skew=" + skewNs + "ns");
        }
    }

    public void reset() {
        synchronized (samplesLock) { samples.clear(); }
        epochNs = -1;
        lockedT = -1;
        lockedScore = 0;
        threshold = 128;
        swing = 0;
        stripRow = -1;
        lastFrameNs = 0;
        lastDecodeTryMs = 0;
        if (listener != null) listener.onStatus("Optical receiver reset");
    }

    @Override
    public void analyze(@NonNull ImageProxy image) {
        if (!decoding || image.getFormat() != ImageFormat.YUV_420_888) {
            image.close();
            return;
        }
        try {
            ImageProxy.PlaneProxy plane = image.getPlanes()[0];
            float[] profile = rowProfile(plane.getBuffer(), plane.getRowStride(), plane.getPixelStride(),
                    image.getWidth(), image.getHeight());
            analyzeProfile(profile, image.getImageInfo().getTimestamp(), image.getHeight());
        } catch (RuntimeException e) {
            Log.e(TAG, "analyze error: " + e.getMessage());
        } finally {
            image.close();
        }
    }

    /** Mean luma per sensor row over the brightest column band (the LED spot). */
    private float[] rowProfile(ByteBuffer buf, int rowStride, int pixelStride, int w, int h) {
        long[] colSum = new long[w];
        for (int r = 0; r < h; r += 4) {
            int base = r * rowStride;
            for (int x = 0; x < w; x++) colSum[x] += buf.get(base + x * pixelStride) & 0xFF;
        }
        int win = Math.max(16, w / 8);
        long cur = 0;
        for (int x = 0; x < win; x++) cur += colSum[x];
        long best = cur;
        int bestX = 0;
        for (int x = 1; x <= w - win; x++) {
            cur += colSum[x + win - 1] - colSum[x - 1];
            if (cur > best) { best = cur; bestX = x; }
        }
        float[] out = new float[h];
        for (int y = 0; y < h; y++) {
            int base = y * rowStride + bestX * pixelStride;
            long sum = 0;
            for (int x = 0; x < win; x++) sum += buf.get(base + x * pixelStride) & 0xFF;
            out[y] = (float) sum / win;
        }
        return out;
    }

    private void analyzeProfile(float[] profile, long ts, int height) {
        float lo = Float.POSITIVE_INFINITY;
        float hi = Float.NEGATIVE_INFINITY;
        for (float v : profile) {
            if (v < lo) lo = v;
            if (v > hi) hi = v;
        }
        float frameSwing = hi - lo;
        if (hi >= 60f) {
            threshold = lo + 0.55 * frameSwing + ambientOffset;
            swing = frameSwing;
        }
        if (lastFrameNs > 0) {
            double dt = (ts - lastFrameNs) / 1e6;
            if (dt > 0 && dt < 1000) ambientOffset = Math.max(-30, Math.min(30, ambientOffset * 0.99));
        }
        lastFrameNs = ts;

        if (epochNs < 0) epochNs = ts;
        long frameStart = ts - epochNs;
        long rowNs = (rollingSkewNs > 0 ? rollingSkewNs : 33333333L) / Math.max(1, height);
        boolean ledPresent = hi >= 60f;
        double centerRow = stripRow > 0 ? stripRow : height * 0.86;
        double stripLuma = lo;
        if (ledPresent && frameSwing > 0) {
            double cut = lo + 0.5 * frameSwing;
            double sum = 0;
            double rowSum = 0;
            int n = 0;
            for (int r = 0; r < height; r++) {
                if (profile[r] >= cut) { sum += profile[r]; rowSum += r; n++; }
            }
            if (n > 0) {
                centerRow = rowSum / n;
                stripLuma = sum / n;
                stripRow = centerRow;
            }
        }
        long sampleT = frameStart + (long) (centerRow * rowNs);
        synchronized (samplesLock) {
            samples.add(new RowSample(sampleT, (int) stripLuma));
            if (samples.size() > 20000) samples.subList(0, samples.size() - 15000).clear();
        }

        long now = System.currentTimeMillis();
        if (!decodeBusy && now - lastDecodeTryMs >= 1000 && swing > 0 && sampleCount() >= 100) {
            lastDecodeTryMs = now;
            decodeBusy = true;
            final List<RowSample> snapshot;
            synchronized (samplesLock) { snapshot = new ArrayList<>(samples); }
            final double thr = threshold;
            final double sw = swing;
            decodeExecutor.execute(new Runnable() {
                @Override public void run() {
                    try { tryDecode(snapshot, thr, sw); }
                    catch (RuntimeException e) { Log.e(TAG, "decode error: " + e.getMessage()); }
                    finally { decodeBusy = false; }
                }
            });
        }
    }

    private int sampleCount() {
        synchronized (samplesLock) { return samples.size(); }
    }

    private int softFromLuma(int luma, double thr, double sw) {
        if (sw <= 0) return 0;
        int v = (int) (((luma - thr) / (sw / 2.0)) * 110.0);
        // A 33 ms camera strip samples a 35 ms slot, so some observations land near a
        // transition. Their sign is unreliable: forcing them to a hard +/- value creates
        // sporadic 0->1 errors that break the 4B5B/CRC chain. Report them as erasures and
        // let the RLL + Viterbi stages resolve them from the surrounding parity instead.
        if (v > 0 && v < 40) return 0;
        if (v < 0 && v > -40) return 0;
        return Math.max(-127, Math.min(127, v));
    }

    private int softForSlot(List<RowSample> list, long start, long end, double thr, double sw) {
        if (list.isEmpty() || end <= start) return 0;
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).t < start) lo = mid + 1; else hi = mid;
        }
        if (lo >= list.size() || list.get(lo).t >= end) {
            // A 33 ms camera frame can leave a slot boundary just past the last sample.
            if (lo == 0 || list.get(lo - 1).t < start) return 0;
            lo--;
        }
        long center = start + (end - start) / 2;
        RowSample best = list.get(lo);
        long bestDist = Math.abs(best.t - center);
        if (lo + 1 < list.size() && list.get(lo + 1).t < end) {
            RowSample next = list.get(lo + 1);
            long d = Math.abs(next.t - center);
            if (d < bestDist) { best = next; bestDist = d; }
        }
        // The strip luma already represents the LED state during readout. Samples close to a
        // transition naturally land between the thresholds; attenuating them here destroyed
        // otherwise valid soft symbols.
        return softFromLuma(best.luma, thr, sw);
    }

    private void tryDecode(List<RowSample> list, double thr, double sw) {
        int markerBits = UflashCodec.PREAMBLE_BITS + UflashCodec.START_BITS;
        long needNs = (long) markerBits * bitPeriodNs;
        long firstT = list.get(0).t;
        long lastT = list.get(list.size() - 1).t;
        if (lastT - firstT < needNs + bitPeriodNs) return;

        if (lockedT < 0) {
            long coarse = Math.max(500000L, bitPeriodNs / 4);
            long fine = Math.max(10000L, bitPeriodNs / 512);
            long bestT = firstT;
            int bestScore = Integer.MIN_VALUE;
            for (long t = firstT; t + needNs <= lastT; t += coarse) {
                int score = scoreAt(list, t, thr, sw, needNs);
                if (score > bestScore) { bestScore = score; bestT = t; }
            }
            long refineStart = Math.max(firstT, bestT - coarse);
            long refineEnd = Math.min(lastT - needNs, bestT + coarse);
            for (long t = refineStart; t <= refineEnd; t += fine) {
                int score = scoreAt(list, t, thr, sw, needNs);
                if (score > bestScore) { bestScore = score; bestT = t; }
            }
            if (bestScore < 600) return;
            lockedT = bestT;
            lockedScore = bestScore;
            Log.d(TAG, "preamble lock score=" + bestScore);
        }

        long t0 = lockedT;
        if (t0 < firstT || t0 > lastT) { lockedT = -1; lockedScore = 0; return; }
        if (lastT < t0 + needNs) return;

        int lineLen = frameSlots - UflashCodec.PREAMBLE_BITS - UflashCodec.START_BITS - UflashCodec.STOP_BITS;
        int knownStart = UflashCodec.PREAMBLE_BITS;
        int knownStop = knownStart + UflashCodec.START_BITS + lineLen;
        int maxBits = (int) Math.min(2500, (lastT - t0) / bitPeriodNs + 1);
        if (maxBits < frameSlots) return;

        int[] soft = softSlots(list, t0, maxBits, thr, sw);
        int[] payload = UflashCodec.parseFrameSoft(soft, puncture, expectedPayloadBits, knownStart, knownStop);
        if (payload == null && maxBits >= frameSlots) {
            long step = Math.max(50000L, bitPeriodNs / 64);
            outer:
            for (int mag = 1; mag <= 64; mag++) {
                int[] signs = (mag % 2 == 0) ? new int[]{1, -1} : new int[]{-1, 1};
                for (int sign : signs) {
                    long alt = t0 + sign * mag * step;
                    if (alt < firstT || alt > lastT || lastT < alt + needNs) continue;
                    int altMax = (int) Math.min(2500, (lastT - alt) / bitPeriodNs + 1);
                    if (altMax < frameSlots) continue;
                    int[] altSoft = softSlots(list, alt, altMax, thr, sw);
                    int[] altPayload = UflashCodec.parseFrameSoft(altSoft, puncture,
                            expectedPayloadBits, knownStart, knownStop);
                    if (altPayload != null) {
                        payload = altPayload;
                        lockedT = alt;
                        Log.d(TAG, "phase refined by " + (sign * mag * step / 1000) + "us");
                        break outer;
                    }
                }
            }
        }
        if (payload == null) {
            int erasures = 0;
            for (int i = 0; i < Math.min(frameSlots, soft.length); i++) {
                if (soft[i] == 0) erasures++;
            }
            if (!debugLogged && soft.length >= frameSlots) {
                debugLogged = true;
                StringBuilder hard = new StringBuilder(soft.length);
                for (int v : soft) {
                    if (v >= 40) hard.append('1');
                    else if (v <= -40) hard.append('0');
                    else hard.append('?');
                }
                Log.d(TAG, "debug erasures=" + erasures + " hard=" + hard);
            }
            Log.d(TAG, "parse fail: " + UflashCodec.lastFailure + ", erasures="
                    + erasures + "/" + Math.min(frameSlots, soft.length));

            // The sender immediately starts the next packet. Keeping the failed preamble lock
            // makes every later frame parse against stale phase and never re-acquire.
            long frameEnd = t0 + (long) frameSlots * bitPeriodNs;
            synchronized (samplesLock) {
                while (!samples.isEmpty() && samples.get(0).t < frameEnd) samples.remove(0);
            }
            lockedT = -1;
            lockedScore = 0;
            return;
        }
        int erasures = 0;
        for (int i = 0; i < Math.min(frameSlots, soft.length); i++) {
            if (soft[i] == 0) erasures++;
        }
        Log.i(TAG, "Decoded optical frame (" + payload.length + " bits, lock=" + lockedScore
                + ", erasures=" + erasures + "/" + Math.min(frameSlots, soft.length) + ")");
        if (listener != null) listener.onDecoded(UflashCodec.bytesFromBits(payload));

        // Keep samples from the next frame. Clearing everything here discards the start of
        // the following preamble when the sender begins the next packet before decode returns.
        long frameEnd = t0 + (long) frameSlots * bitPeriodNs;
        synchronized (samplesLock) {
            while (!samples.isEmpty() && samples.get(0).t < frameEnd) samples.remove(0);
        }
        lockedT = -1;
        lockedScore = 0;
    }

    private int scoreAt(List<RowSample> list, long t0, double thr, double sw, long needNs) {
        int lo = 0, hi = list.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (list.get(mid).t < t0) lo = mid + 1; else hi = mid;
        }
        int score = 0;
        long stop = t0 + needNs;
        for (int i = lo; i < list.size() && list.get(i).t < stop; i++) {
            RowSample s = list.get(i);
            long k = (s.t - t0) / bitPeriodNs;
            int expected = k < UflashCodec.PREAMBLE_BITS ? (k % 2 == 0 ? 1 : -1) : 1;
            score += expected * softFromLuma(s.luma, thr, sw);
        }
        return score;
    }

    private int[] softSlots(List<RowSample> list, long t0, int count, double thr, double sw) {
        int[] out = new int[count];
        for (int k = 0; k < count; k++) {
            out[k] = softForSlot(list, t0 + k * bitPeriodNs, t0 + (k + 1L) * bitPeriodNs, thr, sw);
        }
        return out;
    }
}
