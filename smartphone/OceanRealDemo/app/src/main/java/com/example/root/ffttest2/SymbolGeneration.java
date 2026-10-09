package com.example.root.ffttest2;

import static com.example.root.ffttest2.Constants.LOG;

import android.util.Log;

import java.util.Arrays;
import java.util.Random;

public class    SymbolGeneration {
    public static short[] generatePreamble(short[] bits, int[] valid_carrier,
                                           int symreps, boolean preamble, Constants.SignalType sigType) {
        int numDataSyms = 0;
        if (valid_carrier.length > 0) {
            numDataSyms = (int) Math.ceil((double)bits.length/valid_carrier.length);
        }

        int symlen = (Constants.Ns+Constants.Cp)*symreps + Constants.Gi;

        int siglen = symlen*numDataSyms;
        if (preamble) {
            siglen += PreambleGen.preamble_s().length + Constants.ChirpGap;
        }
        short[] txsig = new short[siglen];

        int counter = 0;
        if (preamble) {
            // add preamble
            short[] preamble_sig = PreambleGen.preamble_s();
            for (Short s : preamble_sig) {
                txsig[counter++] = s;
            }
            counter += Constants.ChirpGap;
        }

        short[][] bit_list = new short[numDataSyms][valid_carrier.length];
        int bit_counter = 0;
        for (int i = 0; i < numDataSyms; i++) {
            int endpoint = bit_counter + valid_carrier.length-1;
            if (bit_counter + valid_carrier.length-1 > bits.length-1) {
                endpoint = bits.length-1;
            }
            // segment data bits to add to symbol
            short[] bits_seg = Utils.segment(bits,bit_counter,endpoint);
            if (i > 0) {
                // differential encoding
                bits_seg = transform_bits(bit_list[i-1], bits_seg);
            }
            bit_list[i] = bits_seg;
            // modulate bits into OFDM symbol
            short[] symbol = generate_helper(
                    bits_seg,
                    valid_carrier,
                    symreps,
                    sigType);
            bit_counter += valid_carrier.length;

            for (Short s : symbol) {
                txsig[counter++] = s;
            }
        }
        return txsig;
    }

    public static int[] binFillOrder(int[] valid_carrier, int totalBits) {
        int numrounds = 0;
        int data_carriers_per_symbol = valid_carrier.length;
        if (Constants.USE_PILOTS) {
            int pilots_per_sym = (int) Math.ceil((double) valid_carrier.length / Constants.PILOT_SPACING);
            data_carriers_per_symbol = valid_carrier.length - pilots_per_sym;
        }

        short[] bits = new short[totalBits];

        int bit_counter = 0;
        if (data_carriers_per_symbol > 0) {
            numrounds = (int) Math.ceil((double)totalBits/data_carriers_per_symbol);
        }
        int[] out = new int[numrounds+1];
        out[0]=numrounds;
        for (int i = 0; i < numrounds; i++) {
            boolean oneMoreBin = i < totalBits % numrounds;

            int endpoint = (int) (bit_counter + Math.floor(totalBits / (double)numrounds));
            if (!oneMoreBin) {
                endpoint -= 1;
            }

            short[] bits_seg = Utils.segment(bits, bit_counter, endpoint);
            out[i+1]=bits_seg.length;
            bit_counter += bits_seg.length;
        }
        return out;
    }

    public static int[] binFillOrder(int[] valid_carrier) {
        // Legacy support for fixed length signals
        String temp = "";
        for (int i = 0; i < Constants.maxbits; i++) {
            temp+="0";
        }
        int maxcodedbits = Constants.maxbits;
        if (Constants.CODING) {
            maxcodedbits = Utils.encode(temp, Constants.cc[0],Constants.cc[1],Constants.cc[2]).length();
        }
        return binFillOrder(valid_carrier, maxcodedbits);
    }

    public static short[] generateDataSymbols(short[] bits, int[] valid_carrier,
                                              int symreps, boolean preamble, Constants.SignalType sigType,
                                              int m_attempt) {
        int numrounds = 0;
        int data_per_sym = valid_carrier.length;
        if (valid_carrier.length > 0) {
            if (Constants.USE_PILOTS) {
                int pilots_per_sym = (int) Math.ceil((double) valid_carrier.length / Constants.PILOT_SPACING);
                data_per_sym = valid_carrier.length - pilots_per_sym;
                // Calculate numrounds based on reduced data capacity
                numrounds = (int) Math.ceil((double) bits.length / (double) data_per_sym);
            } else {
                numrounds = (int) Math.ceil((double) bits.length / (double) valid_carrier.length);
            }
        }
        Log.e("sym",bits.length+","+valid_carrier.length+","+numrounds+","+Constants.Ns+","+Constants.subcarrier_number_default);

        int symlen = (Constants.Ns+Constants.Cp)*symreps + Constants.Gi;

        int siglen = symlen*(numrounds+1);
        if (preamble) {
            siglen += PreambleGen.preamble_s().length + Constants.ChirpGap;
        }
        short[] txsig = new short[siglen];

        int counter = 0;
        if (preamble) {
            // add preamble
            short[] preamble_sig = PreambleGen.preamble_s();
            for (Short s : preamble_sig) {
                txsig[counter++] = s;
            }
            counter += Constants.ChirpGap;
        }

        // add training symbol
        short[][] bit_list = new short[numrounds+1][valid_carrier.length];

        // Safe training bits generation: Wrap around if valid_carrier is longer than pn60_bits
        short[] training_bits = new short[valid_carrier.length];
        for (int i = 0; i < valid_carrier.length; i++) {
            training_bits[i] = Constants.pn60_bits[i % Constants.pn60_bits.length];
        }

        short[] symbol = generate_helper(
                training_bits,
                valid_carrier,
                symreps,
                sigType);
        for (Short s : symbol) {
            txsig[counter++] = s;
        }
        bit_list[0] = training_bits;

        int bit_counter = 0;
        Log.e("symbol", sigType.toString());
        Log.e("symbol", "# bits "+bits.length);
        Log.e("symbol", "# carriers "+valid_carrier.length);
        Log.e("symbol", "# symbols "+numrounds);

        String bitsWithPadding = "";
        String bitsWithoutPadding = "";
        String numberOfDataBits = "";

        for (int i = 0; i < numrounds; i++) {
            short[] bits_seg;
            if (Constants.USE_PILOTS) {
                int endpoint = Math.min(bit_counter + data_per_sym, bits.length);
                bits_seg = Utils.segment(bits, bit_counter, endpoint - 1);
            } else {
                boolean oneMoreBin = i < bits.length % numrounds;
                int endpoint = (int) (bit_counter + Math.floor(bits.length / numrounds));
                if (!oneMoreBin) {
                    endpoint -= 1;
                }
                bits_seg = Utils.segment(bits, bit_counter, endpoint);
            }
            
            numberOfDataBits += bits_seg.length+", ";
            bitsWithoutPadding += Utils.trim(Arrays.toString(bits_seg))+", ";

            // Pad data segment to data_per_sym length (fixed for reproducible shuffle)
            short[] data_bits = new short[data_per_sym];
            for (int j = 0; j < data_per_sym; j++) {
                if (j < bits_seg.length) {
                    data_bits[j] = bits_seg[j];
                } else {
                    data_bits[j] = 0; // Zero-pad (deterministic padding for correct unshuffle)
                }
            }

            // FIXED: Shuffle only data bits (same length as what receiver will unshuffle)
            if (Constants.INTERLEAVE) {
                shuffleArray(data_bits, i);
            }

            // Insert data bits and pilots into carrier array
            short[] tx_bits = new short[valid_carrier.length];
            int data_idx = 0;
            for (int j = 0; j < valid_carrier.length; j++) {
                if (Constants.USE_PILOTS && (j % Constants.PILOT_SPACING == 0)) {
                    tx_bits[j] = 0; // Pilot (0-phase reference)
                } else {
                    tx_bits[j] = data_idx < data_per_sym ? data_bits[data_idx++] : 0;
                }
            }

            bitsWithPadding += Utils.trim(Arrays.toString(tx_bits))+", ";

            if (Constants.DIFFERENTIAL) {
                tx_bits = transform_bits(bit_list[i], tx_bits);
                for (int j = 0; j < tx_bits.length; j++) {
                    bit_list[i+1][j] = tx_bits[j];
                }
            }

            symbol = generate_helper(
                    tx_bits,
                    valid_carrier,
                    symreps,
                    sigType);
            bit_counter += bits_seg.length;

            for (Short s : symbol) {
                txsig[counter++] = s;
            }
        }

        FileOperations.writetofile(MainActivity.av, Utils.trim_end(bitsWithPadding),
                Utils.genName(Constants.SignalType.BitsAdapt_Padding, m_attempt) + ".txt");
        FileOperations.writetofile(MainActivity.av, Utils.trim_end(bitsWithoutPadding),
                Utils.genName(Constants.SignalType.BitsAdapt, m_attempt) + ".txt");
        FileOperations.writetofile(MainActivity.av, Utils.trim_end(numberOfDataBits),
                Utils.genName(Constants.SignalType.Bit_Fill_Adapt, m_attempt) + ".txt");

        return txsig;
    }

    static void shuffleArray(short[] ar, int seed) {
        Random rnd = new Random(seed);
        for (int i = ar.length - 1; i > 0; i--) {
            int index = rnd.nextInt(i + 1);
            short a = ar[index];
            ar[index] = ar[i];
            ar[i] = a;
        }
    }

    static short[] unshuffle(short[] ar, int seed) {
        short[] tempArray = new short[ar.length];
        for (int i = 0; i < tempArray.length; i++) {
            tempArray[i] = (short)i;
        }
        shuffleArray(tempArray,seed);

        short[] out = new short[ar.length];
        for (int i = 0; i < ar.length; i++) {
            int index = tempArray[i];
            out[index] = ar[i];
        }
        return out;
    }

    public static short[] getTrainingSymbol(int[] valid_carrier) {
        // FIXED: Use wrap-around to match generateDataSymbols (which uses i % pn60_bits.length)
        short[] training_bits = new short[valid_carrier.length];
        for (int i = 0; i < valid_carrier.length; i++) {
            training_bits[i] = Constants.pn60_bits[i % Constants.pn60_bits.length];
        }
        short[] symbol = generate_helper(
                training_bits,
                valid_carrier,
                Constants.data_symreps,
                Constants.SignalType.DataAdapt);
        return symbol;
    }

    public static short[] transform_bits(short[] last_bits, short[] bits) {
        short[] newbits= new short[bits.length];
        for (int i = 0; i < bits.length; i++) {
            if (last_bits[i] != bits[i]) {
                newbits[i] = 1;
            }
        }
        return newbits;
    }

    public static short[] mod(int bound1, int bound2, int[] valid_carrier, short[] bits, int subnum, Constants.SignalType sigType) {
        double[][] mod = Modulation.pskmod(bits);
        if (bits.length < subnum) {
            bound2 = bound1+bits.length-1;
        }

        double[][] sig = new double[2][Constants.Ns];
        int counter=0;
        for (int i = bound1; i <= bound2; i++) {
            if (contains(valid_carrier, i)) {
                sig[0][i] = mod[0][counter];
                sig[1][i] = mod[1][counter++];
            }
        }

        double[][] symbol_complex = Utils.ifftnative2(sig);

        short[] symbol = new short[symbol_complex[0].length];
        double divval=(bound2-bound1)+1;
        if (sigType.equals(Constants.SignalType.Sounding)) {
            divval = divval/2;
        }
        for (int i = 0; i < symbol.length; i++) {
            symbol[i] = (short)((symbol_complex[0][i]/(double)divval)*32767.0);
        }

        return symbol;
    }

    // generate one symbol
    public static short[] generate_helper(short[] bits, int[] valid_carrier, int symreps, Constants.SignalType sigType) {
        long tStart = android.os.SystemClock.elapsedRealtime();
        int bound1=0;
        int bound2=0;
        int subnum=0;
        if (sigType.equals(Constants.SignalType.Sounding)) {
            bound1 = Constants.nbin1_default;
            bound2 = Constants.nbin2_default;
            subnum=Constants.subcarrier_number_chanest;
        }
        else if (sigType.equals(Constants.SignalType.DataAdapt)||
                sigType.equals(Constants.SignalType.DataFull_1000_4000)||
                sigType.equals(Constants.SignalType.DataFull_1000_2500)||
                sigType.equals(Constants.SignalType.DataFull_1000_1500)) {
            bound1 = valid_carrier[0];
            bound2 = valid_carrier[valid_carrier.length-1];
            subnum = bound2-bound1+1;
        }

        short[] symbol = mod(bound1, bound2, valid_carrier, bits, subnum, sigType);
        short[] flipped_symbol=null;
        if(Constants.FLIP_SYMBOL) {flipped_symbol = mod(bound1, bound2, valid_carrier, Utils.flip(bits), subnum, sigType);}

        int datacounter = 0;
        short[] out = null;

        if (sigType.equals(Constants.SignalType.DataAdapt)||
                sigType.equals(Constants.SignalType.DataFull_1000_4000)||
                sigType.equals(Constants.SignalType.DataFull_1000_2500)||
                sigType.equals(Constants.SignalType.DataFull_1000_1500)) {
            int long_cp = Constants.Cp * symreps;
            short[] cp = new short[long_cp];
            for (int i = 0; i < long_cp; i++) {
                cp[i] = symbol[(symbol.length - long_cp - 1) + i];
            }

            out = new short[symbol.length*symreps + long_cp + Constants.Gi];

            for (int j = 0; j < cp.length; j++) {
                out[datacounter++] = cp[j];
            }
            for (int i = 0; i < symreps; i++) {
                for (int j = 0; j < symbol.length; j++) {
                    out[datacounter++] = symbol[j];
                }
            }
        }
        else if (sigType.equals(Constants.SignalType.Sounding)) {
            int long_cp = Constants.Cp;
            short[] cp = new short[long_cp];
            for (int i = 0; i < long_cp; i++) {
                cp[i] = symbol[(symbol.length - long_cp - 1) + i];
            }

            out = new short[(symbol.length+long_cp)*symreps + Constants.Gi];

            for (int i = 0; i < symreps; i++) {
                for (int j = 0; j < cp.length; j++) {
                    out[datacounter++] = cp[j];
                }
                for (int j = 0; j < symbol.length; j++) {
                    out[datacounter++] = symbol[j];
                }
            }
        }

        long tEnd = android.os.SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("ALICE", "ENCODE_LATENCY", "Modulation:" + (tEnd - tStart) + "ms | Type:" + sigType);
        }

        return out;
    }

    public static boolean contains(int[] data, int k) {
        for (Integer i : data) {
            if (k==i) {
                return true;
            }
        }
        return false;
    }

    public static short[] getPacketBits(com.example.root.ffttest2.transport.ImagePacket packet) {
        if (packet == null) return new short[0];
        byte[] data = packet.toBytes();
        short[] bits = new short[data.length * 8];
        for (int i = 0; i < data.length; i++) {
            for (int j = 7; j >= 0; j--) {
                bits[i * 8 + (7 - j)] = (short) ((data[i] >> j) & 1);
            }
        }
        return bits;
    }

    public static short[] getCodedBits() {
        // ... (existing implementation)
        long tStart = android.os.SystemClock.elapsedRealtime();
        String uncoded = Utils.pad2(Integer.toBinaryString(Constants.messageID));
        String coded = "";
        if (Constants.CODING) {
            coded = Utils.encode(uncoded, Constants.cc[0],Constants.cc[1],Constants.cc[2]);
        }
        else {
            coded = uncoded;
        }

        long tEnd = android.os.SystemClock.elapsedRealtime();
        if (MainActivity.activityInstance != null) {
            MainActivity.activityInstance.logPerf("ALICE", "ENCODE_LATENCY", "FEC_Encoding:" + (tEnd - tStart) + "ms");
        }

        Utils.log(uncoded +"=>"+coded+"=>"+Constants.mmap.get(Constants.messageID));
        return Utils.convert(coded);
    }
}
