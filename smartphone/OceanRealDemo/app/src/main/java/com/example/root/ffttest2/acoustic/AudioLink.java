package com.example.root.ffttest2.acoustic;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Process;

import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;

/** Connects the CSS modem to the speaker and microphone. Adapted from AquaRelay. */
public final class AudioLink {
    private static final String TAG = "FastAcousticAudio";
    private static final int SAMPLE_RATE = 48000;
    private static final int LEAD = SAMPLE_RATE / 4;
    private static final int TAIL = SAMPLE_RATE / 20;
    private static final int WAKE = (int) Math.round(Modulator.WAKE_SECONDS * SAMPLE_RATE);
    private static final int WAKE_GAP = (int) Math.round(Modulator.WAKE_GAP_SECONDS * SAMPLE_RATE);
    private static final long WAKE_AFTER_NS = 1500000000L;

    public interface Listener {
        void onFrame(Receiver.Frame frame, int modeIndex);
        void onError(String message);
        void onLevel(double peak);
    }

    private final Context context;
    private final PhyConfig[] modes;
    private final Modulator[] modulators;
    private final Receiver[] receivers;
    private final Listener listener;
    private final LinkedBlockingQueue<short[]> pending = new LinkedBlockingQueue<>();

    private volatile boolean listening;
    private Thread recordThread;
    private Thread dspThread;
    private AudioTrack keepAlive;
    private volatile long lastSoundEndNs;
    private long wakeSeed;

    public AudioLink(Context context, PhyConfig[] modes, Listener listener) {
        for (PhyConfig c : modes) {
            if (c.sampleRate != SAMPLE_RATE) throw new IllegalArgumentException("48 kHz only");
        }
        this.context = context.getApplicationContext();
        this.modes = modes.clone();
        this.modulators = new Modulator[modes.length];
        this.receivers = new Receiver[modes.length];
        for (int i = 0; i < modes.length; i++) {
            modulators[i] = new Modulator(modes[i]);
            receivers[i] = new Receiver(modes[i]);
        }
        this.listener = listener;
    }

    public boolean isListening() { return listening; }
    public boolean anyBusy() {
        for (Receiver r : receivers) if (r.busy()) return true;
        return false;
    }

    public synchronized void startListening() {
        if (listening) return;
        listening = true;
        pending.clear();
        for (Receiver r : receivers) r.reset();
        startKeepAlive();
        recordThread = new Thread(new Runnable() {
            @Override public void run() { recordLoop(); }
        }, "fast-acoustic-rx");
        dspThread = new Thread(new Runnable() {
            @Override public void run() { decodeLoop(); }
        }, "fast-acoustic-dsp");
        recordThread.start();
        dspThread.start();
    }

    public synchronized void stopListening() {
        listening = false;
        for (Thread t : new Thread[]{recordThread, dspThread}) {
            if (t == null) continue;
            try { t.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        recordThread = null;
        dspThread = null;
        pending.clear();
        stopKeepAlive();
    }

    private void decodeLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        while (listening) {
            short[] chunk;
            try {
                chunk = pending.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                break;
            }
            if (chunk == null) continue;
            try {
                for (int i = 0; i < receivers.length; i++) {
                    List<Receiver.Frame> frames = receivers[i].feed(chunk);
                    for (Receiver.Frame f : frames) listener.onFrame(f, i);
                }
            } catch (RuntimeException e) {
                listener.onError("Decoder: " + e);
            }
        }
    }

    private int pickSource() {
        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        String unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED);
        if ("true".equals(unprocessed)) return MediaRecorder.AudioSource.UNPROCESSED;
        return MediaRecorder.AudioSource.VOICE_RECOGNITION;
    }

    private void recordLoop() {
        int minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) {
            listening = false;
            listener.onError("This phone cannot record at 48 kHz mono");
            return;
        }
        AudioRecord rec = null;
        try {
            rec = new AudioRecord(pickSource(), SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf, SAMPLE_RATE * 2 * 4));
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                listener.onError("Microphone could not be opened");
                return;
            }
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            rec.startRecording();
            while (listening) {
                short[] chunk = new short[SAMPLE_RATE / 10];
                int n = rec.read(chunk, 0, chunk.length);
                if (n < 0) {
                    listener.onError("Microphone read failed (" + n + ")");
                    break;
                }
                if (n == 0) continue;
                int peak = 0;
                for (int i = 0; i < n; i++) peak = Math.max(peak, Math.abs(chunk[i]));
                listener.onLevel(peak / 32768.0);
                pending.offer(n == chunk.length ? chunk : java.util.Arrays.copyOf(chunk, n));
            }
        } catch (RuntimeException e) {
            listener.onError("Microphone: " + e);
        } finally {
            listening = false;
            if (rec != null) {
                try { rec.stop(); } catch (IllegalStateException ignored) { }
                rec.release();
            }
        }
    }

    /** Keep the speaker amplifier awake so short control frames are not clipped. */
    public synchronized void startKeepAlive() {
        if (keepAlive != null) return;
        int n = SAMPLE_RATE;
        short[] pcm = new short[n];
        java.util.Random rnd = new java.util.Random(1);
        for (int i = 0; i < n; i++) pcm[i] = (short) (rnd.nextInt(3) - 1);
        try {
            AudioTrack t = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build())
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(2 * n)
                    .build();
            t.write(pcm, 0, n);
            t.setLoopPoints(0, n, -1);
            t.play();
            keepAlive = t;
        } catch (RuntimeException e) {
            listener.onError("Audio keep-alive failed: " + e.getMessage());
        }
    }

    public synchronized void stopKeepAlive() {
        if (keepAlive == null) return;
        try { keepAlive.stop(); } catch (IllegalStateException ignored) { }
        keepAlive.release();
        keepAlive = null;
    }

    /** Play one frame through the speaker in the selected mode. Blocks until it has finished. */
    public void send(byte[] payload, int mode) {
        if (payload.length < 1 || payload.length > PhyConfig.MAX_PAYLOAD)
            throw new IllegalArgumentException("payload length " + payload.length);
        short[] frame = modulators[mode].modulate(payload);
        boolean wake = lastSoundEndNs == 0 || System.nanoTime() - lastSoundEndNs > WAKE_AFTER_NS;
        int lead = wake ? WAKE + WAKE_GAP : LEAD;
        short[] pcm = new short[lead + frame.length + TAIL];
        if (wake) {
            short[] w = modulators[mode].wakeUp(wakeSeed++);
            System.arraycopy(w, 0, pcm, 0, Math.min(w.length, WAKE));
        }
        System.arraycopy(frame, 0, pcm, lead, frame.length);

        AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        am.setStreamVolume(AudioManager.STREAM_MUSIC,
                am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0);

        int minBuf = AudioTrack.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(Math.max(minBuf, 2 * SAMPLE_RATE))
                .build();

        int oldPriority = Process.getThreadPriority(Process.myTid());
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        try {
            int written = Math.max(0, track.write(pcm, 0, pcm.length, AudioTrack.WRITE_NON_BLOCKING));
            long started = System.currentTimeMillis();
            track.play();
            long writeDeadline = started + 1000L * pcm.length / SAMPLE_RATE + 2000;
            while (written < pcm.length && System.currentTimeMillis() < writeDeadline) {
                int n = track.write(pcm, written, pcm.length - written, AudioTrack.WRITE_NON_BLOCKING);
                if (n < 0) break;
                written += n;
                if (n == 0) {
                    try { Thread.sleep(5); } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            int underruns = track.getUnderrunCount();
            track.stop();
            long deadline = started + 1000L * pcm.length / SAMPLE_RATE + 250;
            int last = 0;
            while (System.currentTimeMillis() < deadline) {
                int head = track.getPlaybackHeadPosition();
                if (head >= written || head < last) break;
                last = head;
                try { Thread.sleep(10); } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (underruns > 0) listener.onError("Speaker underran " + underruns + " time(s)");
        } finally {
            lastSoundEndNs = System.nanoTime();
            Process.setThreadPriority(oldPriority);
            track.release();
        }
    }

    public double airSeconds(int payloadLen, int mode) {
        return modes[mode].frameSeconds(payloadLen)
                + (Math.max(LEAD, WAKE + WAKE_GAP) + TAIL) / (double) SAMPLE_RATE;
    }
}
