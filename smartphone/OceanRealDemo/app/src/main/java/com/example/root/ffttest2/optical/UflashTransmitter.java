package com.example.root.ffttest2.optical;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Process;
import android.util.Log;

import java.util.concurrent.locks.LockSupport;

/** UFlash-style absolute-time OOK flashlight transmitter. */
public final class UflashTransmitter {
    private static final String TAG = "UflashTx";

    public interface ProgressListener {
        void onProgress(int done, int total);
    }

    private final CameraManager cameraManager;
    private volatile boolean cancel;

    public UflashTransmitter(Context context) {
        this.cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
    }

    public void cancel() { cancel = true; }

    @SuppressLint("MissingPermission")
    public long transmit(int[] bits, long slotMs, ProgressListener progress) {
        cancel = false;
        String id = flashCameraId();
        if (id == null) {
            Log.e(TAG, "No back camera with flash found");
            return 0L;
        }
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        long startNs = System.nanoTime() + 100000000L;
        long estMs = bits.length * slotMs;
        Log.i(TAG, "TX: " + bits.length + " slots @ " + slotMs + "ms, est " + estMs + "ms");

        boolean last = false;
        try {
            for (int i = 0; i < bits.length; i++) {
                if (cancel) break;
                long target = startNs + i * slotMs * 1000000L;
                while (true) {
                    long remaining = target - System.nanoTime();
                    if (remaining <= 0) break;
                    if (remaining > 300000L) LockSupport.parkNanos(remaining - 200000L);
                }
                boolean on = bits[i] == 1;
                if (on != last) {
                    cameraManager.setTorchMode(id, on);
                    last = on;
                }
                if ((i & 15) == 0 && progress != null) progress.onProgress(i, bits.length);
            }
        } catch (CameraAccessException e) {
            Log.e(TAG, "Torch error: " + e.getMessage());
        } finally {
            try { cameraManager.setTorchMode(id, false); } catch (Exception ignored) { }
            if (progress != null) progress.onProgress(bits.length, bits.length);
        }
        long elapsedMs = (System.nanoTime() - startNs) / 1000000L;
        Log.i(TAG, "TX done in " + elapsedMs + "ms (planned " + estMs + "ms)");
        return elapsedMs;
    }

    private String flashCameraId() {
        try {
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
                Boolean flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(flash) && facing != null
                        && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
            }
        } catch (CameraAccessException e) {
            Log.e(TAG, "Cannot list cameras: " + e.getMessage());
        }
        return null;
    }
}
