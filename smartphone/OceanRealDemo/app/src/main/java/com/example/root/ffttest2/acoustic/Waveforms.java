package com.example.root.ffttest2.acoustic;

/** Chirp waveforms shared by the modulator and receiver. Ported from AquaRelay. */
final class Waveforms {
    private Waveforms() {}

    static double[] symbolPhase(PhyConfig c, int k) {
        double[] phase = new double[c.symbolLen];
        double acc = 0;
        for (int n = 0; n < c.symbolLen; n++) {
            phase[n] = acc;
            int step = (k * c.os + n) % c.symbolLen;
            double f = c.lowHz + c.bandwidthHz * (step + 0.5) / c.symbolLen;
            acc += 2 * Math.PI * f / c.sampleRate;
        }
        return phase;
    }

    static double[] preamblePhase(PhyConfig c) {
        double[] phase = new double[c.preambleLen];
        double acc = 0;
        for (int n = 0; n < c.preambleLen; n++) {
            phase[n] = acc;
            double f = c.lowHz + c.bandwidthHz * (1.0 - (n + 0.5) / c.preambleLen);
            acc += 2 * Math.PI * f / c.sampleRate;
        }
        return phase;
    }
}
