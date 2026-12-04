package com.upiiz.dm_jphl_esp32carro;

import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.view.Surface;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Gestiona:
 * 1. Capturas instantáneas (JPEG) guardadas en la Galería (Pictures/ESP32Carro).
 * 2. Grabación robusta de video MP4 (H.264/AVC) en la Galería (Movies/ESP32Carro)
 *    usando Surface.lockCanvas(null) (compatible con todos los codificadores de hardware
 *    Android sin provocar crashes nativos de lockHardwareCanvas), y con respaldo por
 *    ByteBuffer YUV420 si el dispositivo no admite COLOR_FormatSurface.
 */
public class VideoRecorderManager {

    private static final String FOLDER_NAME = "ESP32Carro";
    private static final String MIME_TYPE_AVC = MediaFormat.MIMETYPE_VIDEO_AVC;
    private static final int BIT_RATE = 1_500_000;
    private static final int FRAME_RATE = 15;
    private static final int I_FRAME_INTERVAL = 1;

    public interface MediaCallback {
        void onComplete(boolean success, String message);
    }

    private final Context appContext;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService encoderExecutor = Executors.newSingleThreadExecutor();
    private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);

    private volatile boolean recording = false;
    private MediaCodec encoder;
    private Surface inputSurface;
    private boolean useSurfaceInput = true;
    private MediaMuxer muxer;
    private int trackIndex = -1;
    private boolean muxerStarted = false;
    private File tempVideoFile;
    private int videoWidth = 320;
    private int videoHeight = 240;
    private long recordingStartTimeMs = 0L;
    private long frameIndex = 0L;

    public VideoRecorderManager(Context context) {
        this.appContext = context.getApplicationContext();
    }

    public boolean isRecording() {
        return recording;
    }

    public long getElapsedRecordingMs() {
        if (!recording || recordingStartTimeMs == 0L) return 0L;
        return System.currentTimeMillis() - recordingStartTimeMs;
    }

    /**
     * Guarda una captura instantánea del Bitmap actual en Pictures/ESP32Carro.
     */
    public void savePhotoSnapshot(final Bitmap frameBitmap, final MediaCallback callback) {
        if (frameBitmap == null || frameBitmap.isRecycled()) {
            mainHandler.post(() -> callback.onComplete(false, "No hay cuadro de video disponible para capturar"));
            return;
        }

        final Bitmap copy;
        try {
            copy = frameBitmap.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            mainHandler.post(() -> callback.onComplete(false, "No se pudo copiar el fotograma actual"));
            return;
        }
        if (copy == null) {
            mainHandler.post(() -> callback.onComplete(false, "Fotograma inválido para capturar"));
            return;
        }

        new Thread(() -> {
            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "IMG_ESP32_" + timeStamp + ".jpg";

            ContentResolver resolver = appContext.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Images.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + FOLDER_NAME);
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
            }

            Uri uri = null;
            try {
                uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IOException("No se pudo crear el archivo en MediaStore");
                }
                try (OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null || !copy.compress(Bitmap.CompressFormat.JPEG, 95, out)) {
                        throw new IOException("Error al comprimir imagen JPEG");
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear();
                    values.put(MediaStore.Images.Media.IS_PENDING, 0);
                    resolver.update(uri, values, null, null);
                }
                mainHandler.post(() -> callback.onComplete(true, "Captura guardada en Galería (Pictures/" + FOLDER_NAME + "/" + fileName + ")"));
            } catch (Throwable e) {
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                mainHandler.post(() -> callback.onComplete(false, "Error al guardar captura: " + e.getMessage()));
            } finally {
                copy.recycle();
            }
        }, "Save-Photo-Thread").start();
    }

    /**
     * Inicia la grabación de la transmisión de video en un archivo MP4.
     * Utiliza dimensiones múltiplos de 16 (p. ej. 320x240 o 640x480) requeridas por todos los
     * codificadores H.264 de hardware en Android.
     */
    public void startRecording(final Bitmap firstFrame, final MediaCallback onStartCallback) {
        if (recording) return;

        int rawW = (firstFrame != null && !firstFrame.isRecycled()) ? firstFrame.getWidth() : 320;
        int rawH = (firstFrame != null && !firstFrame.isRecycled()) ? firstFrame.getHeight() : 240;

        // Redondear a múltiplos de 16 (mínimo 320x240) para máxima compatibilidad con H.264 HW encoders
        final int w = Math.max(320, (rawW + 15) & ~15);
        final int h = Math.max(240, (rawH + 15) & ~15);

        final Bitmap initialCopy = (firstFrame != null && !firstFrame.isRecycled())
                ? firstFrame.copy(Bitmap.Config.ARGB_8888, false)
                : null;

        encoderExecutor.execute(() -> {
            try {
                videoWidth = w;
                videoHeight = h;
                frameIndex = 0L;

                tempVideoFile = new File(appContext.getCacheDir(), "esp32_recording_temp.mp4");
                if (tempVideoFile.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    tempVideoFile.delete();
                }

                // Intentar primero con Surface (COLOR_FormatSurface) y lockCanvas(null) por software
                try {
                    MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE_AVC, videoWidth, videoHeight);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                    format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
                    format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
                    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL);

                    encoder = MediaCodec.createEncoderByType(MIME_TYPE_AVC);
                    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    inputSurface = encoder.createInputSurface();
                    encoder.start();
                    useSurfaceInput = true;
                } catch (Throwable surfaceErr) {
                    cleanupEncoder();
                    // Fallback a ByteBuffer YUV420SemiPlanar (NV12)
                    MediaFormat format = MediaFormat.createVideoFormat(MIME_TYPE_AVC, videoWidth, videoHeight);
                    format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                    format.setInteger(MediaFormat.KEY_BIT_RATE, BIT_RATE);
                    format.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
                    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL);

                    encoder = MediaCodec.createEncoderByType(MIME_TYPE_AVC);
                    encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    encoder.start();
                    useSurfaceInput = false;
                }

                muxer = new MediaMuxer(tempVideoFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                trackIndex = -1;
                muxerStarted = false;
                recordingStartTimeMs = System.currentTimeMillis();
                recording = true;

                // Grabar inmediatamente el primer cuadro para asegurar que el archivo nunca quede vacío
                if (initialCopy != null) {
                    encodeSingleBitmapInternal(initialCopy);
                    initialCopy.recycle();
                }

                mainHandler.post(() -> onStartCallback.onComplete(true, "Grabando transmisión de video..."));
            } catch (Throwable e) {
                if (initialCopy != null && !initialCopy.isRecycled()) {
                    initialCopy.recycle();
                }
                cleanupEncoder();
                mainHandler.post(() -> onStartCallback.onComplete(false, "No se pudo iniciar la grabación: " + e.getMessage()));
            }
        });
    }

    /**
     * Agrega un nuevo cuadro recibido del stream MJPEG al video MP4 en curso.
     */
    public void recordFrame(final Bitmap frameBitmap) {
        if (!recording || frameBitmap == null || frameBitmap.isRecycled()) return;

        final Bitmap copy;
        try {
            copy = frameBitmap.copy(Bitmap.Config.ARGB_8888, false);
        } catch (Throwable t) {
            return;
        }
        if (copy == null) return;

        encoderExecutor.execute(() -> {
            try {
                if (!recording || encoder == null) return;
                encodeSingleBitmapInternal(copy);
            } catch (Throwable ignored) {
            } finally {
                if (!copy.isRecycled()) {
                    copy.recycle();
                }
            }
        });
    }

    private void encodeSingleBitmapInternal(Bitmap bitmap) {
        if (!recording || encoder == null) return;

        if (useSurfaceInput && inputSurface != null) {
            drainEncoder(false);
            // IMPORTANTE: Usar lockCanvas(null) en lugar de lockHardwareCanvas().
            // lockHardwareCanvas() en Surfaces de MediaCodec provoca abortos nativos (SIGABRT)
            // en diversas GPUs Android cuando se dibuja fuera del RenderThread de una ventana.
            Canvas canvas = inputSurface.lockCanvas(null);
            if (canvas != null) {
                try {
                    Rect dest = new Rect(0, 0, videoWidth, videoHeight);
                    canvas.drawBitmap(bitmap, null, dest, bitmapPaint);
                } finally {
                    inputSurface.unlockCanvasAndPost(canvas);
                }
            }
            frameIndex++;
            drainEncoder(false);
        } else {
            encodeBitmapByteBuffer(bitmap);
        }
    }

    private void encodeBitmapByteBuffer(Bitmap src) {
        Bitmap scaled = (src.getWidth() == videoWidth && src.getHeight() == videoHeight)
                ? src
                : Bitmap.createScaledBitmap(src, videoWidth, videoHeight, true);

        byte[] nv12 = bitmapToNV12(scaled, videoWidth, videoHeight);
        if (scaled != src) {
            scaled.recycle();
        }

        int inputBufIndex = encoder.dequeueInputBuffer(10_000);
        if (inputBufIndex >= 0) {
            ByteBuffer inputBuffer = encoder.getInputBuffer(inputBufIndex);
            if (inputBuffer != null) {
                inputBuffer.clear();
                int len = Math.min(inputBuffer.remaining(), nv12.length);
                inputBuffer.put(nv12, 0, len);
                long ptsUsec = (frameIndex * 1_000_000L) / FRAME_RATE;
                frameIndex++;
                encoder.queueInputBuffer(inputBufIndex, 0, len, ptsUsec, 0);
            }
        }
        drainEncoder(false);
    }

    private static byte[] bitmapToNV12(Bitmap bitmap, int width, int height) {
        int[] argb = new int[width * height];
        bitmap.getPixels(argb, 0, width, 0, 0, width, height);
        byte[] yuv = new byte[width * height * 3 / 2];

        int yIndex = 0;
        int uvIndex = width * height;
        int index = 0;

        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                int c = argb[index++];
                int r = (c >> 16) & 0xFF;
                int g = (c >> 8) & 0xFF;
                int b = c & 0xFF;

                int y = ((66 * r + 129 * g + 25 * b + 128) >> 8) + 16;
                int u = ((-38 * r - 74 * g + 112 * b + 128) >> 8) + 128;
                int v = ((112 * r - 94 * g - 18 * b + 128) >> 8) + 128;

                yuv[yIndex++] = (byte) Math.max(0, Math.min(255, y));
                if ((j & 1) == 0 && (i & 1) == 0 && uvIndex + 1 < yuv.length) {
                    yuv[uvIndex++] = (byte) Math.max(0, Math.min(255, u));
                    yuv[uvIndex++] = (byte) Math.max(0, Math.min(255, v));
                }
            }
        }
        return yuv;
    }

    /**
     * Finaliza la grabación y exporta el archivo MP4 a la Galería (Movies/ESP32Carro).
     */
    public void stopRecording(final MediaCallback onStopCallback) {
        if (!recording) return;
        recording = false;

        encoderExecutor.execute(() -> {
            try {
                drainEncoder(true);
            } catch (Throwable ignored) {
            } finally {
                cleanupEncoder();
            }

            if (tempVideoFile == null || !tempVideoFile.exists() || tempVideoFile.length() == 0) {
                mainHandler.post(() -> onStopCallback.onComplete(false, "El video grabado está vacío (mantén el video conectado al grabar)"));
                return;
            }

            String timeStamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
            String fileName = "VID_ESP32_" + timeStamp + ".mp4";

            ContentResolver resolver = appContext.getContentResolver();
            ContentValues values = new ContentValues();
            values.put(MediaStore.Video.Media.DISPLAY_NAME, fileName);
            values.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                values.put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/" + FOLDER_NAME);
                values.put(MediaStore.Video.Media.IS_PENDING, 1);
            }

            Uri uri = null;
            try {
                uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
                if (uri == null) {
                    throw new IOException("No se pudo crear entrada de video en MediaStore");
                }
                try (FileInputStream in = new FileInputStream(tempVideoFile);
                     OutputStream out = resolver.openOutputStream(uri)) {
                    if (out == null) {
                        throw new IOException("No se pudo abrir OutputStream de MediaStore");
                    }
                    byte[] buf = new byte[16 * 1024];
                    int len;
                    while ((len = in.read(buf)) > 0) {
                        out.write(buf, 0, len);
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear();
                    values.put(MediaStore.Video.Media.IS_PENDING, 0);
                    resolver.update(uri, values, null, null);
                }
                //noinspection ResultOfMethodCallIgnored
                tempVideoFile.delete();
                mainHandler.post(() -> onStopCallback.onComplete(true, "Video guardado en Galería (Movies/" + FOLDER_NAME + "/" + fileName + ")"));
            } catch (Throwable e) {
                if (uri != null) {
                    try {
                        resolver.delete(uri, null, null);
                    } catch (Throwable ignored) {
                    }
                }
                mainHandler.post(() -> onStopCallback.onComplete(false, "Error al guardar video: " + e.getMessage()));
            }
        });
    }

    private void drainEncoder(boolean endOfStream) {
        if (encoder == null) return;

        if (endOfStream) {
            if (useSurfaceInput && inputSurface != null) {
                encoder.signalEndOfInputStream();
            } else {
                int inIdx = encoder.dequeueInputBuffer(10_000);
                if (inIdx >= 0) {
                    long ptsUsec = (frameIndex * 1_000_000L) / FRAME_RATE;
                    encoder.queueInputBuffer(inIdx, 0, 0, ptsUsec, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                }
            }
        }

        MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
        int spinCount = 0;
        while (true) {
            int status = encoder.dequeueOutputBuffer(bufferInfo, endOfStream ? 10_000 : 0);
            if (status == MediaCodec.INFO_TRY_AGAIN_LATER) {
                if (!endOfStream) break;
                spinCount++;
                if (spinCount > 30) break; // Evitar bloqueo infinito si el encoder ya no tiene más frames
            } else if (status == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (!muxerStarted && muxer != null) {
                    MediaFormat newFormat = encoder.getOutputFormat();
                    trackIndex = muxer.addTrack(newFormat);
                    muxer.start();
                    muxerStarted = true;
                }
            } else if (status >= 0) {
                ByteBuffer encodedData = encoder.getOutputBuffer(status);
                if (encodedData != null) {
                    if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        bufferInfo.size = 0;
                    }
                    if (bufferInfo.size != 0 && muxerStarted && muxer != null) {
                        encodedData.position(bufferInfo.offset);
                        encodedData.limit(bufferInfo.offset + bufferInfo.size);
                        muxer.writeSampleData(trackIndex, encodedData, bufferInfo);
                    }
                }
                encoder.releaseOutputBuffer(status, false);
                if ((bufferInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                    break;
                }
            }
        }
    }

    private void cleanupEncoder() {
        recording = false;
        recordingStartTimeMs = 0L;
        if (encoder != null) {
            try {
                encoder.stop();
            } catch (Throwable ignored) {
            }
            try {
                encoder.release();
            } catch (Throwable ignored) {
            }
            encoder = null;
        }
        if (inputSurface != null) {
            try {
                inputSurface.release();
            } catch (Throwable ignored) {
            }
            inputSurface = null;
        }
        if (muxer != null) {
            try {
                if (muxerStarted) {
                    muxer.stop();
                }
            } catch (Throwable ignored) {
            }
            try {
                muxer.release();
            } catch (Throwable ignored) {
            }
            muxer = null;
        }
        muxerStarted = false;
        trackIndex = -1;
    }
}
