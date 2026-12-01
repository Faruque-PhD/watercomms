package com.example.root.ffttest2.acoustic;

import android.content.Context;
import android.util.Log;

import com.example.root.ffttest2.transport.ImagePacket;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Direct two-phone acoustic image link.
 *
 * PHY: AquaRelay-style CSS chirps with Hamming(7,4), soft decoding and pilot tracking.
 * MAC: one sender and one receiver, selective repeat in windows of eight packets.
 * Data frames use the fast mode; ACK frames use the robust mode so the sender can hear
 * them while the receiver is close to its own speaker.
 */
public final class FastAcousticLink {
    private static final String TAG = "FastAcousticLink";

    private static final int MODE_FAST = 0;
    private static final int MODE_ROBUST = 1;

    private static final byte ROLE_SENDER = 1;
    private static final byte ROLE_RECEIVER = 2;

    private static final int TYPE_DATA = 1;
    private static final int TYPE_ACK = 2;
    private static final int TYPE_WINDOW_END = 3;
    private static final int TYPE_DONE = 4;

    private static final int HEADER_LEN = 12;
    private static final int WINDOW = 8;
    private static final int MAX_ROUNDS = 3;
    private static final long ACK_TIMEOUT_MS = 5000L;

    public interface Listener {
        void onStatus(String message);
        void onProgress(int done, int total);
        void onPacket(ImagePacket packet);
        void onComplete();
        void onError(String error);
    }

    private final Context context;
    private final AudioLink audio;
    private final Listener listener;
    private final ExecutorService ackExecutor = Executors.newSingleThreadExecutor();
    private final Object ackLock = new Object();

    private volatile boolean running;
    private volatile byte role;
    private Thread sendThread;

    private volatile long ackVersion;
    private volatile int ackBase = -1;
    private volatile int ackCount = -1;
    private volatile byte[] ackBitmap;

    private final BitSet received = new BitSet();
    private volatile int activeImageId = -1;
    private volatile int activeTotal = -1;

    public FastAcousticLink(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        this.audio = new AudioLink(context,
                new PhyConfig[]{PhyConfig.fast(), PhyConfig.robust()},
                new AudioLink.Listener() {
                    @Override
                    public void onFrame(Receiver.Frame frame, int modeIndex) {
                        handleFrame(frame, modeIndex);
                    }

                    @Override
                    public void onError(String message) {
                        if (listener != null) listener.onError(message);
                    }

                    @Override
                    public void onLevel(double peak) {
                        // Kept for future link-quality logging.
                    }
                });
    }

    public void startReceiving() {
        stop();
        running = true;
        role = ROLE_RECEIVER;
        received.clear();
        activeImageId = -1;
        audio.startListening();
        status("ACOUSTIC LISTENING ACTIVE (CSS fast + robust ACK)");
    }

    public boolean isRunning() { return running; }

    public void sendImage(final List<ImagePacket> packets) {
        stop();
        running = true;
        role = ROLE_SENDER;
        final List<ImagePacket> copy = new ArrayList<>(packets);
        sendThread = new Thread(new Runnable() {
            @Override public void run() { transfer(copy); }
        }, "fast-acoustic-tx");
        audio.startListening();
        sendThread.start();
    }

    public synchronized void stop() {
        running = false;
        if (sendThread != null) {
            try { sendThread.join(3000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            sendThread = null;
        }
        audio.stopListening();
        synchronized (ackLock) { ackLock.notifyAll(); }
    }

    private void status(String s) {
        Log.i(TAG, s);
        if (listener != null) listener.onStatus(s);
    }

    private void error(String s) {
        Log.e(TAG, s);
        if (listener != null) listener.onError(s);
    }

    private void handleFrame(Receiver.Frame frame, int modeIndex) {
        if (!running || frame.payload == null || frame.payload.length < HEADER_LEN + 2) return;
        Parsed p = Parsed.parse(frame.payload);
        if (p == null || p.dst != role || p.src == role) return;

        if (p.type == TYPE_DATA && role == ROLE_RECEIVER && modeIndex == MODE_FAST) {
            ImagePacket packet = ImagePacket.fromBytes(p.payload);
            if (packet != null) {
                activeImageId = packet.imageId;
                activeTotal = packet.totalPackets;
                received.set(packet.packetIndex);
                if (listener != null) listener.onPacket(packet);
            }
            return;
        }

        if (p.type == TYPE_WINDOW_END && role == ROLE_RECEIVER && modeIndex == MODE_FAST) {
            final int base = p.seq;
            final int count = Math.max(0, Math.min(p.total, activeTotal - base));
            if (base < 0 || count <= 0) return;
            final int imageId = p.imageId;
            final byte[] bitmap = new byte[(count + 7) / 8];
            for (int i = 0; i < count; i++) {
                if (received.get(base + i)) bitmap[i >> 3] |= (byte) (1 << (i & 7));
            }
            ackExecutor.execute(new Runnable() {
                @Override public void run() {
                    if (!running) return;
                    audio.send(buildFrame(TYPE_ACK, ROLE_RECEIVER, ROLE_SENDER,
                            imageId, base, count, bitmap), MODE_ROBUST);
                }
            });
            return;
        }

        if (p.type == TYPE_ACK && role == ROLE_SENDER && modeIndex == MODE_ROBUST) {
            synchronized (ackLock) {
                ackBase = p.seq;
                ackCount = p.total;
                ackBitmap = p.payload;
                ackVersion++;
                ackLock.notifyAll();
            }
            return;
        }

        if (p.type == TYPE_DONE && role == ROLE_RECEIVER) {
            status("Acoustic transfer complete: " + received.cardinality() + "/" + activeTotal + " packets");
        }
    }

    private void transfer(List<ImagePacket> packets) {
        if (packets.isEmpty()) {
            error("No packets to transmit");
            return;
        }
        int total = packets.size();
        int imageId = packets.get(0).imageId & 0xFFFF;
        status("ACOUSTIC TX: " + total + " packets, fast CSS mode");

        for (int base = 0; base < total && running; base += WINDOW) {
            final int count = Math.min(WINDOW, total - base);
            boolean windowDone = false;
            for (int round = 0; round < MAX_ROUNDS && running && !windowDone; round++) {
                waitQuiet();
                for (int i = 0; i < count && running; i++) {
                    int seq = base + i;
                    byte[] packetBytes = packets.get(seq).toBytes();
                    audio.send(buildFrame(TYPE_DATA, ROLE_SENDER, ROLE_RECEIVER,
                            imageId, seq, total, packetBytes), MODE_FAST);
                }
                audio.send(buildFrame(TYPE_WINDOW_END, ROLE_SENDER, ROLE_RECEIVER,
                        imageId, base, count, new byte[0]), MODE_FAST);

                byte[] bitmap = waitForAck(base, count);
                if (bitmap == null) {
                    status("ACK timeout for packets " + (base + 1) + "-" + (base + count)
                            + "; retry " + (round + 1));
                    continue;
                }
                windowDone = true;
                for (int i = 0; i < count; i++) {
                    if ((bitmap[i >> 3] & (1 << (i & 7))) == 0) {
                        windowDone = false;
                        break;
                    }
                }
            }
            if (!running) break;
            if (!windowDone) error("Gave up on packets " + (base + 1) + "-" + (base + count));
            if (listener != null) listener.onProgress(Math.min(total, base + count), total);
        }

        if (running) {
            waitQuiet();
            audio.send(buildFrame(TYPE_DONE, ROLE_SENDER, ROLE_RECEIVER,
                    imageId, total, total, new byte[0]), MODE_FAST);
            status("ACOUSTIC TX complete");
            if (listener != null) listener.onComplete();
        }
    }

    private void waitQuiet() {
        long deadline = System.currentTimeMillis() + 4000;
        while (running && System.currentTimeMillis() < deadline) {
            if (!audio.anyBusy()) {
                try { Thread.sleep(120); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return;
            }
            try { Thread.sleep(50); } catch (InterruptedException e) { Thread.currentThread().interrupt(); return; }
        }
    }

    private byte[] waitForAck(int base, int count) {
        long deadline = System.currentTimeMillis() + ACK_TIMEOUT_MS;
        long version;
        synchronized (ackLock) {
            version = ackVersion;
        }
        while (running) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0) return null;
            synchronized (ackLock) {
                if (ackVersion != version) {
                    if (ackBase == base && ackCount == count && ackBitmap != null) return ackBitmap;
                    version = ackVersion;
                }
                try { ackLock.wait(remaining); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        return null;
    }

    private static byte[] buildFrame(int type, byte src, byte dst, int imageId,
                                     int seq, int total, byte[] payload) {
        byte[] out = new byte[HEADER_LEN + payload.length + 2];
        out[0] = 'O';
        out[1] = 'R';
        out[2] = (byte) type;
        out[3] = src;
        out[4] = dst;
        out[5] = (byte) ((imageId >> 8) & 0xFF);
        out[6] = (byte) (imageId & 0xFF);
        out[7] = (byte) ((seq >> 8) & 0xFF);
        out[8] = (byte) (seq & 0xFF);
        out[9] = (byte) ((total >> 8) & 0xFF);
        out[10] = (byte) (total & 0xFF);
        out[11] = (byte) payload.length;
        System.arraycopy(payload, 0, out, HEADER_LEN, payload.length);
        int crc = Crc.crc16(out, 0, HEADER_LEN + payload.length);
        out[out.length - 2] = (byte) ((crc >> 8) & 0xFF);
        out[out.length - 1] = (byte) (crc & 0xFF);
        return out;
    }

    private static final class Parsed {
        final int type;
        final byte src;
        final byte dst;
        final int imageId;
        final int seq;
        final int total;
        final byte[] payload;

        Parsed(int type, byte src, byte dst, int imageId, int seq, int total, byte[] payload) {
            this.type = type;
            this.src = src;
            this.dst = dst;
            this.imageId = imageId;
            this.seq = seq;
            this.total = total;
            this.payload = payload;
        }

        static Parsed parse(byte[] data) {
            if (data == null || data.length < HEADER_LEN + 2) return null;
            if (data[0] != 'O' || data[1] != 'R') return null;
            int len = data[11] & 0xFF;
            if (HEADER_LEN + len + 2 != data.length) return null;
            int got = ((data[data.length - 2] & 0xFF) << 8) | (data[data.length - 1] & 0xFF);
            if (Crc.crc16(data, 0, HEADER_LEN + len) != got) return null;
            int imageId = ((data[5] & 0xFF) << 8) | (data[6] & 0xFF);
            int seq = ((data[7] & 0xFF) << 8) | (data[8] & 0xFF);
            int total = ((data[9] & 0xFF) << 8) | (data[10] & 0xFF);
            return new Parsed(data[2] & 0xFF, data[3], data[4], imageId, seq, total,
                    Arrays.copyOfRange(data, HEADER_LEN, HEADER_LEN + len));
        }
    }
}
