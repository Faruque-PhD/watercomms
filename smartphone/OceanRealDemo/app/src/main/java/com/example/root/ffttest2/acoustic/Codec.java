package com.example.root.ffttest2.acoustic;

/** Hamming(7,4), diagonal interleaving and Gray mapping. Ported from AquaRelay. */
public final class Codec {
    private Codec() {}

    private static final int[] ENC = new int[16];
    private static final int[] DEC = new int[128];

    static {
        for (int d = 0; d < 16; d++) {
            int d0 = d & 1, d1 = (d >> 1) & 1, d2 = (d >> 2) & 1, d3 = (d >> 3) & 1;
            int p0 = d0 ^ d1 ^ d3;
            int p1 = d0 ^ d2 ^ d3;
            int p2 = d1 ^ d2 ^ d3;
            ENC[d] = d | (p0 << 4) | (p1 << 5) | (p2 << 6);
        }
        for (int w = 0; w < 128; w++) {
            int best = -1;
            int bestDist = 99;
            for (int d = 0; d < 16; d++) {
                int dist = Integer.bitCount(ENC[d] ^ w);
                if (dist < bestDist) { bestDist = dist; best = d; }
            }
            DEC[w] = best | (bestDist > 0 ? 16 : 0);
        }
    }

    static int grayEncode(int k) {
        return k ^ (k >> 1);
    }

    static int grayDecode(int g) {
        int k = 0;
        for (; g != 0; g >>= 1) k ^= g;
        return k;
    }

    public static int[] encode(byte[] data, int sf) {
        int nibbles = 2 * data.length;
        int blocks = (nibbles + sf - 1) / sf;
        int[] out = new int[blocks * PhyConfig.DATA_SYMBOLS];
        int[] cw = new int[sf];
        for (int b = 0; b < blocks; b++) {
            for (int r = 0; r < sf; r++) {
                int idx = b * sf + r;
                int nib = 0;
                if (idx < nibbles) {
                    int v = data[idx >> 1] & 0xFF;
                    nib = (idx & 1) == 0 ? (v & 15) : (v >> 4);
                }
                cw[r] = ENC[nib];
            }
            for (int j = 0; j < PhyConfig.DATA_SYMBOLS; j++) {
                int value = 0;
                for (int i = 0; i < sf; i++) {
                    int bit = (cw[(i + j) % sf] >> j) & 1;
                    value |= bit << i;
                }
                out[b * PhyConfig.DATA_SYMBOLS + j] = grayDecode(value);
            }
        }
        return out;
    }

    public static final class Decoded {
        public final byte[] data;
        public final int corrected;
        public final int codewords;

        Decoded(byte[] data, int corrected, int codewords) {
            this.data = data;
            this.corrected = corrected;
            this.codewords = codewords;
        }
    }

    public static Decoded decodeSoft(float[] soft, int off, int sf, int nBytes) {
        int nibbles = 2 * nBytes;
        int blocks = (nibbles + sf - 1) / sf;
        byte[] out = new byte[nBytes];
        int corrected = 0;
        float[] m = new float[PhyConfig.DATA_SYMBOLS];
        for (int b = 0; b < blocks; b++) {
            for (int r = 0; r < sf; r++) {
                int hard = 0;
                for (int j = 0; j < PhyConfig.DATA_SYMBOLS; j++) {
                    int i = ((r - j) % sf + sf) % sf;
                    m[j] = soft[(off + b * PhyConfig.DATA_SYMBOLS + j) * sf + i];
                    if (m[j] > 0) hard |= 1 << j;
                }
                int best = 0;
                double bestScore = Double.NEGATIVE_INFINITY;
                for (int d = 0; d < 16; d++) {
                    int c = ENC[d];
                    double score = 0;
                    for (int j = 0; j < PhyConfig.DATA_SYMBOLS; j++) {
                        score += ((c >> j) & 1) != 0 ? m[j] : -m[j];
                    }
                    if (score > bestScore) { bestScore = score; best = d; }
                }
                if (ENC[best] != hard) corrected++;
                int idx = b * sf + r;
                if (idx < nibbles) {
                    if ((idx & 1) == 0) out[idx >> 1] |= (byte) best;
                    else out[idx >> 1] |= (byte) (best << 4);
                }
            }
        }
        return new Decoded(out, corrected, blocks * sf);
    }
}
