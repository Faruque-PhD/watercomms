package com.example.root.ffttest2;

import android.content.Intent;
import android.graphics.Bitmap;
import android.hardware.camera2.TotalCaptureResult;
import android.net.Uri;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ProgressBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.camera2.interop.Camera2CameraControl;
import androidx.camera.camera2.interop.Camera2Interop;
import androidx.camera.camera2.interop.CaptureRequestOptions;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;

import com.example.root.ffttest2.acoustic.FastAcousticLink;
import com.example.root.ffttest2.optical.FlashlightController;
import com.example.root.ffttest2.optical.FourB5B;
import com.example.root.ffttest2.optical.OpticalDetector;
import com.example.root.ffttest2.optical.UflashCodec;
import com.example.root.ffttest2.optical.UflashReceiver;
import com.example.root.ffttest2.optical.UflashTransmitter;
import com.example.root.ffttest2.transport.ImageAssembler;
import com.example.root.ffttest2.transport.ImagePacket;
import com.example.root.ffttest2.transport.ImagePacketizer;
import com.google.common.util.concurrent.ListenableFuture;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;

public class DashboardActivity extends AppCompatActivity implements ImageAssembler.AssemblyListener {

    private static final int PICK_IMAGE_REQUEST = 1;

    // Direct-transfer payload sizes. Optical packets fill one fixed 952-bit UFlash frame.
    private static final int ACOUSTIC_PAYLOAD_SIZE = 64;
    private static final int OPTICAL_PAYLOAD_SIZE = 108;
    private static final int OPTICAL_PACKET_BYTES = 119;
    private static final long OPTICAL_SLOT_MS = 35L;

    // Image quality presets: Fast 32px/q10, Balanced 48px/q50, High 64px/q60.
    private static final int[] QUALITY_RESOLUTIONS = {32, 48, 64};
    private static final int[] QUALITY_COMPRESSION = {10, 50, 60};
    private static final int DEFAULT_QUALITY_INDEX = 1;

    private ImageView sourceImage, reconstructedImage, channelIcon;
    private TextView statusConsole;
    private Button igniteButton, listenButton, captureButton, cameraToggleButton, stopAllButton;
    private Spinner qualitySpinner;
    private PreviewView alignmentPreview;

    private boolean isAcoustic = true;
    private boolean isListening = false;
    private boolean isCameraActive = false;
    private boolean isTransmitting = false;
    private boolean targetDecodingState = false; // Flag to ensure decoder starts after camera ready
    private Bitmap selectedBitmap;
    
    private FlashlightController flashlightController;
    private ImageAssembler imageAssembler;
    private OpticalDetector opticalDetector;
    private UflashReceiver uflashReceiver;
    private UflashTransmitter uflashTransmitter;
    private FastAcousticLink acousticLink;
    private ImageCapture imageCapture;
    private Camera camera; // Added to hold camera reference for locking

    private ProgressBar circularProgress;

    // Accessibility & Quick Commands
    private final int[] quickCommandIds = {5, 17, 19}; // Okay, Help!, Danger
    private int currentCommandIndex = 0;
    private android.support.v4.media.session.MediaSessionCompat mediaSession;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_dashboard);
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        sourceImage = findViewById(R.id.sourceImage);
        reconstructedImage = findViewById(R.id.reconstructedImage);
        channelIcon = findViewById(R.id.channelIcon);
        statusConsole = findViewById(R.id.statusConsole);
        igniteButton = findViewById(R.id.igniteButton);
        listenButton = findViewById(R.id.listenButton);
        captureButton = findViewById(R.id.captureButton);
        cameraToggleButton = findViewById(R.id.cameraToggleButton);
        stopAllButton = findViewById(R.id.stopAllButton);
        qualitySpinner = findViewById(R.id.qualitySpinner);
        alignmentPreview = findViewById(R.id.alignmentPreview);
        circularProgress = findViewById(R.id.circularProgress);

        ArrayAdapter<CharSequence> qualityAdapter = ArrayAdapter.createFromResource(
                this, R.array.quality_preset_labels, android.R.layout.simple_spinner_item);
        qualityAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        qualitySpinner.setAdapter(qualityAdapter);
        if (savedInstanceState == null) {
            qualitySpinner.setSelection(DEFAULT_QUALITY_INDEX);
        }

        // Core Components
        flashlightController = new FlashlightController(this);
        imageAssembler = new ImageAssembler(this);
        Decoder.setImageAssembler(imageAssembler);
        uflashTransmitter = new UflashTransmitter(this);
        acousticLink = new FastAcousticLink(this, new FastAcousticLink.Listener() {
            @Override public void onStatus(String message) {
                runOnUiThread(() -> statusConsole.setText(message));
            }
            @Override public void onProgress(int done, int total) {
                runOnUiThread(() -> {
                    circularProgress.setVisibility(View.VISIBLE);
                    circularProgress.setMax(total);
                    circularProgress.setProgress(done);
                });
            }
            @Override public void onPacket(ImagePacket packet) {
                runOnUiThread(() -> {
                    statusConsole.setText("Acoustic Packet Rcvd: " + (packet.packetIndex + 1) + "/" + packet.totalPackets);
                    imageAssembler.addPacket(packet);
                });
            }
            @Override public void onComplete() {
                runOnUiThread(() -> {
                    statusConsole.setText("Acoustic Transmission Complete.");
                    circularProgress.setVisibility(View.GONE);
                });
            }
            @Override public void onError(String error) {
                runOnUiThread(() -> statusConsole.setText("Acoustic Error: " + error));
            }
        });
        
        MainActivity.setActivity(this);
        Constants.statusConsole = statusConsole;
        Constants.setup(this);

        setupMediaSession();
        setupListeners();
    }

    private void setupMediaSession() {
        mediaSession = new android.support.v4.media.session.MediaSessionCompat(this, "VLC_Controller");
        mediaSession.setFlags(android.support.v4.media.session.MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS |
                             android.support.v4.media.session.MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);

        mediaSession.setCallback(new android.support.v4.media.session.MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                transmitQuickCommand();
            }

            @Override
            public void onPause() {
                transmitQuickCommand();
            }

            @Override
            public void onSkipToNext() {
                navigateCommand(1);
            }

            @Override
            public void onSkipToPrevious() {
                navigateCommand(-1);
            }
        });

        android.support.v4.media.session.PlaybackStateCompat state = new android.support.v4.media.session.PlaybackStateCompat.Builder()
                .setActions(android.support.v4.media.session.PlaybackStateCompat.ACTION_PLAY |
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_PAUSE |
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_NEXT |
                            android.support.v4.media.session.PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS)
                .setState(android.support.v4.media.session.PlaybackStateCompat.STATE_STOPPED, 0, 1.0f)
                .build();

        mediaSession.setPlaybackState(state);
        mediaSession.setActive(true);
    }

    private void setupListeners() {
        channelIcon.setOnClickListener(v -> toggleChannel());
        sourceImage.setOnClickListener(v -> pickImage());
        igniteButton.setOnClickListener(v -> startTransmission());
        listenButton.setOnClickListener(v -> toggleListen());
        cameraToggleButton.setOnClickListener(v -> toggleCamera());
        captureButton.setOnClickListener(v -> takePhoto());
        stopAllButton.setOnClickListener(v -> stopEverything());
    }

    private void toggleCamera() {
        isCameraActive = !isCameraActive;
        if (isCameraActive) {
            cameraToggleButton.setText("STOP CAMERA");
            cameraToggleButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.RED));
            startCameraPreview();
        } else {
            cameraToggleButton.setText("START CAMERA");
            cameraToggleButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.parseColor("#3a86ff")));
            stopCameraPreview();
        }
    }

    private void stopEverything() {
        isTransmitting = false; // Stop flashlight loops
        isListening = false;
        targetDecodingState = false;
        
        MainActivity.stopMethod(); // Stop legacy acoustic path
        if (acousticLink != null) acousticLink.stop();
        if (uflashTransmitter != null) uflashTransmitter.cancel();
        
        if (opticalDetector != null) {
            opticalDetector.setDecoding(false);
        }
        if (uflashReceiver != null) {
            uflashReceiver.setDecoding(false);
        }

        listenButton.setText(isAcoustic ? "LISTEN" : "START DECODING");
        listenButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(isAcoustic ? android.graphics.Color.parseColor("#ff5d00") : android.graphics.Color.parseColor("#4caf50")));
        statusConsole.setText("System Halted.");
        circularProgress.setVisibility(View.GONE);
    }

    private void toggleListen() {
        if (!isListening) {
            if (isAcoustic) {
                boolean audioPerm = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
                if (!audioPerm) {
                    statusConsole.setText("Error: Audio permission required.");
                    Toast.makeText(this, "Please grant Microphone permission in app settings.", Toast.LENGTH_LONG).show();
                    return;
                }
            } else {
                // Set the decoding state first so camera setup binds the single-stream RX path.
                targetDecodingState = true;
                if (!isCameraActive) {
                    toggleCamera();
                }
            }
        }

        isListening = !isListening;
        if (isListening) {
            listenButton.setText("STOP " + (isAcoustic ? "LISTEN" : "DECODING"));
            listenButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(android.graphics.Color.RED));
            
            if (isAcoustic) {
                Constants.user = Constants.User.Bob;
                acousticLink.startReceiving();
            } else {
                statusConsole.setText("OPTICAL DECODER ACTIVE...");
                targetDecodingState = true;
                if (opticalDetector != null) {
                    opticalDetector.setDecoding(false);
                }
                if (uflashReceiver != null) {
                    uflashReceiver.setDecoding(true);
                }
            }
        } else {
            listenButton.setText(isAcoustic ? "LISTEN" : "START DECODING");
            listenButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(isAcoustic ? android.graphics.Color.parseColor("#ff5d00") : android.graphics.Color.parseColor("#4caf50")));
            statusConsole.setText(isAcoustic ? "Acoustic Listening Stopped." : "Optical Decoding Paused.");
            
            if (isAcoustic) {
                acousticLink.stop();
            } else {
                targetDecodingState = false;
                if (opticalDetector != null) {
                    opticalDetector.setDecoding(false);
                }
                if (uflashReceiver != null) {
                    uflashReceiver.setDecoding(false);
                }
                lockCameraSettings(false);
            }
            circularProgress.setVisibility(View.GONE);
        }
    }

    private void takePhoto() {
        if (imageCapture == null) {
            Toast.makeText(this, "Camera not ready", Toast.LENGTH_SHORT).show();
            return;
        }

        String name = new java.text.SimpleDateFormat("yyyy-MM-dd-HH-mm-ss-SSS", java.util.Locale.US).format(System.currentTimeMillis());
        java.io.File photoFile = new java.io.File(getExternalFilesDir(null), name + ".jpg");

        ImageCapture.OutputFileOptions outputOptions = new ImageCapture.OutputFileOptions.Builder(photoFile).build();

        imageCapture.takePicture(outputOptions, ContextCompat.getMainExecutor(this), new ImageCapture.OnImageSavedCallback() {
            @Override
            public void onImageSaved(ImageCapture.OutputFileResults outputFileResults) {
                Toast.makeText(DashboardActivity.this, "Photo Saved: " + photoFile.getName(), Toast.LENGTH_SHORT).show();
                statusConsole.setText("Photo Saved. Loading into source...");
                
                // Load captured photo as source image
                selectedBitmap = android.graphics.BitmapFactory.decodeFile(photoFile.getAbsolutePath(), new android.graphics.BitmapFactory.Options());
                if (selectedBitmap != null) {
                    runOnUiThread(() -> sourceImage.setImageBitmap(selectedBitmap));
                }
            }

            @Override
            public void onError(ImageCaptureException exception) {
                statusConsole.setText("Capture Error: " + exception.getMessage());
            }
        });
    }

    private void stopCameraPreview() {
        ListenableFuture<ProcessCameraProvider> cameraProviderFuture = ProcessCameraProvider.getInstance(this);
        cameraProviderFuture.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = cameraProviderFuture.get();
                cameraProvider.unbindAll();
            } catch (Exception e) {
                e.printStackTrace();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void toggleChannel() {
        isAcoustic = !isAcoustic;
        channelIcon.setImageResource(isAcoustic ? android.R.drawable.ic_lock_silent_mode_off : android.R.drawable.ic_menu_compass);
        statusConsole.setText("Channel Switched to: " + (isAcoustic ? "ACOUSTIC" : "OPTICAL"));
        
        // Reset Listen Button UI
        listenButton.setText(isAcoustic ? "LISTEN" : "START DECODING");
        listenButton.setBackgroundTintList(android.content.res.ColorStateList.valueOf(isAcoustic ? android.graphics.Color.parseColor("#ff5d00") : android.graphics.Color.parseColor("#4caf50")));
        
        Toast.makeText(this, "Switched to " + (isAcoustic ? "Acoustic" : "Optical"), Toast.LENGTH_SHORT).show();
    }

    private void pickImage() {
        Intent intent = new Intent(Intent.ACTION_PICK, MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
        startActivityForResult(intent, PICK_IMAGE_REQUEST);
    }

    @Override
    public boolean onKeyDown(int keyCode, android.view.KeyEvent event) {
        if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP) {
            navigateCommand(1);
            return true;
        } else if (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN) {
            navigateCommand(-1);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    private void transmitQuickCommand() {
        String commandName = Constants.mmap.get(quickCommandIds[currentCommandIndex]);
        if (isAcoustic) {
            // Summary said Acoustic is different, but we could trigger it here if needed.
            // For now, let's focus on Optical as requested.
            runOnUiThread(() -> statusConsole.setText("Quick Command (Acoustic): " + commandName));
            // Trigger acoustic transmission if implemented
        } else {
            statusConsole.setText("Optical Sending: " + commandName);
            final byte[] commandBytes = commandName.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            new Thread(() -> {
                transmitOpticalPayload(commandBytes);
                runOnUiThread(() -> statusConsole.setText("Optical Transmission Complete."));
            }).start();
        }
    }

    private void navigateCommand(int direction) {
        currentCommandIndex = (currentCommandIndex + direction + quickCommandIds.length) % quickCommandIds.length;
        String commandName = Constants.mmap.get(quickCommandIds[currentCommandIndex]);
        statusConsole.setText("Selected Command: " + commandName);
        
        if (Constants.tts != null) {
            Constants.tts.speak(commandName, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, null);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, @Nullable android.content.Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_IMAGE_REQUEST && resultCode == RESULT_OK && data != null) {
            Uri imageUri = data.getData();
            try {
                selectedBitmap = MediaStore.Images.Media.getBitmap(this.getContentResolver(), imageUri);
                sourceImage.setImageBitmap(selectedBitmap);
                statusConsole.setText("Image Selected. Ready to Ignite.");
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
    }

    private void startTransmission() {
        if (selectedBitmap == null) {
            Toast.makeText(this, "Please select an image first", Toast.LENGTH_SHORT).show();
            return;
        }

        if (isAcoustic) {
            boolean audioPerm = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED;
            if (!audioPerm) {
                statusConsole.setText("Error: Audio permission required.");
                Toast.makeText(this, "Please grant Microphone permission in app settings.", Toast.LENGTH_LONG).show();
                return;
            }
        }

        Constants.user = Constants.User.Alice;
        int qualityIndex = getSelectedQualityIndex();
        int payloadSize = isAcoustic ? ACOUSTIC_PAYLOAD_SIZE : OPTICAL_PAYLOAD_SIZE;
        List<ImagePacket> packets = ImagePacketizer.packetize(
                selectedBitmap,
                (int) System.currentTimeMillis(),
                payloadSize,
                true,
                QUALITY_RESOLUTIONS[qualityIndex],
                QUALITY_COMPRESSION[qualityIndex]);
        
        int estSecondsPerPacket = isAcoustic ? 6 : (int) UflashCodec.frameSlots(
                OPTICAL_PACKET_BYTES * 8, UflashCodec.RATE_SEVEN_EIGHTHS) * 35 / 1000;
        String qualityLabel = getResources().getStringArray(R.array.quality_preset_labels)[qualityIndex];
        statusConsole.setText("Igniting " + qualityLabel + "...\nPackets: " + packets.size() + " (Est: " + (packets.size() * estSecondsPerPacket / 60) + " mins " + (packets.size() * estSecondsPerPacket % 60) + " secs)");
        circularProgress.setVisibility(View.VISIBLE);
        circularProgress.setProgress(0);
        circularProgress.setMax(packets.size());

        if (isAcoustic) {
            Constants.work = true;
            acousticLink.sendImage(packets);
        } else {
            isTransmitting = true;
            // Optical transmission - unbind camera first to free flash resources
            ListenableFuture<ProcessCameraProvider> cameraProviderFuture = ProcessCameraProvider.getInstance(this);
            cameraProviderFuture.addListener(() -> {
                try {
                    ProcessCameraProvider cameraProvider = cameraProviderFuture.get();
                    cameraProvider.unbindAll(); // Crucial for Flashlight access in some devices

                    new Thread(() -> {
                        // Give the OS a moment to fully release camera hardware. Keep this off
                        // the main thread so the UI stays responsive during the 500 ms gap.
                        try { Thread.sleep(500); } catch (InterruptedException e) {}
                        for (int i = 0; i < packets.size() && isTransmitting; i++) {
                            final int idx = i;
                            final byte[] packetData = packets.get(i).toBytes();
                            runOnUiThread(() -> {
                                statusConsole.setText("Optical Sending Pkt: " + (idx+1) + "/" + packets.size());
                                circularProgress.setProgress(idx + 1);
                            });
                            
                            // UFlash-style framed transmit with FEC, RLL and CRC.
                            transmitOpticalPayload(packetData);
                        }
                        isTransmitting = false;
                        runOnUiThread(() -> {
                            statusConsole.setText("Optical Transmission Complete.");
                            circularProgress.setVisibility(View.GONE);
                            startCameraPreview(); // Re-bind for alignment
                        });
                    }).start();
                } catch (Exception e) { 
                    isTransmitting = false;
                    e.printStackTrace(); 
                }
            }, ContextCompat.getMainExecutor(this));
        }
    }

    private int getSelectedQualityIndex() {
        int index = qualitySpinner != null ? qualitySpinner.getSelectedItemPosition() : DEFAULT_QUALITY_INDEX;
        if (index < 0 || index >= QUALITY_RESOLUTIONS.length) {
            return DEFAULT_QUALITY_INDEX;
        }
        return index;
    }

    private void transmitSync(byte[] data) {
        // Legacy OOK path kept only as a fallback reference; the main path uses UFlash framing.
        transmitOpticalPayload(data);
    }

    /** Blocks until one UFlash-framed optical packet has been sent. */
    private void transmitOpticalPayload(byte[] data) {
        byte[] padded = java.util.Arrays.copyOf(data, OPTICAL_PACKET_BYTES);
        int[] payloadBits = UflashCodec.bitsFromBytes(padded, OPTICAL_PACKET_BYTES * 8);
        int[] frame = UflashCodec.buildFrame(payloadBits, UflashCodec.RATE_SEVEN_EIGHTHS);
        uflashTransmitter.transmit(frame, OPTICAL_SLOT_MS, (done, total) -> { });
    }

    @ExperimentalCamera2Interop
    private void startCameraPreview() {
        if (androidx.core.content.ContextCompat.checkSelfPermission(this, android.Manifest.permission.CAMERA) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            statusConsole.setText("Camera Permission Required!");
            return;
        }
        ListenableFuture<ProcessCameraProvider> cameraProviderFuture = ProcessCameraProvider.getInstance(this);
        cameraProviderFuture.addListener(() -> {
            try {
                ProcessCameraProvider cameraProvider = cameraProviderFuture.get();
                
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(alignmentPreview.getSurfaceProvider());

                imageCapture = new ImageCapture.Builder().build();

                uflashReceiver = new UflashReceiver(
                        OPTICAL_PACKET_BYTES * 8,
                        OPTICAL_SLOT_MS,
                        UflashCodec.RATE_SEVEN_EIGHTHS,
                        new UflashReceiver.Listener() {
                            @Override public void onStatus(String status) {
                                runOnUiThread(() -> {
                                    Object tag = statusConsole.getTag();
                                    if (tag instanceof Long && System.currentTimeMillis() < (Long) tag) return;
                                    statusConsole.setText(status);
                                });
                            }
                            @Override public void onDecoded(byte[] bytes) {
                                ImagePacket packet = ImagePacket.fromBytes(bytes);
                                if (packet == null) return;
                                android.util.Log.i("UflashReceiver", "Valid optical packet "
                                        + packet.packetIndex + "/" + packet.totalPackets);
                                runOnUiThread(() -> {
                                    statusConsole.setText("Optical Packet Rcvd: "
                                            + (packet.packetIndex + 1) + "/" + packet.totalPackets);
                                    statusConsole.setTag(System.currentTimeMillis() + 2000);
                                    circularProgress.setVisibility(View.VISIBLE);
                                    circularProgress.setMax(packet.totalPackets);
                                    circularProgress.setProgress(packet.packetIndex + 1);
                                    imageAssembler.addPacket(packet);
                                });
                            }
                        });
                uflashReceiver.setDecoding(targetDecodingState);

                // Match the verified UFlash Camera2 receiver: a 1280x720 YUV stream gives a
                // stable 30 fps rolling-shutter sample cadence. Without an explicit rotation,
                // CameraX selects 1440x1440 here and boundary samples drift into adjacent
                // slots every ~20 bits.
                ImageAnalysis.Builder analysisBuilder = new ImageAnalysis.Builder()
                        .setTargetRotation(android.view.Surface.ROTATION_90)
                        .setTargetResolution(new android.util.Size(1280, 720))
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST);

                // CameraX ImageInfo does not expose CaptureResult in 1.2.3. Capture the sensor's
                // rolling-shutter skew directly so row timestamps match the UFlash reference.
                final UflashReceiver rx = uflashReceiver;
                new Camera2Interop.Extender<>(analysisBuilder).setSessionCaptureCallback(
                        new android.hardware.camera2.CameraCaptureSession.CaptureCallback() {
                            @Override
                            public void onCaptureCompleted(
                                    android.hardware.camera2.CameraCaptureSession session,
                                    android.hardware.camera2.CaptureRequest request,
                                    TotalCaptureResult result) {
                                Long skew = result.get(
                                        android.hardware.camera2.CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
                                if (skew != null && skew > 0) rx.setRollingShutterSkewNs(skew);
                            }
                        });

                ImageAnalysis imageAnalysis = analysisBuilder.build();
                imageAnalysis.setAnalyzer(ContextCompat.getMainExecutor(this), uflashReceiver);

                cameraProvider.unbindAll();
                if (targetDecodingState) {
                    // UFlash RX uses one YUV stream at 30 fps. Preview + capture use cases
                    // reduce this device to ~20 fps and create soft-symbol erasures.
                    camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, imageAnalysis);
                } else {
                    camera = cameraProvider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA,
                            preview, imageAnalysis, imageCapture);
                }
                if (targetDecodingState) lockCameraSettings(true);

            } catch (ExecutionException | InterruptedException e) {
                e.printStackTrace();
            }
        }, ContextCompat.getMainExecutor(this));
    }

    @ExperimentalCamera2Interop
    private void lockCameraSettings(boolean lock) {
        if (camera == null) return;
        
        android.util.Log.d("DashboardActivity", "Setting optical camera controls: " + lock);
        Camera2CameraControl extender = Camera2CameraControl.from(camera.getCameraControl());

        CaptureRequestOptions.Builder builder = new CaptureRequestOptions.Builder()
                .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_LOCK, lock)
                .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AWB_LOCK, lock);

        if (lock) {
            // UFlash reliable baseline: manual 300 us exposure, ISO 100, 30 fps, no processing.
            builder.setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_MODE,
                    android.hardware.camera2.CaptureRequest.CONTROL_MODE_OFF)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE,
                            android.hardware.camera2.CaptureRequest.CONTROL_AE_MODE_OFF)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE,
                            android.hardware.camera2.CaptureRequest.CONTROL_AF_MODE_OFF)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_EXPOSURE_TIME, 300000L)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_SENSITIVITY, 100)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.SENSOR_FRAME_DURATION, 33333333L)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE,
                            android.hardware.camera2.CaptureRequest.NOISE_REDUCTION_MODE_OFF)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.EDGE_MODE,
                            android.hardware.camera2.CaptureRequest.EDGE_MODE_OFF)
                    .setCaptureRequestOption(android.hardware.camera2.CaptureRequest.FLASH_MODE,
                            android.hardware.camera2.CaptureRequest.FLASH_MODE_OFF);
        }

        extender.setCaptureRequestOptions(builder.build());
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopEverything();
    }

    @Override
    protected void onStop() {
        super.onStop();
        stopEverything();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (mediaSession != null) {
            mediaSession.release();
        }
        Decoder.setImageAssembler(null);
    }

    // Assembly Listener Methods
    @Override
    public void onPacketReceived(int current, int total) {
        runOnUiThread(() -> {
            StringBuilder status = new StringBuilder("Receiving: " + current + "/" + total);
            
            // Check for missing packets in the current range
            List<Integer> missing = new ArrayList<>();
            for (int i = 0; i < current; i++) {
                if (imageAssembler.getPacketBuffer().get(i) == null) {
                    missing.add(i + 1);
                }
            }
            if (!missing.isEmpty()) {
                status.append(" (Missing: ").append(missing.size()).append(")");
                android.util.Log.w("DashboardActivity", "Missing Acoustic Packets: " + missing.toString());
            }

            statusConsole.setText(status.toString());
            circularProgress.setVisibility(View.VISIBLE);
            circularProgress.setMax(total);
            circularProgress.setProgress(current);
        });
    }

    @Override
    public void onPartialImageReconstructed(Bitmap bitmap) {
        runOnUiThread(() -> {
            if (bitmap != null) {
                reconstructedImage.setImageBitmap(bitmap);
                statusConsole.setText("Partial Image Reconstructed...");
            }
        });
    }

    @Override
    public void onImageComplete(Bitmap bitmap) {
        runOnUiThread(() -> {
            reconstructedImage.setImageBitmap(bitmap);
            statusConsole.setText("IMAGE RECONSTRUCTION COMPLETE!");
            circularProgress.setVisibility(View.GONE);
            Toast.makeText(this, "Image Received Successfully!", Toast.LENGTH_LONG).show();
        });
    }

    @Override
    public void onImageError(String error) {
        runOnUiThread(() -> statusConsole.setText("Reconstruction Error: " + error));
    }
}
