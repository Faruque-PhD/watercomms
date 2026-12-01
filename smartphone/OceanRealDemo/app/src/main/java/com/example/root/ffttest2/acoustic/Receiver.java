package com.example.root.ffttest2.acoustic;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Streaming CSS receiver. Ported from AquaRelay. */
public final class Receiver {
    public static final class Frame {
        public final byte[] payload;
        public final long startSample;
        public final long endSample;
        public final double snrDb;
        public final double detectRatio;
        public final int corrected;
        public final int codewords;
        public final double driftPpm;
        public final double peak;
        public final double clipped;
        public final String mode;

        public Frame(byte[] payload, long startSample, long endSample, double snrDb, double detectRatio,
                     int corrected, int codewords, double driftPpm, double peak, double clipped, String mode) {
            this.payload = payload;
            this.startSample = startSample;
            this.endSample = endSample;
            this.snrDb = snrDb;
            this.detectRatio = detectRatio;
            this.corrected = corrected;
            this.codewords = codewords;
            this.driftPpm = driftPpm;
            this.peak = peak;
            this.clipped = clipped;
            this.mode = mode;
        }
    }

    private enum State { SEARCH, HEADER, PAYLOAD }

    private static final double DETECT_RATIO = 30.0;
    private static final double SHARPNESS = 2.5;
    private static final double MIN_MATCH = 0.08;
    private static final double MIN_AMPLITUDE = 2e-4;

    private final PhyConfig cfg;
    private final float[][] refCos;
    private final float[][] refSin;
    private final int nfft;
    private final int hop;
    private final int guard;
    private final int track;
    private final int context;
    private final Fft fft;
    private final double[] tplRe;
    private final double[] tplIm;
    private final double[] wRe;
    private final double[] wIm;
    private final float[] sortBuf;
    private final double[] power;
    private final boolean[][] bitSet;
    private final double minPeakPower;
    private final int bandLo;
    private final int bandHi;

    private float[] buf = new float[1 << 17];
    private long base = 0;
    private int len = 0;

    private volatile State state = State.SEARCH;
    private long searchPos = 0;
    private long frameStart;
    private double symStart;
    private double drift;
    private boolean firstPilot;
    private double firstDrift;
    private double detectRatio;
    private int payloadLen;
    private int maxPayload = 255;
    private int headerCorrected;
    private double sumPeak;
    private double sumOther;

    private long preambles;
    private long headerFails;
    private long frames;

    public Receiver(PhyConfig cfg) {
        this.cfg = cfg;
        refCos = new float[cfg.m][cfg.symbolLen];
        refSin = new float[cfg.m][cfg.symbolLen];
        for (int k = 0; k < cfg.m; k++) {
            double[] ph = Waveforms.symbolPhase(cfg, k);
            for (int n = 0; n < cfg.symbolLen; n++) {
                refCos[k][n] = (float) Math.cos(ph[n]);
                refSin[k][n] = (float) Math.sin(ph[n]);
            }
        }
        power = new double[cfg.m];
        bitSet = new boolean[cfg.sf][cfg.m];
        for (int k = 0; k < cfg.m; k++) {
            int g = Codec.grayEncode(k);
            for (int i = 0; i < cfg.sf; i++) bitSet[i][k] = ((g >> i) & 1) != 0;
        }
        guard = 480;
        track = cfg.os / 2 - 1;
        context = 8 * cfg.os;
        int size = 4096;
        while (size < 2 * cfg.preambleLen || size - cfg.preambleLen + 1 < 4 * guard) size <<= 1;
        nfft = size;
        hop = nfft - cfg.preambleLen + 1;
        fft = new Fft(nfft);
        tplRe = new double[nfft];
        tplIm = new double[nfft];
        double[] ph = Waveforms.preamblePhase(cfg);
        for (int n = 0; n < cfg.preambleLen; n++) {
            tplRe[n] = Math.cos(ph[n]);
            tplIm[n] = Math.sin(ph[n]);
        }
        fft.transform(tplRe, tplIm, false);
        wRe = new double[nfft];
        wIm = new double[nfft];
        sortBuf = new float[hop];
        bandLo = (int) Math.floor((double) cfg.lowHz * nfft / cfg.sampleRate);
        bandHi = (int) Math.ceil((double) (cfg.lowHz + cfg.bandwidthHz) * nfft / cfg.sampleRate);
        double a = MIN_AMPLITUDE * cfg.preambleLen / 2.0;
        minPeakPower = a * a;
    }

    public PhyConfig config() { return cfg; }
    public long preambles() { return preambles; }
    public long headerFails() { return headerFails; }
    public long frames() { return frames; }
    public long samplesFed() { return base + len; }

    public void setMaxPayload(int bytes) { maxPayload = Math.max(1, Math.min(255, bytes)); }

    public boolean busy() { return state != State.SEARCH; }

    public void reset() {
        base += len;
        len = 0;
        state = State.SEARCH;
        searchPos = base;
    }

    public List<Frame> feed(short[] pcm) {
        return feed(pcm, 0, pcm.length);
    }

    public List<Frame> feed(short[] pcm, int off, int count) {
        ensure(count);
        for (int i = 0; i < count; i++) buf[len + i] = pcm[off + i] / 32768f;
        len += count;
        List<Frame> out = new ArrayList<>();
        while (step(out)) { /* keep going while there is enough data */ }
        compact();
        return out;
    }

    private void ensure(int extra) {
        if (len + extra <= buf.length) return;
        compact();
        if (len + extra <= buf.length) return;
        int cap = buf.length;
        while (cap < len + extra) cap <<= 1;
        buf = Arrays.copyOf(buf, cap);
    }

    private void compact() {
        long keepFrom = state == State.SEARCH ? searchPos - context : frameStart;
        int drop = (int) Math.min(len, Math.max(0, keepFrom - base));
        if (drop == 0) return;
        if (drop < len && drop < (1 << 14)) return;
        System.arraycopy(buf, drop, buf, 0, len - drop);
        base += drop;
        len -= drop;
    }

    private boolean step(List<Frame> out) {
        if (state == State.SEARCH) return search();
        if (state == State.HEADER) return header();
        return payload(out);
    }

    private boolean search() {
        if (searchPos < base) searchPos = base;
        int back = (int) Math.min(context, searchPos - base);
        long start = searchPos - back;
        if (base + len < start + nfft) return false;
        int o = (int) (start - base);
        for (int i = 0; i < nfft; i++) {
            wRe[i] = buf[o + i];
            wIm[i] = 0;
        }
        fft.transform(wRe, wIm, false);
        double bandEnergy = 0;
        for (int i = bandLo; i <= bandHi; i++) bandEnergy += wRe[i] * wRe[i] + wIm[i] * wIm[i];
        bandEnergy = 2 * bandEnergy / nfft;
        for (int i = 0; i < nfft; i++) {
            double re = wRe[i] * tplRe[i] + wIm[i] * tplIm[i];
            double im = wIm[i] * tplRe[i] - wRe[i] * tplIm[i];
            wRe[i] = re;
            wIm[i] = im;
        }
        fft.transform(wRe, wIm, true);
        int peak = back;
        double peakPow = 0;
        for (int i = 0; i < hop; i++) {
            double p = wRe[i] * wRe[i] + wIm[i] * wIm[i];
            sortBuf[i] = (float) p;
            if (i >= back && p > peakPow) { peakPow = p; peak = i; }
        }
        Arrays.sort(sortBuf);
        double median = sortBuf[hop / 2];
        double ratio = peakPow / (median + 1e-12);
        if (ratio < DETECT_RATIO || peakPow < minPeakPower) {
            searchPos = start + hop;
            return true;
        }
        if (peak > hop - cfg.preambleLen) {
            searchPos = start + peak;
            return true;
        }
        double around = 0;
        int count = 0;
        for (int i = Math.max(0, peak - context); i <= peak + context; i++) {
            if (Math.abs(i - peak) <= cfg.os) continue;
            around += wRe[i] * wRe[i] + wIm[i] * wIm[i];
            count++;
        }
        if (count > 0 && peakPow < SHARPNESS * around / count) {
            searchPos = start + peak + cfg.os + 1;
            return true;
        }
        double match = 2 * peakPow / (cfg.preambleLen * (bandEnergy + 1e-12));
        if (match < MIN_MATCH) {
            searchPos = start + peak + cfg.os + 1;
            return true;
        }
        preambles++;
        frameStart = start + peak;
        symStart = frameStart + cfg.preambleLen + cfg.gapLen;
        drift = 0;
        firstPilot = true;
        detectRatio = ratio;
        sumPeak = 0;
        sumOther = 0;
        state = State.HEADER;
        return true;
    }

    private boolean have(int symbols) {
        long need = (long) Math.ceil(symStart + (double) symbols * cfg.symbolLen + drift) + track + 2;
        return base + len >= need;
    }

    private boolean header() {
        int hb = cfg.headerBlocks();
        int hdrSymbols = 2 * hb * PhyConfig.BLOCK_SYMBOLS;
        if (base + len < (long) symStart + (long) hdrSymbols * cfg.symbolLen + 4L * cfg.os) return false;
        int[] chirp = new int[2 * hb * PhyConfig.DATA_SYMBOLS];
        float[] metric = new float[chirp.length * cfg.sf];
        demodBlocks(0, 2 * hb, chirp, metric);
        int found = -1;
        int corrected = 0;
        for (int copy = 0; copy < 2 && found < 0; copy++) {
            int first = copy * hb * PhyConfig.DATA_SYMBOLS;
            Codec.Decoded d = Codec.decodeSoft(metric, first, cfg.sf, 2);
            int l = d.data[0] & 0xFF;
            if (l >= 1 && l <= maxPayload && ((Crc.crc8(d.data, 0, 1) ^ 0x5A) & 0xFF) == (d.data[1] & 0xFF)) {
                found = l;
                corrected = d.corrected;
            }
        }
        if (found < 0) {
            headerFails++;
            searchPos = frameStart + guard;
            state = State.SEARCH;
            return true;
        }
        payloadLen = found;
        headerCorrected = corrected;
        state = State.PAYLOAD;
        return true;
    }

    private boolean payload(List<Frame> out) {
        int hb = cfg.headerBlocks();
        int pb = cfg.blocksFor(payloadLen);
        int total = (2 * hb + pb) * PhyConfig.BLOCK_SYMBOLS;
        if (!have(total)) return false;
        int[] chirp = new int[pb * PhyConfig.DATA_SYMBOLS];
        float[] metric = new float[chirp.length * cfg.sf];
        demodBlocks(2 * hb, pb, chirp, metric);
        Codec.Decoded d = Codec.decodeSoft(metric, 0, cfg.sf, payloadLen);
        long end = Math.round(symStart + (double) total * cfg.symbolLen + drift);
        double span = (double) total * cfg.symbolLen;
        double ppm = -1e6 * (drift - firstDrift) / span;
        double noise = sumOther / (cfg.m - 1);
        double snr = noise > 0 && sumPeak > noise ? 10 * Math.log10(sumPeak / noise - 1) : 0;
        int from = (int) Math.max(0, frameStart - base);
        int to = (int) Math.min(len, end - base);
        float pk = 0;
        int clip = 0;
        for (int i = from; i < to; i++) {
            float v = Math.abs(buf[i]);
            if (v > pk) pk = v;
            if (v >= 0.98f) clip++;
        }
        out.add(new Frame(d.data, frameStart, end, snr, detectRatio,
                d.corrected + headerCorrected, d.codewords + cfg.sf * hb, ppm,
                pk, to > from ? clip / (double) (to - from) : 0, cfg.name));
        frames++;
        searchPos = end;
        state = State.SEARCH;
        return true;
    }

    private void demodBlocks(int firstBlock, int blocks, int[] chirpOut, float[] softOut) {
        int n = cfg.symbolLen;
        int o = 0;
        for (int b = 0; b < blocks; b++) {
            int sym = (firstBlock + b) * PhyConfig.BLOCK_SYMBOLS;
            long p = Math.round(symStart + (double) sym * n + drift);
            int bestE = 0;
            double best = -1;
            for (int e = -track; e <= track; e++) {
                double v = correlate(0, p + e);
                if (v > best) { best = v; bestE = e; }
            }
            if (firstPilot) {
                drift += bestE;
                firstDrift = drift;
                firstPilot = false;
            } else {
                drift += 0.5 * bestE;
            }
            for (int j = 1; j < PhyConfig.BLOCK_SYMBOLS; j++) {
                long q = Math.round(symStart + (double) (sym + j) * n + drift);
                int arg = 0;
                double max = -1;
                double sum = 0;
                for (int k = 0; k < cfg.m; k++) {
                    double v = correlate(k, q);
                    power[k] = v;
                    sum += v;
                    if (v > max) { max = v; arg = k; }
                }
                sumPeak += max;
                sumOther += sum - max;
                for (int i = 0; i < cfg.sf; i++) {
                    double one = 0;
                    double zero = 0;
                    boolean[] set = bitSet[i];
                    for (int k = 0; k < cfg.m; k++) {
                        if (set[k]) { if (power[k] > one) one = power[k]; }
                        else if (power[k] > zero) zero = power[k];
                    }
                    softOut[o * cfg.sf + i] = (float) (Math.sqrt(one) - Math.sqrt(zero));
                }
                chirpOut[o++] = arg;
            }
        }
    }

    private double correlate(int k, long pos) {
        int o = (int) (pos - base);
        int n = cfg.symbolLen;
        if (o < 0 || o + n > len) return 0;
        float[] c = refCos[k];
        float[] s = refSin[k];
        double re = 0;
        double im = 0;
        for (int i = 0; i < n; i++) {
            float x = buf[o + i];
            re += x * c[i];
            im += x * s[i];
        }
        return re * re + im * im;
    }
}
