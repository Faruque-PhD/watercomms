package com.example.root.ffttest2.acoustic;

import java.util.zip.CRC32;

/** Checksums used by the direct acoustic link. Ported from AquaRelay. */
public final class Crc {
    private Crc() {}

    public static int crc8(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; i++) {
            crc ^= data[i] & 0xFF;
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x80) != 0) ? ((crc << 1) ^ 0x07) & 0xFF : (crc << 1) & 0xFF;
            }
        }
        return crc;
    }

    public static int crc16(byte[] data, int off, int len) {
        return crc16Update(0xFFFF, data, off, len);
    }

    public static int crc16Update(int crc, byte[] data, int off, int len) {
        for (int i = off; i < off + len; i++) {
            crc ^= (data[i] & 0xFF) << 8;
            for (int b = 0; b < 8; b++) {
                crc = ((crc & 0x8000) != 0) ? ((crc << 1) ^ 0x1021) & 0xFFFF : (crc << 1) & 0xFFFF;
            }
        }
        return crc;
    }

    public static long crc32(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data, 0, data.length);
        return c.getValue();
    }
}
