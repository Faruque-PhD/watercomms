package com.example.root.ffttest2;

import android.app.Activity;
import android.os.SystemClock;
import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;


public class Decoder {
    private static com.example.root.ffttest2.transport.ImageAssembler imageAssembler;

    public static void setImageAssembler(com.example.root.ffttest2.transport.ImageAssembler assembler) {
        imageAssembler = assembler;
    }

    public static com.example.root.ffttest2.transport.ImageAssembler getImageAssembler() {
        return imageAssembler;
    }

    /**
     * Decodes the received data and returns true if it was a valid image packet.
     */
    public static boolean decode_helper(Activity av, double[] data, int[] valid_bins) {
        // --- 1. DATA_RCV_START & HARDWARE TRIGGER ---
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "DATA_RCV_START", SendChirpAsyncTask.getSyncTag() + " Beginning Decoding");
            // Log that hardware recording has stopped and software processing has begun
            MainActivity.activityInstance.logPerf("BOB", "MIC_HARDWARE_STOP", SendChirpAsyncTask.getSyncTag() + " Buffer Full -> Processing Start");
        }

        // --- EXISTING FUNCTIONAL LOGIC (DO NOT REMOVE) ---
        long tStart = SystemClock.elapsedRealtime();
        data = Utils.filter(data);
        long tFiltered = SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "PROC_LATENCY", "Filter:" + (tFiltered - tStart) + "ms");
        }

        // Fixed: Use absolute bin numbers directly if provided
        int bin1 = (valid_bins != null && valid_bins.length >= 1 && valid_bins[0] != -1) ? 
                   valid_bins[0] : 20;
        int bin2 = (valid_bins != null && valid_bins.length >= 1 && valid_bins[valid_bins.length - 1] != -1) ? 
                   valid_bins[valid_bins.length - 1] : 79;

        // Acoustic packets are transmitted as fixed-size payload blocks so Bob can
        // know the OFDM burst length before decoding the packet header.
        int uncodedBits = com.example.root.ffttest2.transport.ImagePacket.serializedSizeBits(
                com.example.root.ffttest2.transport.ImagePacketizer.DEFAULT_PAYLOAD_SIZE);
        int expectedBits = (uncodedBits + Constants.cc[2] - 1) * 2;

        // Compute carrier/pilot layout (must match generateDataSymbols exactly)
        int numCarriers = bin2 - bin1 + 1;
        int data_per_sym;
        int numrounds;
        if (Constants.USE_PILOTS) {
            int pilots_per_sym = (int) Math.ceil((double) numCarriers / Constants.PILOT_SPACING);
            data_per_sym = numCarriers - pilots_per_sym;
        } else {
            data_per_sym = numCarriers;
        }
        numrounds = (int) Math.ceil((double) expectedBits / (double) data_per_sym);
        Log.d("BOB", "Expected Bits: " + expectedBits + " | Symbols needed: " + numrounds + " | Bins: [" + bin1 + ", " + bin2 + "] | data_per_sym: " + data_per_sym);

        int ptime = PreambleGen.preamble_s().length;
        int start = ptime + Constants.ChirpGap;

        // SAFETY CHECK: Ensure we have enough data for pilots
        if (data == null || start + Constants.Cp + Constants.Ns >= data.length) {
            Log.e("Decoder", "Signal too short for pilots (DataLen: " + (data != null ? data.length : 0) + ")");
            return false;
        }

        double[] rx_pilots = Utils.segment(data, start + Constants.Cp, start + Constants.Cp + Constants.Ns - 1);
        start = start + Constants.Cp + Constants.Ns;

        double[] tx_pilots = Utils.convert(SymbolGeneration.getTrainingSymbol(Utils.arange(bin1, bin2)));
        if (tx_pilots == null || tx_pilots.length < Constants.Cp + Constants.Ns) {
             Log.e("Decoder", "Failed to generate training symbol");
             return false;
        }
        tx_pilots = Utils.segment(tx_pilots, Constants.Cp, Constants.Ns + Constants.Cp - 1);

        double[][] tx_spec = Utils.fftcomplexoutnative_double(tx_pilots, tx_pilots.length);
        double[][] rx_spec = Utils.fftcomplexoutnative_double(rx_pilots, rx_pilots.length);
        
        if (tx_spec == null || rx_spec == null) {
            Log.e("Decoder", "FFT failed for pilots");
            return false;
        }
        
        double[][] weights = Utils.dividenative(tx_spec, rx_spec);
        if (weights == null) {
            Log.e("Decoder", "Channel weight calculation failed");
            return false;
        }
        
        double[][] recovered_pilot_sym = Utils.timesnative(rx_spec, weights);
        if (recovered_pilot_sym == null) {
            Log.e("Decoder", "Pilot recovery failed");
            return false;
        }
        long tChanEst = SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "PROC_LATENCY", "ChanEst:" + (tChanEst - tFiltered) + "ms");
        }

        int numsyms = numrounds;
        double[][][] symbols = new double[numsyms + 1][][];
        symbols[0] = recovered_pilot_sym;

        int actualFilled = 0;
        long tFFTStart = SystemClock.elapsedRealtime();
        for (int i = 0; i < numsyms; i++) {
            int symStart = start + Constants.Cp;
            int symEnd = start + Constants.Cp + Constants.Ns - 1;
            
            // BOUNDS CHECK: Ensure we have enough data for the next symbol
            if (symEnd >= data.length) {
                if (MainActivity.activityInstance != null) {
                    MainActivity.activityInstance.logPerf("BOB", "DECODE_ERROR", "Signal Truncated at symbol " + i + " (DataLen:" + data.length + ")");
                }
                break;
            }

            double[] sym = Utils.segment(data, symStart, symEnd);
            start = start + Constants.Cp + Constants.Ns;

            double[][] sym_spec = Utils.fftcomplexoutnative_double(sym, sym.length);
            sym_spec = Utils.timesnative(sym_spec, weights);
            symbols[i + 1] = sym_spec;
            actualFilled++;
        }
        long tFFTEnd = SystemClock.elapsedRealtime();
        
        // CRITICAL FIX: Trim symbols array to the actual number of symbols found
        if (actualFilled < numsyms) {
            symbols = Arrays.copyOf(symbols, actualFilled + 1);
        }

        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "PROC_LATENCY", "FFT_Total:" + (tFFTEnd - tFFTStart) + "ms | Syms:" + actualFilled);
        }

        short[][] demodulatedBits = Modulation.pskdemod_differential(symbols, new int[]{bin1, bin2});
        long tDemod = SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "PROC_LATENCY", "Demod:" + (tDemod - tFFTEnd) + "ms");
        }

        StringBuilder codedBuilder = new StringBuilder();
        int extractedBits = 0;
        for (int i = 0; i < demodulatedBits.length; i++) {
            // demodulatedBits[i] has length dataBins (pilots already stripped by pskdemod_differential)
            // Unshuffle the data_bits array — same length as sender shuffled
            short[] dataBits = demodulatedBits[i];
            short[] newbits = SymbolGeneration.unshuffle(dataBits, i);
            // Take exactly data_per_sym bits from this symbol (uniform, matching sender)
            // For the very last symbol, only take what we still need
            int bitsToTake = Math.min(data_per_sym, expectedBits - extractedBits);
            if (bitsToTake <= 0) break;
            for (int j = 0; j < bitsToTake && j < newbits.length; j++) {
                codedBuilder.append(newbits[j]);
            }
            extractedBits += bitsToTake;
        }
        String coded = codedBuilder.toString();

        long tViterbiStart = SystemClock.elapsedRealtime();
        String uncoded = Utils.decode(coded, Constants.cc[0], Constants.cc[1], Constants.cc[2]);
        long tViterbiEnd = SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("BOB", "PROC_LATENCY", "Viterbi:" + (tViterbiEnd - tViterbiStart) + "ms");
        }
        Log.d("Decoder", "Uncoded bits length: " + uncoded.length() + " | Bits: " + (uncoded.length() > 64 ? uncoded.substring(0, 64) + "..." : uncoded));
        // --- END EXISTING FUNCTIONAL LOGIC ---

        // --- IMAGE PACKET DETECTION ---
        try {
            // First, try to locate the magic header bit-pattern inside the uncoded bitstream.
            String magic = "0100111101010010"; // 'OR' 16-bit magic
            String inverted = uncoded.replace('0', 'x').replace('1', '0').replace('x', '1');

            byte[] decodedBytes = null;
            com.example.root.ffttest2.transport.ImagePacket packet = null;

            // Try likely payload sizes (acoustic=128, optical=32) to be robust
            int[] possiblePayloads = new int[]{128, 32};
            for (int payload : possiblePayloads) {
                int totalPacketBits = (com.example.root.ffttest2.transport.ImagePacket.HEADER_SIZE + payload + com.example.root.ffttest2.transport.ImagePacket.CRC_SIZE) * 8;
                int idx = uncoded.indexOf(magic);
                int idxInv = inverted.indexOf(magic);

                if (idx != -1 && uncoded.length() >= idx + totalPacketBits) {
                    String packetBits = uncoded.substring(idx, idx + totalPacketBits);
                    decodedBytes = bitsToBytes(packetBits);
                    // Dump candidate to diagnostics
                    dumpBytes(decodedBytes, "candidate_idx_" + idx + "_payload_" + payload);
                    packet = com.example.root.ffttest2.transport.ImagePacket.fromBytes(decodedBytes);
                    if (packet == null) {
                        packet = com.example.root.ffttest2.transport.ImagePacket.fromBytesLenient(decodedBytes);
                        if (packet != null) android.util.Log.w("Decoder", "Packet accepted by lenient parser at idx=" + idx + ", payload=" + payload);
                    }
                    if (packet != null) break;
                }
                if (idxInv != -1 && uncoded.length() >= idxInv + totalPacketBits) {
                    String packetBits = inverted.substring(idxInv, idxInv + totalPacketBits);
                    decodedBytes = bitsToBytes(packetBits);
                    // Dump inverted candidate to diagnostics
                    dumpBytes(decodedBytes, "candidate_idxInv_" + idxInv + "_payload_" + payload);
                    packet = com.example.root.ffttest2.transport.ImagePacket.fromBytes(decodedBytes);
                    if (packet == null) {
                        packet = com.example.root.ffttest2.transport.ImagePacket.fromBytesLenient(decodedBytes);
                        if (packet != null) android.util.Log.w("Decoder", "Packet accepted by lenient parser (inverted) at idxInv=" + idxInv + ", payload=" + payload);
                    }
                    if (packet != null) break;
                }
            }

            // Enhanced fallback: try parsing with multiple payload sizes before whole-stream fallback
        if (packet == null) {
            // Attempt to parse with common payload sizes (in bytes)
            int[] payloadSizes = new int[]{256, 128, 64, 32, 16}; // expanded payload options for robustness
            boolean found = false;
            for (int payload : payloadSizes) {
                int totalBits = (com.example.root.ffttest2.transport.ImagePacket.HEADER_SIZE + payload + com.example.root.ffttest2.transport.ImagePacket.CRC_SIZE) * 8;
                if (uncoded.length() < totalBits) continue;
                // slide window through uncoded bits
                for (int offset = 0; offset <= uncoded.length() - totalBits; offset++) {
                    String candidateBits = uncoded.substring(offset, offset + totalBits);
                    byte[] candBytes = bitsToBytes(candidateBits);
                    dumpBytes(candBytes, "candidate_payload_" + payload + "_offset_" + offset);
                    packet = com.example.root.ffttest2.transport.ImagePacket.fromBytes(candBytes);
                    if (packet != null) { found = true; break; }
                    // try lenient if strict fails
                    packet = com.example.root.ffttest2.transport.ImagePacket.fromBytesLenient(candBytes);
                    if (packet != null) { android.util.Log.w("Decoder", "Lenient packet accepted for payload " + payload + " at offset " + offset); found = true; break; }
                }
                if (found) break;
            }
            // Final fallback to whole stream if still not found
            if (!found) {
                decodedBytes = bitsToBytes(uncoded);
                dumpBytes(decodedBytes, "fallback_wholestream");
                packet = com.example.root.ffttest2.transport.ImagePacket.fromBytes(decodedBytes);
                if (packet == null) {
                    packet = com.example.root.ffttest2.transport.ImagePacket.fromBytesLenient(decodedBytes);
                    if (packet != null) android.util.Log.w("Decoder", "Packet accepted by lenient parser (fallback whole stream)");
                }
            }
        }

            if (packet != null) {
                Log.d("BOB", "VALID Image Packet detected! Pkt: " + packet.packetIndex + "/" + packet.totalPackets + " | ID: " + packet.imageId);
                if (imageAssembler != null) {
                    if (MainActivity.activityInstance != null) {
                        MainActivity.activityInstance.logPerf("BOB", "IMAGE_PKT_RCV", SendChirpAsyncTask.getSyncTag() + " Pkt:" + packet.packetIndex + "/" + packet.totalPackets);
                    }
                    imageAssembler.addPacket(packet);
                    return true; // Handled as image packet
                } else {
                    Log.e("Decoder", "ImageAssembler is NULL");
                }
            } else {
                Log.w("Decoder", "Packet deserialization returned NULL (Magic mismatch?)");
            }
        } catch (Exception e) {
            Log.e("Decoder", "Exception during image packet detection: " + e.getMessage());
        }

        // --- 2. BIT LOSS & ID LOGGING ---

        int messageID = -1;
        String sigName = "Unknown";
        if (uncoded.length() <= 32) {
            try {
                messageID = Integer.parseInt(uncoded, 2);
                sigName = (Constants.mmap != null && Constants.mmap.containsKey(messageID)) ? Constants.mmap.get(messageID) : "Unknown";
            } catch (Exception e) {
            }
        } else {
            sigName = "Data Payload (" + uncoded.length() + " bits)";
        }

        if (MainActivity.activityInstance != null) {
            String displayBits = coded.length() > 64 ? coded.substring(0, 61) + "..." : coded;
            MainActivity.activityInstance.logPerf("BOB", "RAW_CODED_BITS", SendChirpAsyncTask.getSyncTag() + " Bits:" + displayBits + " | Len:" + coded.length());
            MainActivity.activityInstance.logPerf("BOB", "DATA_RCV_END", SendChirpAsyncTask.getSyncTag() + " Decoded ID:" + messageID + " (" + sigName + ")");
            MainActivity.activityInstance.logPerf("BOB", "DATA_INFO", SendChirpAsyncTask.getSyncTag() + " Rec_Bits:" + uncoded + " | Rec_Count:" + uncoded.length());
        }

        Utils.log(coded + " => " + uncoded + " => " + sigName);
        return false;
    }

    private static void dumpBytes(byte[] data, String name) {
        if (data == null) return;
        try {
            java.io.File dir = new java.io.File("/storage/emulated/0/Android/data/com.example.root.ffttest2/files/diagnostics");
            if (!dir.exists()) dir.mkdirs();
            java.io.File f = new java.io.File(dir, "rcv_" + name + "_" + System.currentTimeMillis() + ".bin");
            java.io.FileOutputStream fos = new java.io.FileOutputStream(f);
            fos.write(data);
            fos.close();
            android.util.Log.d("Decoder", "Wrote diagnostic file: " + f.getAbsolutePath());
        } catch (Exception e) {
            android.util.Log.d("Decoder", "Failed to write diag: " + e.getMessage());
        }
    }

    private static byte[] bitsToBytes(String bits) {
        if (bits == null || bits.length() < 8) return new byte[0];
        byte[] bytes = new byte[bits.length() / 8];
        for (int i = 0; i < bytes.length; i++) {
            try {
                String byteStr = bits.substring(i * 8, i * 8 + (8));
                bytes[i] = (byte) Integer.parseInt(byteStr, 2);
            } catch (Exception e) {
                bytes[i] = 0;
            }
        }
        return bytes;
    }
}
