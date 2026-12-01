package com.example.root.ffttest2.acoustic;

/** CSS/chirp acoustic modem modes. Ported from AquaRelay. */
public final class PhyConfig {
    public static final int BLOCK_SYMBOLS = 8;
    public static final int DATA_SYMBOLS = 7;
    public static final int MAX_PAYLOAD = 255;

    public final String name;
    public final int sampleRate;
    public final int sf;
    public final int bandwidthHz;
    public final int lowHz;
    public final int m;
    public final int os;
    public final int symbolLen;
    public final int preambleLen;
    public final int gapLen;
    public final double amplitude;

    public PhyConfig(String name, int sampleRate, int sf, int bandwidthHz, int lowHz,
                     int preambleLen, int gapLen, double amplitude) {
        if (sf < 3 || sf > 8) throw new IllegalArgumentException("sf must be 3..8");
        if (sampleRate % bandwidthHz != 0)
            throw new IllegalArgumentException("sampleRate must be a multiple of bandwidth");
        if (lowHz + bandwidthHz >= sampleRate / 2)
            throw new IllegalArgumentException("band exceeds Nyquist");
        this.name = name;
        this.sampleRate = sampleRate;
        this.sf = sf;
        this.bandwidthHz = bandwidthHz;
        this.lowHz = lowHz;
        this.m = 1 << sf;
        this.os = sampleRate / bandwidthHz;
        this.symbolLen = m * os;
        this.preambleLen = preambleLen;
        this.gapLen = gapLen;
        this.amplitude = amplitude;
    }

    /** Fast data mode: SF4, 1-4 kHz, 5.3 ms symbols. */
    public static PhyConfig fast() {
        return new PhyConfig("fast", 48000, 4, 3000, 1000, 1920, 480, 0.8);
    }

    /** Robust control/ACK mode: SF5, 1.5-3.5 kHz, 16 ms symbols. */
    public static PhyConfig robust() {
        return new PhyConfig("robust", 48000, 5, 2000, 1500, 3840, 480, 0.8);
    }

    public int blocksFor(int nBytes) {
        return (2 * nBytes + sf - 1) / sf;
    }

    public int headerBlocks() {
        return blocksFor(2);
    }

    public int frameSamples(int nBytes) {
        return preambleLen + gapLen
                + (2 * headerBlocks() + blocksFor(nBytes)) * BLOCK_SYMBOLS * symbolLen;
    }

    public double frameSeconds(int nBytes) {
        return frameSamples(nBytes) / (double) sampleRate;
    }

    @Override
    public String toString() {
        return name + " (SF" + sf + ", " + lowHz + "-" + (lowHz + bandwidthHz) + " Hz, "
                + String.format("%.1f", 1000.0 * symbolLen / sampleRate) + " ms symbols)";
    }
}
