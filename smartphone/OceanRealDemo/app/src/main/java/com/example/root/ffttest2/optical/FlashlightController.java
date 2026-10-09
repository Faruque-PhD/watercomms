package com.example.root.ffttest2.optical;

import android.content.Context;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

/**
 * Controls the phone's flashlight for OOK (On-Off Keying) transmission.
 */
public class FlashlightController {
    // Bit duration now comes from shared constants for consistency.
    // Faster rate: default 30 ms (≈33 Hz) – can be tuned via OpticalConstants.
    // No longer a hard‑coded value.
    // (If you need a different speed, adjust OpticalConstants.BIT_DURATION_MS.)
    // Note: PREAMBLE and STOP durations are also taken from constants.
    private final Context context;
    private final CameraManager cameraManager;
    private final String cameraId;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean isTransmitting = false;

    public FlashlightController(Context context) {
        this.context = context;
        this.cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        String id = null;
        try {
            id = cameraManager.getCameraIdList()[0]; // Usually the back camera
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
        this.cameraId = id;
    }

    /**
     * Transmits a byte array using the flashlight.
     */
    public void transmit(byte[] data, Runnable onComplete) {
        if (isTransmitting) return;
        isTransmitting = true;

        new Thread(() -> {
            // Preamble (HIGH) – duration taken from constants.
            setFlashlight(true);
            sleep(OpticalConstants.PREAMBLE_MIN_MS);
            setFlashlight(false);
            sleep(200); // Guard interval between preamble and payload

            for (byte b : data) {
                if (!isTransmitting) break;
                int encoded = FourB5B.encode(b);
                for (int i = 9; i >= 0; i--) {
                    if (!isTransmitting) break;
                    boolean bit = ((encoded >> i) & 1) == 1;
                    setFlashlight(bit);
                    sleep(OpticalConstants.BIT_DURATION_MS);
                }
            }

            setFlashlight(false);
            // STOP signal – duration taken from constants.
            sleep(OpticalConstants.STOP_MIN_MS);
            isTransmitting = false;
            if (onComplete != null) {
                handler.post(onComplete);
            }
        }).start();
    }

    public void setFlashlight(boolean on) {
        if (cameraId == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                cameraManager.setTorchMode(cameraId, on);
            }
        } catch (CameraAccessException e) {
            e.printStackTrace();
        }
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            e.printStackTrace();
        }
    }
}
