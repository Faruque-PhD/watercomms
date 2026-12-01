package com.example.root.ffttest2.transport;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Splits a Bitmap into ImagePackets for transmission.
 */
public class ImagePacketizer {
    public static final int DEFAULT_PAYLOAD_SIZE = 32;
    public static final int JPEG_QUALITY = 10; // Fast preset for low-rate channels
    public static final int RESIZE_LIMIT = 32; // Fast preset resolution

    /**
     * Compresses the bitmap and splits it into packets.
     */
    public static List<ImagePacket> packetize(Bitmap bitmap, int imageId, int payloadSize) {
        return packetize(bitmap, imageId, payloadSize, false);
    }

    /**
     * Compresses the bitmap and splits it into packets.
     * When {@code padPayloads} is true, every packet is emitted with the same payload size.
     * This is required by the acoustic path because Bob must know the packet length before decode.
     */
    public static List<ImagePacket> packetize(Bitmap bitmap, int imageId, int payloadSize, boolean padPayloads) {
        return packetize(bitmap, imageId, payloadSize, padPayloads, RESIZE_LIMIT, JPEG_QUALITY);
    }

    /**
     * Compresses the bitmap using the selected quality preset and splits it into packets.
     * Higher {@code resizeLimit} and {@code compressionQuality} values improve image quality
     * at the cost of more packets and a longer transfer.
     */
    public static List<ImagePacket> packetize(Bitmap bitmap, int imageId, int payloadSize,
                                               boolean padPayloads, int resizeLimit, int compressionQuality) {
        int limit = Math.max(1, resizeLimit);
        int quality = Math.max(0, Math.min(100, compressionQuality));

        // Step 0: Resize for transmission efficiency while preserving aspect ratio.
        int width = bitmap.getWidth();
        int height = bitmap.getHeight();
        if (width > limit || height > limit) {
            float scale = Math.min((float) limit / width, (float) limit / height);
            bitmap = Bitmap.createScaledBitmap(bitmap, Math.round(width * scale), Math.round(height * scale), true);
        }

        // Step 1: Compress to WebP (preserving color)
        ByteArrayOutputStream stream = new ByteArrayOutputStream();
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            bitmap.compress(Bitmap.CompressFormat.WEBP_LOSSY, quality, stream);
        } else if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.ICE_CREAM_SANDWICH) {
            // Fallback for older but still modern versions
            bitmap.compress(Bitmap.CompressFormat.WEBP, quality, stream);
        } else {
            bitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream);
        }
        byte[] imageData = stream.toByteArray();

        // Step 2: Fragment the data
        List<ImagePacket> packets = new ArrayList<>();
        int totalPackets = (int) Math.ceil((double) imageData.length / payloadSize);

        for (int i = 0; i < totalPackets; i++) {
            int start = i * payloadSize;
            int end = Math.min(start + payloadSize, imageData.length);
            int currentChunkSize = end - start;
            int emittedChunkSize = padPayloads ? payloadSize : currentChunkSize;
            byte[] chunk = new byte[emittedChunkSize];
            System.arraycopy(imageData, start, chunk, 0, currentChunkSize);

            ImagePacket packet = new ImagePacket(
                (byte) 0, // Data type
                imageId,
                i,
                totalPackets,
                chunk
            );
            packets.add(packet);
        }

        return packets;
    }

    /**
     * Convenience method with default payload size.
     */
    public static List<ImagePacket> packetize(Bitmap bitmap, int imageId) {
        return packetize(bitmap, imageId, DEFAULT_PAYLOAD_SIZE);
    }
}
