package com.upiiz.dm_jphl_esp32carro;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Cliente nativo de streaming MJPEG de alto rendimiento para el servidor Wi-Fi del ESP32-CAM.
 * - Ejecuta en su propio hilo dedicado de alta prioridad, completamente aislado de Bluetooth SPP.
 * - NO realiza rotación por software (la cámara OV2640 ya rota 180° por hardware con vflip + hmirror).
 * - Decodifica directamente con BitmapFactory.decodeByteArray() reutilizando buffers en memoria
 *   para evitar pausas de Garbage Collector.
 * - Incluye reconexión automática con espera de 500 ms si el stream se corta momentáneamente.
 */
public class MjpegStreamManager {

    private static final int STREAM_BUFFER_SIZE = 64 * 1024;
    private static final int READ_CHUNK_SIZE = 16 * 1024;
    private static final long AUTO_RECONNECT_DELAY_MS = 500L;

    public interface StreamListener {
        void onStreamConnected(String url);
        void onFrameReceived(Bitmap bitmap, int fps);
        void onStreamError(String error);
        void onStreamStopped();
    }

    private final Context appContext;
    private final StreamListener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean streaming = false;
    private Thread streamThread;
    private volatile HttpURLConnection currentConnection;

    public MjpegStreamManager(Context context, StreamListener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean isStreaming() {
        return streaming;
    }

    public void startStream(final String rawUrl) {
        stopStreamInternal(false);
        streaming = true;

        final String streamUrl = normalizeUrl(rawUrl);

        streamThread = new Thread(() -> {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);

            // Reutilizar buffers fuera del bucle de reconexión para cero presión al GC
            final ByteArrayOutputStream jpegBuffer = new ByteArrayOutputStream(64 * 1024);
            final byte[] readChunk = new byte[READ_CHUNK_SIZE];
            final BitmapFactory.Options decodeOptions = new BitmapFactory.Options();
            decodeOptions.inPreferredConfig = Bitmap.Config.ARGB_8888;
            decodeOptions.inMutable = false;

            boolean notifiedConnectedOnce = false;

            while (streaming && !Thread.currentThread().isInterrupted()) {
                InputStream inputStream = null;
                HttpURLConnection conn = null;
                try {
                    URL url = new URL(streamUrl);
                    Network wifiNetwork = findWifiNetwork();
                    if (wifiNetwork != null) {
                        conn = (HttpURLConnection) wifiNetwork.openConnection(url);
                    } else {
                        conn = (HttpURLConnection) url.openConnection();
                    }
                    currentConnection = conn;

                    conn.setConnectTimeout(4000);
                    conn.setReadTimeout(4000);
                    conn.setUseCaches(false);
                    conn.setDoInput(true);
                    conn.setRequestProperty("Connection", "keep-alive");
                    conn.connect();

                    int responseCode = conn.getResponseCode();
                    if (responseCode != HttpURLConnection.HTTP_OK) {
                        throw new IOException("Código HTTP inesperado: " + responseCode);
                    }

                    if (!notifiedConnectedOnce) {
                        notifiedConnectedOnce = true;
                        mainHandler.post(() -> {
                            if (streaming) {
                                listener.onStreamConnected(streamUrl);
                            }
                        });
                    }

                    inputStream = new BufferedInputStream(conn.getInputStream(), STREAM_BUFFER_SIZE);
                    readMjpegFrames(inputStream, jpegBuffer, readChunk, decodeOptions);

                } catch (Exception e) {
                    if (!streaming || Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    // Si aún no había logrado la primera conexión, avisar pero seguir intentando reconectar
                    if (!notifiedConnectedOnce) {
                        final String msg = e.getMessage() != null ? e.getMessage() : "Reconectando al ESP32-CAM...";
                        mainHandler.post(() -> {
                            if (streaming) {
                                listener.onStreamError(msg);
                            }
                        });
                    }
                } finally {
                    if (inputStream != null) {
                        try {
                            inputStream.close();
                        } catch (IOException ignored) {
                        }
                    }
                    if (conn != null) {
                        try {
                            conn.disconnect();
                        } catch (Exception ignored) {
                        }
                    }
                    currentConnection = null;
                }

                // Reconexión automática con espera de 500 ms si el usuario sigue con el stream activo
                if (streaming && !Thread.currentThread().isInterrupted()) {
                    try {
                        Thread.sleep(AUTO_RECONNECT_DELAY_MS);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }, "ESP32-MJPEG-IO-Thread");
        streamThread.setDaemon(true);
        streamThread.start();
    }

    public void stopStream() {
        stopStreamInternal(true);
    }

    private void stopStreamInternal(boolean notifyStopped) {
        boolean wasStreaming = streaming;
        streaming = false;
        if (streamThread != null) {
            streamThread.interrupt();
            streamThread = null;
        }
        final HttpURLConnection connToClose = currentConnection;
        currentConnection = null;
        if (connToClose != null) {
            new Thread(() -> {
                try {
                    connToClose.disconnect();
                } catch (Exception ignored) {
                }
            }, "ESP32-MJPEG-Disconnect").start();
        }

        if (wasStreaming && notifyStopped) {
            mainHandler.post(listener::onStreamStopped);
        }
    }

    /**
     * Vacía continuamente el socket TCP usando un BufferedInputStream amplio (64 KB),
     * extrae cada cuadro JPEG por sus marcadores SOI (FF D8) y EOI (FF D9) y lo decodifica
     * directamente con BitmapFactory.decodeByteArray() sin ninguna rotación ni transformación extra.
     */
    private void readMjpegFrames(
            InputStream in,
            ByteArrayOutputStream jpegBuffer,
            byte[] readChunk,
            BitmapFactory.Options decodeOptions) throws IOException {

        int frameCount = 0;
        long fpsWindowStart = System.currentTimeMillis();
        int currentFps = 0;

        jpegBuffer.reset();
        int prev = -1;
        int cur;
        boolean insideJpeg = false;
        int bytesRead;

        while (streaming && !Thread.currentThread().isInterrupted() && (bytesRead = in.read(readChunk)) != -1) {
            for (int i = 0; i < bytesRead; i++) {
                cur = readChunk[i] & 0xFF;

                if (!insideJpeg) {
                    if (prev == 0xFF && cur == 0xD8) {
                        insideJpeg = true;
                        jpegBuffer.reset();
                        jpegBuffer.write(0xFF);
                        jpegBuffer.write(0xD8);
                    }
                } else {
                    jpegBuffer.write(cur);
                    if (jpegBuffer.size() > 256 * 1024) {
                        insideJpeg = false;
                        jpegBuffer.reset();
                    } else if (prev == 0xFF && cur == 0xD9) {
                        insideJpeg = false;
                        byte[] jpegBytes = jpegBuffer.toByteArray();
                        // Decodificación directa sin Matrix.postRotate ni Bitmap.createBitmap extra
                        final Bitmap decoded = BitmapFactory.decodeByteArray(
                                jpegBytes, 0, jpegBytes.length, decodeOptions);
                        if (decoded != null) {
                            frameCount++;
                            long now = System.currentTimeMillis();
                            if (now - fpsWindowStart >= 1000L) {
                                currentFps = frameCount;
                                frameCount = 0;
                                fpsWindowStart = now;
                            }
                            final int reportedFps = currentFps;
                            mainHandler.post(() -> {
                                if (streaming) {
                                    listener.onFrameReceived(decoded, reportedFps);
                                }
                            });
                        }
                    }
                }
                prev = cur;
            }
        }

        if (streaming) {
            throw new IOException("Conexión MJPEG cerrada por el ESP32, reconectando...");
        }
    }

    private Network findWifiNetwork() {
        try {
            ConnectivityManager cm = (ConnectivityManager) appContext.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return null;
            for (Network network : cm.getAllNetworks()) {
                NetworkCapabilities caps = cm.getNetworkCapabilities(network);
                if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                    return network;
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String normalizeUrl(String input) {
        String trimmed = input == null ? "" : input.trim();
        if (trimmed.isEmpty()) {
            return "http://192.168.4.1:81/stream";
        }
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            trimmed = "http://" + trimmed;
        }
        return trimmed;
    }
}
