package com.example.root.ffttest2.optical;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * UFlash-style optical channel codec, ported to Java.
 *
 * Payload bits -> convolutional code (K=3, rate 1/2) -> puncturing -> 4B5B RLL ->
 * framing (preamble/START/LEN/CODED/CRC/STOP). The receiver reverses this with a
 * soft-decision Viterbi decoder.
 */
public final class UflashCodec {
    private UflashCodec() {}

    public static final int[] RATE_SEVEN_EIGHTHS = {1, 1, 0, 1, 1, 0, 0};

    public static final int PREAMBLE_BITS = 16;
    public static final int START_BITS = 8;
    public static final int LEN_BITS = 16;
    public static final int CRC_BITS = 16;
    public static final int STOP_BITS = 8;

    public static String lastFailure = "";

    public static int[] preamble() {
        int[] out = new int[PREAMBLE_BITS];
        for (int i = 0; i < out.length; i++) out[i] = (i % 2 == 0) ? 1 : 0;
        return out;
    }

    public static int[] start() {
        int[] out = new int[START_BITS];
        Arrays.fill(out, 1);
        return out;
    }

    public static int[] stop() {
        int[] out = new int[STOP_BITS];
        Arrays.fill(out, 0);
        return out;
    }

    public static int encodedLength(int infoBits, int[] puncture) {
        int kept = 0;
        for (int v : puncture) if (v != 0) kept++;
        int total = (infoBits + 2) * 2 * kept;
        return total / puncture.length + (total % puncture.length == 0 ? 0 : 1);
    }

    /** Number of on-air slots for a frame carrying {@code payloadBits} bits. */
    public static int frameSlots(int payloadBits, int[] puncture) {
        int conv = encodedLength(payloadBits, puncture);
        int body = LEN_BITS + conv + CRC_BITS;
        int padded = ((body + 3) / 4) * 4;
        return PREAMBLE_BITS + START_BITS + (padded / 4) * 5 + STOP_BITS;
    }

    public static int[] bitsFromBytes(byte[] data, int bitCount) {
        int[] out = new int[bitCount];
        for (int i = 0; i < bitCount; i++) {
            int byteIndex = i >> 3;
            if (byteIndex >= data.length) break;
            out[i] = (data[byteIndex] >> (7 - (i & 7))) & 1;
        }
        return out;
    }

    public static byte[] bytesFromBits(int[] bits) {
        byte[] out = new byte[(bits.length + 7) / 8];
        for (int i = 0; i < bits.length; i++) {
            if (bits[i] != 0) out[i >> 3] |= (byte) (1 << (7 - (i & 7)));
        }
        return out;
    }

    public static int[] padToMultipleOf4(int[] bits) {
        int n = ((bits.length + 3) / 4) * 4;
        return Arrays.copyOf(bits, n);
    }

    public static int[] buildFrame(int[] payload, int[] puncture) {
        ConvCodec convCodec = new ConvCodec(puncture);
        int[] conv = convCodec.encode(payload);
        int[] body = new int[LEN_BITS + conv.length + CRC_BITS];
        int[] lenBits = Crc16.toBits(payload.length);
        System.arraycopy(lenBits, 0, body, 0, LEN_BITS);
        System.arraycopy(conv, 0, body, LEN_BITS, conv.length);
        int[] crcBits = Crc16.toBits(Crc16.compute(conv));
        System.arraycopy(crcBits, 0, body, LEN_BITS + conv.length, CRC_BITS);

        int[] line = Rll4b5b.encode(padToMultipleOf4(body));
        int[] frame = new int[PREAMBLE_BITS + START_BITS + line.length + STOP_BITS];
        int pos = 0;
        System.arraycopy(preamble(), 0, frame, pos, PREAMBLE_BITS); pos += PREAMBLE_BITS;
        System.arraycopy(start(), 0, frame, pos, START_BITS); pos += START_BITS;
        System.arraycopy(line, 0, frame, pos, line.length); pos += line.length;
        System.arraycopy(stop(), 0, frame, pos, STOP_BITS);
        return frame;
    }

    /**
     * Parse soft slots. Soft values are in [-127,127]; 0 means no camera observation.
     * When the preamble is locked, {@code knownStart} and {@code knownStop} fix framing.
     */
    public static int[] parseFrameSoft(int[] soft, int[] puncture, int expectedBits,
                                       int knownStart, int knownStop) {
        int hi = 40;
        int lo = -40;
        int start = knownStart;
        if (start < 0) {
            start = -1;
            int run = 0;
            for (int i = 0; i < soft.length; i++) {
                if (soft[i] >= hi) {
                    run++;
                    if (run == START_BITS) { start = i - run + 1; break; }
                } else run = 0;
            }
            if (start < 0) return fail("no START");
        }
        int bodyStart = start + START_BITS;
        int stop = knownStop;
        if (stop < 0) {
            stop = -1;
            int run = 0;
            for (int i = bodyStart; i < soft.length; i++) {
                if (soft[i] <= lo) {
                    if (run == 0) stop = i;
                    run++;
                    if (run == STOP_BITS) break;
                } else run = 0;
            }
            if (stop < 0 || stop <= bodyStart) return fail("no STOP");
        }
        if (stop + STOP_BITS > soft.length) return fail("truncated STOP");

        // 4B5B limits trailing body zeros to three, and the recovered phase can still be a
        // couple of slots early/late. Try the same small STOP shifts as the UFlash reference.
        StringBuilder detail = new StringBuilder();
        for (int z = 0; z <= 3; z++) {
            int trialStop = stop + z;
            if (trialStop + STOP_BITS > soft.length) break;
            boolean markerLow = true;
            for (int i = trialStop; i < trialStop + STOP_BITS; i++) {
                if (soft[i] >= hi) { markerLow = false; break; }
            }
            if (!markerLow) continue;

            int[] lineSoft = Arrays.copyOfRange(soft, bodyStart, trialStop);
            Rll4b5b.Decoded body = Rll4b5b.decodeSoft(lineSoft);
            detail.append("z=").append(z).append(" body=").append(body.hard.length).append(' ');
            if (body.hard.length < LEN_BITS + CRC_BITS + 8) continue;
            int len = Crc16.fromBits(body.hard, 0);
            int infoBits = expectedBits > 0 ? expectedBits : len;
            detail.append("len=").append(len).append(" info=").append(infoBits).append(' ');
            if (expectedBits <= 0 && (len <= 0 || len > 4096)) continue;
            int convLen = encodedLength(infoBits, puncture);
            detail.append("convLen=").append(convLen).append(' ');
            if (convLen <= 0 || body.hard.length < LEN_BITS + convLen + CRC_BITS) continue;
            int gotCrc = Crc16.fromBits(body.hard, LEN_BITS + convLen);
            int[] softConv = Arrays.copyOfRange(body.soft, LEN_BITS, LEN_BITS + convLen);
            ConvCodec convCodec = new ConvCodec(puncture);
            int[] payload = convCodec.decode(softConv, infoBits);
            int[] reencoded = convCodec.encode(payload);
            detail.append("crc=").append(Integer.toHexString(Crc16.compute(reencoded)))
                    .append('/').append(Integer.toHexString(gotCrc)).append(' ');
            if (Crc16.compute(reencoded) != gotCrc) continue;
            lastFailure = "";
            return payload;
        }
        return fail("body/LEN/CRC rejected (start=" + start + " stop=" + stop + ") " + detail);
    }

    private static int[] fail(String reason) {
        lastFailure = reason;
        return null;
    }

    public static final class Rll4b5b {
        private static final int[] ENC = {
                0b11110, 0b01001, 0b10100, 0b10101,
                0b01010, 0b01011, 0b01110, 0b01111,
                0b10010, 0b10011, 0b10110, 0b10111,
                0b11010, 0b11011, 0b11100, 0b11101
        };
        private static final int[] DEC = new int[32];
        static {
            Arrays.fill(DEC, -1);
            for (int i = 0; i < ENC.length; i++) DEC[ENC[i]] = i;
        }

        private Rll4b5b() {}

        public static int[] encode(int[] bits) {
            if (bits.length % 4 != 0) throw new IllegalArgumentException("4B5B needs multiple of 4 bits");
            int[] out = new int[bits.length / 4 * 5];
            int o = 0;
            for (int i = 0; i < bits.length; i += 4) {
                int n = 0;
                for (int j = 0; j < 4; j++) n = (n << 1) | (bits[i + j] & 1);
                int code = ENC[n];
                for (int s = 4; s >= 0; s--) out[o++] = (code >> s) & 1;
            }
            return out;
        }

        public static final class Decoded {
            public final int[] hard;
            public final int[] soft;
            Decoded(int[] hard, int[] soft) { this.hard = hard; this.soft = soft; }
        }

        /** Maximum-likelihood 4B5B decode from soft symbols. */
        public static Decoded decodeSoft(int[] soft) {
            int groups = soft.length / 5;
            int[] hard = new int[groups * 4];
            int[] softOut = new int[groups * 4];
            int o = 0;
            for (int i = 0; i < groups; i++) {
                long[] costs = new long[16];
                for (int candidate = 0; candidate < 16; candidate++) {
                    long cost = 0;
                    for (int j = 0; j < 5; j++) {
                        int b = (ENC[candidate] >> (4 - j)) & 1;
                        int s = soft[i * 5 + j];
                        if (s > 0 && b == 0) cost += s + 1L;
                        else if (s < 0 && b == 1) cost += -s;
                    }
                    costs[candidate] = cost;
                }
                long[] cost1 = new long[4];
                long[] cost0 = new long[4];
                Arrays.fill(cost1, Long.MAX_VALUE);
                Arrays.fill(cost0, Long.MAX_VALUE);
                for (int candidate = 0; candidate < 16; candidate++) {
                    for (int s = 0; s < 4; s++) {
                        int b = (candidate >> (3 - s)) & 1;
                        if (b == 1) cost1[s] = Math.min(cost1[s], costs[candidate]);
                        else cost0[s] = Math.min(cost0[s], costs[candidate]);
                    }
                }
                for (int s = 0; s < 4; s++) {
                    if (cost1[s] < cost0[s]) {
                        hard[o] = 1;
                        softOut[o] = (int) Math.min(127L, cost0[s] - cost1[s]);
                    } else if (cost0[s] < cost1[s]) {
                        hard[o] = 0;
                        softOut[o] = (int) -Math.min(127L, cost1[s] - cost0[s]);
                    } else {
                        hard[o] = 0;
                        softOut[o] = 0;
                    }
                    o++;
                }
            }
            return new Decoded(hard, softOut);
        }
    }

    /** K=3 rate-1/2 convolutional code with puncturing and soft Viterbi decoding. */
    public static final class ConvCodec {
        private final int[] puncture;

        public ConvCodec(int[] puncture) { this.puncture = puncture; }

        public int[] encode(int[] bits) {
            int s1 = 0, s2 = 0, pi = 0;
            List<Integer> out = new ArrayList<>((bits.length + 2) * 2);
            for (int i = 0; i <= bits.length + 1; i++) {
                int b = i < bits.length ? (bits[i] & 1) : 0;
                int g1 = b ^ s1 ^ s2;
                int g2 = b ^ s2;
                s2 = s1;
                s1 = b;
                if (puncture[pi % puncture.length] != 0) out.add(g1);
                pi++;
                if (puncture[pi % puncture.length] != 0) out.add(g2);
                pi++;
            }
            int[] result = new int[out.size()];
            for (int i = 0; i < result.length; i++) result[i] = out.get(i);
            return result;
        }

        public int[] decode(int[] soft, int infoBits) {
            int unpuncturedLen = (infoBits + 2) * 2;
            int[] expanded = new int[unpuncturedLen];
            int p = 0;
            for (int k = 0; k < unpuncturedLen; k++) {
                if (puncture[k % puncture.length] != 0) {
                    expanded[k] = p < soft.length ? soft[p] : 0;
                    p++;
                }
            }
            final int inf = 1000000;
            int steps = infoBits + 2;
            int[] metrics = {0, inf, inf, inf};
            int[][] back = new int[steps][4];
            for (int s = 0; s < steps; s++) Arrays.fill(back[s], -1);

            for (int t = 0; t < steps; t++) {
                int[] next = {inf, inf, inf, inf};
                int[] nextBack = {-1, -1, -1, -1};
                for (int state = 0; state < 4; state++) {
                    int m = metrics[state];
                    if (m >= inf) continue;
                    int s1 = state >> 1;
                    int s2 = state & 1;
                    for (int b = 0; b <= 1; b++) {
                        int g1 = b ^ s1 ^ s2;
                        int g2 = b ^ s2;
                        int ns = (b << 1) | s1;
                        int idx = t * 2;
                        int bm = 0;
                        if (idx < expanded.length) bm += g1 == 1 ? expanded[idx] : -expanded[idx];
                        if (idx + 1 < expanded.length) bm += g2 == 1 ? expanded[idx + 1] : -expanded[idx + 1];
                        int nm = m - bm;
                        if (nm < next[ns]) { next[ns] = nm; nextBack[ns] = state; }
                    }
                }
                for (int s = 0; s < 4; s++) { metrics[s] = next[s]; back[t][s] = nextBack[s]; }
            }
            int cur = 0;
            for (int s = 1; s < 4; s++) if (metrics[s] < metrics[cur]) cur = s;
            int[] out = new int[steps];
            for (int t = steps - 1; t >= 0; t--) {
                int prev = back[t][cur];
                out[t] = cur >> 1;
                cur = prev < 0 ? 0 : prev;
            }
            return Arrays.copyOf(out, infoBits);
        }
    }

    public static final class Crc16 {
        private static final int[] TABLE = new int[256];
        static {
            for (int i = 0; i < 256; i++) {
                int c = i << 8;
                for (int j = 0; j < 8; j++) {
                    c = (c & 0x8000) != 0 ? ((c << 1) ^ 0x1021) & 0xFFFF : (c << 1) & 0xFFFF;
                }
                TABLE[i] = c;
            }
        }

        private Crc16() {}

        public static int compute(int[] bits) {
            int crc = 0xFFFF;
            for (int b : bits) {
                int mix = ((crc >> 8) ^ (b & 1)) & 0xFF;
                crc = ((crc << 8) & 0xFFFF) ^ TABLE[mix];
            }
            return crc & 0xFFFF;
        }

        public static int[] toBits(int value) {
            int[] out = new int[16];
            for (int i = 0; i < 16; i++) out[i] = (value >> (15 - i)) & 1;
            return out;
        }

        public static int fromBits(int[] bits, int offset) {
            int v = 0;
            for (int i = 0; i < 16; i++) v = (v << 1) | (bits[offset + i] & 1);
            return v;
        }
    }
}
