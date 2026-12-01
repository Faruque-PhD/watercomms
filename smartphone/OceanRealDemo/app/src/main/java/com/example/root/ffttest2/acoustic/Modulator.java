package com.example.root.ffttest2.acoustic;

/** Turns link frames into 16-bit PCM audio. Ported from AquaRelay. */
public final class Modulator {
    public static final double WAKE_SECONDS = 0.4;
    public static final double WAKE_GAP_SECONDS = 0.12;

    private final PhyConfig cfg;
    private final short[][] symbol;
    private final short[] preamble;

    public Modulator(PhyConfig cfg) {
        this.cfg = cfg;
        double peak = cfg.amplitude * 32767.0;
        symbol = new short[cfg.m][cfg.symbolLen];
        int ramp = Math.max(1, cfg.os / 2);
        for (int k = 0; k < cfg.m; k++) {
            double[] ph = Waveforms.symbolPhase(cfg, k);
            for (int n = 0; n < cfg.symbolLen; n++) {
                double w = 1.0;
                if (n < ramp) w = 0.5 - 0.5 * Math.cos(Math.PI * (n + 0.5) / ramp);
                else if (n >= cfg.symbolLen - ramp)
                    w = 0.5 - 0.5 * Math.cos(Math.PI * (cfg.symbolLen - n - 0.5) / ramp);
                symbol[k][n] = (short) Math.round(peak * w * Math.sin(ph[n]));
            }
        }
        preamble = new short[cfg.preambleLen];
        double[] ph = Waveforms.preamblePhase(cfg);
        int pramp = Math.min(96, cfg.preambleLen / 8);
        for (int n = 0; n < cfg.preambleLen; n++) {
            double w = 1.0;
            if (n < pramp) w = 0.5 - 0.5 * Math.cos(Math.PI * (n + 0.5) / pramp);
            else if (n >= cfg.preambleLen - pramp)
                w = 0.5 - 0.5 * Math.cos(Math.PI * (cfg.preambleLen - n - 0.5) / pramp);
            preamble[n] = (short) Math.round(peak * w * Math.sin(ph[n]));
        }
    }

    /** Band-limited noise that wakes the speaker amplifier without looking like a preamble. */
    public short[] wakeUp(long seed) {
        int n = (int) Math.round(WAKE_SECONDS * cfg.sampleRate);
        java.util.Random rnd = new java.util.Random(seed);
        int tones = 48;
        double[] f = new double[tones];
        double[] p = new double[tones];
        for (int k = 0; k < tones; k++) {
            f[k] = 2 * Math.PI * (cfg.lowHz + cfg.bandwidthHz * (k + rnd.nextDouble()) / tones) / cfg.sampleRate;
            p[k] = 2 * Math.PI * rnd.nextDouble();
        }
        double[] x = new double[n];
        double max = 1e-9;
        for (int i = 0; i < n; i++) {
            double v = 0;
            for (int k = 0; k < tones; k++) v += Math.sin(f[k] * i + p[k]);
            x[i] = v;
            max = Math.max(max, Math.abs(v));
        }
        int fade = cfg.sampleRate / 50;
        double peak = 0.5 * cfg.amplitude * 32767.0 / max;
        short[] out = new short[n];
        for (int i = 0; i < n; i++) {
            double w = 1.0;
            if (i < fade) w = 0.5 - 0.5 * Math.cos(Math.PI * (i + 0.5) / fade);
            else if (i >= n - fade) w = 0.5 - 0.5 * Math.cos(Math.PI * (n - i - 0.5) / fade);
            out[i] = (short) Math.round(peak * w * x[i]);
        }
        return out;
    }

    static byte[] header(int payloadLen) {
        byte[] h = new byte[2];
        h[0] = (byte) payloadLen;
        h[1] = (byte) (Crc.crc8(h, 0, 1) ^ 0x5A);
        return h;
    }

    public short[] modulate(byte[] payload) {
        if (payload.length < 1 || payload.length > PhyConfig.MAX_PAYLOAD)
            throw new IllegalArgumentException("payload must be 1.." + PhyConfig.MAX_PAYLOAD + " bytes");
        short[] out = new short[cfg.frameSamples(payload.length)];
        System.arraycopy(preamble, 0, out, 0, preamble.length);
        int pos = cfg.preambleLen + cfg.gapLen;
        int[] hdr = Codec.encode(header(payload.length), cfg.sf);
        pos = writeBlocks(out, pos, hdr);
        pos = writeBlocks(out, pos, hdr);
        writeBlocks(out, pos, Codec.encode(payload, cfg.sf));
        return out;
    }

    private int writeBlocks(short[] out, int pos, int[] chirp) {
        for (int i = 0; i < chirp.length; i++) {
            if (i % PhyConfig.DATA_SYMBOLS == 0) {
                System.arraycopy(symbol[0], 0, out, pos, cfg.symbolLen);
                pos += cfg.symbolLen;
            }
            System.arraycopy(symbol[chirp[i]], 0, out, pos, cfg.symbolLen);
            pos += cfg.symbolLen;
        }
        return pos;
    }
}
