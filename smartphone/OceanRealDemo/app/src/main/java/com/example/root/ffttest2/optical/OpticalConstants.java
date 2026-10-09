package com.example.root.ffttest2.optical;

/**
 * Shared constants for both transmitter and receiver.
 * Adjust values here to change bit rate, preamble, stop signal, etc.
 */
public final class OpticalConstants {
    // Bit duration in milliseconds – controls OOK speed. Faster values (e.g., 30 ms) give ~33 Hz.
    public static final long BIT_DURATION_MS = 30L; // default 30 ms per bit (~33 Hz)

    // Approximate time per sensor row (microseconds) – used by the receiver for timestamping.
    public static final double ROW_DURATION_MS = 0.03; // 30 µs per row

    // Minimum preamble (HIGH) duration in ms. Receiver expects >= 600 ms.
    public static final long PREAMBLE_MIN_MS = 600L;

    // Minimum STOP (LOW) duration in ms.
    public static final long STOP_MIN_MS = 800L;
}
