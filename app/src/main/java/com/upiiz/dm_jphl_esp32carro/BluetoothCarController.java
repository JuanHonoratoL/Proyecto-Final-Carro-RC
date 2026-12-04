package com.upiiz.dm_jphl_esp32carro;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Gestiona la conexión Bluetooth Classic (SPP) con el ESP32 ("Carrito_ESP32_BT")
 * en hilos de E/S completamente aislados del stream de video Wi-Fi:
 * - Un hilo dedicado exclusivamente a enviar comandos ('F','B','L','R','G','I','H','J','S').
 * - Un hilo dedicado exclusivamente a recibir telemetría línea por línea ("D:xx.x\n" cada 350 ms).
 */
public class BluetoothCarController {

    public static final String DEFAULT_BT_NAME = "Carrito_ESP32_BT";
    private static final UUID SPP_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");

    public interface Listener {
        void onConnectionStateChanged(boolean connected, String deviceName, String message);
        void onDistanceReceived(float distanceCm, int sensorState, long echoCount);
    }

    private final BluetoothAdapter bluetoothAdapter;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService btWriteExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "BT-SPP-Write-Thread");
        t.setDaemon(true);
        return t;
    });
    private final Listener listener;

    private BluetoothSocket socket;
    private OutputStream outputStream;
    private Thread readerThread;
    private volatile boolean connected = false;

    public BluetoothCarController(Listener listener) {
        this.bluetoothAdapter = BluetoothAdapter.getDefaultAdapter();
        this.listener = listener;
    }

    public boolean isBluetoothSupported() {
        return bluetoothAdapter != null;
    }

    public boolean isBluetoothEnabled() {
        return bluetoothAdapter != null && bluetoothAdapter.isEnabled();
    }

    public boolean isConnected() {
        return connected;
    }

    @SuppressLint("MissingPermission")
    public List<BluetoothDevice> getPairedDevices() {
        List<BluetoothDevice> list = new ArrayList<>();
        try {
            if (bluetoothAdapter != null && bluetoothAdapter.isEnabled()) {
                Set<BluetoothDevice> bonded = bluetoothAdapter.getBondedDevices();
                if (bonded != null) {
                    list.addAll(bonded);
                }
            }
        } catch (SecurityException ignored) {
        }
        return list;
    }

    @SuppressLint("MissingPermission")
    public String getSafeDeviceName(BluetoothDevice device) {
        if (device == null) return "Dispositivo";
        try {
            String name = device.getName();
            if (name != null && !name.isEmpty()) {
                return name;
            }
        } catch (SecurityException ignored) {
        }
        return device.getAddress();
    }

    @SuppressLint("MissingPermission")
    public void connectToDevice(final BluetoothDevice device) {
        disconnect();

        new Thread(() -> {
            String deviceName = getSafeDeviceName(device);
            notifyState(false, deviceName, "Conectando a " + deviceName + "...");

            try {
                try {
                    if (bluetoothAdapter != null && bluetoothAdapter.isDiscovering()) {
                        bluetoothAdapter.cancelDiscovery();
                    }
                } catch (Throwable ignored) {
                }

                BluetoothSocket tmpSocket;
                try {
                    tmpSocket = device.createRfcommSocketToServiceRecord(SPP_UUID);
                    tmpSocket.connect();
                } catch (IOException primaryError) {
                    try {
                        tmpSocket = (BluetoothSocket) device.getClass()
                                .getMethod("createRfcommSocket", int.class)
                                .invoke(device, 1);
                        if (tmpSocket != null) {
                            tmpSocket.connect();
                        } else {
                            throw primaryError;
                        }
                    } catch (Exception fallbackError) {
                        throw primaryError;
                    }
                }

                InputStream inStream = tmpSocket.getInputStream();
                OutputStream outStream = tmpSocket.getOutputStream();

                synchronized (this) {
                    socket = tmpSocket;
                    outputStream = outStream;
                    connected = true;
                }

                notifyState(true, deviceName, "Conectado a " + deviceName);
                startReadingTelemetry(inStream, deviceName);

            } catch (SecurityException se) {
                disconnect();
                notifyState(false, deviceName, "Permiso Bluetooth faltante: activa 'Dispositivos cercanos' en Ajustes de la App");
            } catch (Exception e) {
                disconnect();
                notifyState(false, deviceName, "Error al conectar BT: " + e.getMessage());
            }
        }, "BT-SPP-Connect-Thread").start();
    }

    /**
     * Hilo receptor dedicado exclusivamente a leer telemetría línea por línea (terminadas en '\n'),
     * filtrando las que inicien con "D:" (ej. "D:45.2"), parseando el valor numérico sin bloquear.
     */
    private void startReadingTelemetry(final InputStream inputStream, final String deviceName) {
        readerThread = new Thread(() -> {
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(inputStream, StandardCharsets.UTF_8), 1024)) {
                String line;
                while (connected && !Thread.currentThread().isInterrupted() && (line = reader.readLine()) != null) {
                    line = line.trim();
                    if (line.startsWith("D:")) {
                        parseAndDispatchTelemetryLine(line);
                    } else {
                        int idxD = line.indexOf("D:");
                        if (idxD >= 0) {
                            parseAndDispatchTelemetryLine(line.substring(idxD));
                        }
                    }
                }
            } catch (IOException e) {
                if (connected) {
                    disconnect();
                    notifyState(false, deviceName, "Conexión Bluetooth finalizada");
                }
            }
        }, "BT-SPP-Read-Thread");
        readerThread.setDaemon(true);
        readerThread.start();
    }

    private void parseAndDispatchTelemetryLine(String payload) {
        try {
            // Caso directo y rápido: "D:45.2"
            int pipeIdx = payload.indexOf('|');
            if (pipeIdx < 0) {
                String numStr = payload.substring(2).trim().replace(',', '.');
                final float dist = Float.parseFloat(numStr);
                mainHandler.post(() -> listener.onDistanceReceived(dist, 1, -1L));
            } else {
                // Caso extendido opcional: "D:45.2|S:1|E:120"
                String distPart = payload.substring(2, pipeIdx).trim().replace(',', '.');
                final float dist = Float.parseFloat(distPart);
                mainHandler.post(() -> listener.onDistanceReceived(dist, 1, -1L));
            }
        } catch (NumberFormatException ignored) {
        }
    }

    /**
     * Envía un byte de comando en el hilo escritor exclusivo de Bluetooth sin bloquear el hilo de lectura
     * ni el hilo principal ni el hilo de video Wi-Fi.
     */
    public void sendCommand(final char cmd) {
        if (!connected) return;
        btWriteExecutor.execute(() -> {
            final OutputStream out = outputStream;
            if (!connected || out == null) return;
            try {
                out.write((byte) cmd);
                out.flush();
            } catch (IOException e) {
                disconnect();
                notifyState(false, "", "Conexión BT perdida al enviar comando");
            }
        });
    }

    public synchronized void disconnect() {
        connected = false;
        if (readerThread != null) {
            readerThread.interrupt();
            readerThread = null;
        }
        if (outputStream != null) {
            try {
                outputStream.close();
            } catch (IOException ignored) {
            }
            outputStream = null;
        }
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
            socket = null;
        }
    }

    private void notifyState(boolean isConnected, String deviceName, String message) {
        mainHandler.post(() -> listener.onConnectionStateChanged(isConnected, deviceName, message));
    }
}
