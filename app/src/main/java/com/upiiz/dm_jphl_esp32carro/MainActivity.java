package com.upiiz.dm_jphl_esp32carro;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.view.MotionEvent;
import android.view.View;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.AppCompatButton;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Actividad principal de "RC Car UPIIZ" con diseño Apple Liquid Glass Translúcido y soporte Responsive:
 * - Disposición ergonómica multitouch: Adelante/Reversa a la izquierda, Telemetría+Stop al centro e Izquierda/Derecha a la derecha.
 * - Modo Vertical (Portrait) y Modo Horizontal (Landscape con video en pantalla completa y controles superpuestos).
 * - Sin rotación por software (la cámara OV2640 del ESP32-CAM ya rota 180° por hardware).
 * - Envío de comando inmediato al presionar + keep-alive cada 250 ms mientras siga presionado + 'S' inmediato al soltar (ACTION_UP).
 * - Lectura eficiente de telemetría ultrasónica ("D:xx.x\n" cada 350 ms) por Bluetooth SPP.
 */
public class MainActivity extends AppCompatActivity {

    private static final long COMMAND_INTERVAL_MS = 250L;
    private static final float COLLISION_THRESHOLD_CM = 20.0f;
    private static final float WARNING_THRESHOLD_CM = 40.0f;

    // Vistas de barra superior e íconos con badges
    private View btnBluetoothIcon;
    private View btnWifiIcon;
    private View btnSettingsIcon;
    private TextView tvBtStatusBadge;
    private TextView tvWifiStatusBadge;

    // Vistas de video y estado en vivo
    private ImageView ivCameraStream;
    private LinearLayout layoutStreamPlaceholder;
    private View btnPlaceholderConnectVideo;
    private View viewLiveDot;
    private TextView tvLiveStatus;
    private TextView tvStreamFps;

    // Card Liquid Glass del sensor ultrasónico
    private TextView tvDistanceValue;
    private TextView tvCollisionStatus;

    // Botones de movimiento multitouch (Adelante/Reversa Izq | Stop Centro | Izq/Der Der)
    private AppCompatButton btnForward;
    private AppCompatButton btnBackward;
    private AppCompatButton btnLeft;
    private AppCompatButton btnRight;
    private AppCompatButton btnEmergencyStop;
    private View btnLedToggle;
    private TextView tvLedStatusLabel;
    private View btnCapturePhoto;
    private View btnRecordVideo;
    private TextView tvRecordVideoLabel;

    // Barra inferior de estado Bluetooth
    private View viewBtBottomDot;
    private TextView tvBtBottomStatus;

    // Estado de botones presionados simultáneamente (Multitouch) y LED
    private volatile boolean isForwardPressed = false;
    private volatile boolean isBackwardPressed = false;
    private volatile boolean isLeftPressed = false;
    private volatile boolean isRightPressed = false;
    private boolean isLedOn = false;

    // Estado de conexiones y telemetría
    private String connectedBtDeviceName = "";
    private float currentDistanceCm = 240.0f;
    private int currentSensorState = 0;
    private int currentFps = 0;

    // URL de stream Wi-Fi preestablecida y último cuadro recibido
    private String esp32StreamUrl = "http://192.168.4.1:81/stream";
    private Bitmap lastReceivedFrame;

    // Controladores
    private BluetoothCarController bluetoothController;
    private MjpegStreamManager streamManager;
    private VideoRecorderManager videoRecorder;

    // Keep-alive periódico cada 250 ms para mantener vivo el watchdog de 800 ms del ESP32 sin saturar la antena 2.4 GHz
    private final Handler controlHandler = new Handler(Looper.getMainLooper());
    private final Runnable commandLoopRunnable = new Runnable() {
        @Override
        public void run() {
            char cmd = evaluateCurrentCommand();

            if (isAnyDirectionPressed() && cmd != 'S') {
                bluetoothController.sendCommand(cmd);
                controlHandler.postDelayed(this, COMMAND_INTERVAL_MS);
            }
        }
    };

    // Actualizador del cronómetro cuando se está grabando video
    private final Runnable recordingTimerRunnable = new Runnable() {
        @Override
        public void run() {
            if (videoRecorder != null && videoRecorder.isRecording()) {
                long elapsedSec = videoRecorder.getElapsedRecordingMs() / 1000L;
                long mins = elapsedSec / 60L;
                long secs = elapsedSec % 60L;
                if (tvRecordVideoLabel != null) {
                    tvRecordVideoLabel.setText(String.format(Locale.US, "⏹ %02d:%02d", mins, secs));
                }
                controlHandler.postDelayed(this, 500L);
            }
        }
    };

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                    Toast.makeText(this, "Debes conceder el permiso de 'Dispositivos cercanos' para conectar por Bluetooth", Toast.LENGTH_LONG).show();
                    return;
                }
                showBluetoothSelectionDialog();
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        WindowCompat.enableEdgeToEdge(getWindow());
        setContentView(R.layout.activity_main);

        initControllers();
        bindAndSetupUi();
    }

    /**
     * Reconstruye la vista automáticamente al girar el teléfono entre Vertical y Horizontal
     * conservando activas las conexiones Bluetooth, el stream de video Wi-Fi y la grabación.
     */
    @Override
    public void onConfigurationChanged(@NonNull Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        setContentView(R.layout.activity_main);
        bindAndSetupUi();
    }

    private void bindAndSetupUi() {
        View root = findViewById(R.id.main);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            Insets systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom);
            return insets;
        });
        ViewCompat.requestApplyInsets(root);

        bindViews();
        setupMultitouchControls();
        setupActionButtons();
        syncUiWithCurrentState();
    }

    private void bindViews() {
        btnBluetoothIcon = findViewById(R.id.btnBluetoothIcon);
        btnWifiIcon = findViewById(R.id.btnWifiIcon);
        btnSettingsIcon = findViewById(R.id.btnSettingsIcon);
        tvBtStatusBadge = findViewById(R.id.tvBtStatusBadge);
        tvWifiStatusBadge = findViewById(R.id.tvWifiStatusBadge);

        ivCameraStream = findViewById(R.id.ivCameraStream);
        layoutStreamPlaceholder = findViewById(R.id.layoutStreamPlaceholder);
        btnPlaceholderConnectVideo = findViewById(R.id.btnPlaceholderConnectVideo);
        viewLiveDot = findViewById(R.id.viewLiveDot);
        tvLiveStatus = findViewById(R.id.tvLiveStatus);
        tvStreamFps = findViewById(R.id.tvStreamFps);

        tvDistanceValue = findViewById(R.id.tvDistanceValue);
        tvCollisionStatus = findViewById(R.id.tvCollisionStatus);

        btnForward = findViewById(R.id.btnForward);
        btnBackward = findViewById(R.id.btnBackward);
        btnLeft = findViewById(R.id.btnLeft);
        btnRight = findViewById(R.id.btnRight);
        btnEmergencyStop = findViewById(R.id.btnEmergencyStop);
        btnLedToggle = findViewById(R.id.btnLedToggle);
        tvLedStatusLabel = findViewById(R.id.tvLedStatusLabel);

        btnCapturePhoto = findViewById(R.id.btnCapturePhoto);
        btnRecordVideo = findViewById(R.id.btnRecordVideo);
        tvRecordVideoLabel = findViewById(R.id.tvRecordVideoLabel);

        viewBtBottomDot = findViewById(R.id.viewBtBottomDot);
        tvBtBottomStatus = findViewById(R.id.tvBtBottomStatus);
    }

    private void syncUiWithCurrentState() {
        boolean btConnected = bluetoothController != null && bluetoothController.isConnected();
        applyBluetoothStatusUi(btConnected, connectedBtDeviceName);
        applyLedStateUi();

        boolean wifiStreaming = streamManager != null && streamManager.isStreaming();
        applyWifiStreamStatusUi(wifiStreaming);

        if (lastReceivedFrame != null && !lastReceivedFrame.isRecycled()) {
            ivCameraStream.setImageBitmap(lastReceivedFrame);
        }

        if (currentSensorState != 0 || btConnected) {
            updateDistanceAndCollisionUi(currentDistanceCm, currentSensorState);
        }

        if (videoRecorder != null && videoRecorder.isRecording()) {
            controlHandler.removeCallbacks(recordingTimerRunnable);
            controlHandler.post(recordingTimerRunnable);
        } else if (tvRecordVideoLabel != null) {
            tvRecordVideoLabel.setText("Grabar");
        }
    }

    private void initControllers() {
        videoRecorder = new VideoRecorderManager(this);

        bluetoothController = new BluetoothCarController(new BluetoothCarController.Listener() {
            @Override
            public void onConnectionStateChanged(boolean connected, String deviceName, String message) {
                connectedBtDeviceName = connected ? deviceName : "";
                applyBluetoothStatusUi(connected, deviceName);

                if (connected) {
                    tvCollisionStatus.setText("Prevención Colisión (<20cm): Activa");
                    tvCollisionStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.status_ok));
                } else {
                    tvDistanceValue.setText("Distancia: --.- cm");
                    tvCollisionStatus.setText("Prevención Colisión (<20cm): Sin conexión BT");
                    tvCollisionStatus.setTextColor(ContextCompat.getColor(MainActivity.this, R.color.text_secondary));
                }

                if (message != null && !message.isEmpty()) {
                    Toast.makeText(MainActivity.this, message, Toast.LENGTH_SHORT).show();
                }
            }

            @Override
            public void onDistanceReceived(float distanceCm, int sensorState, long echoCount) {
                currentDistanceCm = distanceCm;
                currentSensorState = sensorState;
                updateDistanceAndCollisionUi(distanceCm, sensorState);
            }
        });

        streamManager = new MjpegStreamManager(this, new MjpegStreamManager.StreamListener() {
            @Override
            public void onStreamConnected(String url) {
                applyWifiStreamStatusUi(true);
                Toast.makeText(MainActivity.this, "Video Wi-Fi en vivo conectado", Toast.LENGTH_SHORT).show();
            }

            @Override
            public void onFrameReceived(Bitmap bitmap, int fps) {
                lastReceivedFrame = bitmap;
                currentFps = fps;
                if (ivCameraStream != null) {
                    ivCameraStream.setImageBitmap(bitmap);
                }
                if (tvStreamFps != null) {
                    tvStreamFps.setText(String.format(Locale.US, "Wi-Fi: %d FPS", fps));
                }

                if (videoRecorder.isRecording()) {
                    videoRecorder.recordFrame(bitmap);
                }
            }

            @Override
            public void onStreamError(String error) {
                // La reconexión automática a los 500 ms continúa en segundo plano
                if (tvLiveStatus != null) {
                    tvLiveStatus.setText("Reconectando...");
                }
            }

            @Override
            public void onStreamStopped() {
                if (videoRecorder.isRecording()) {
                    stopVideoRecordingOnDemand();
                }
                applyWifiStreamStatusUi(false);
            }
        });
    }

    private void applyBluetoothStatusUi(boolean connected, String deviceName) {
        if (tvBtStatusBadge != null) {
            tvBtStatusBadge.setText(connected ? "✓" : "✕");
            tvBtStatusBadge.setBackgroundResource(connected ? R.drawable.bg_badge_ok : R.drawable.bg_badge_error);
        }
        if (viewBtBottomDot != null) {
            int color = ContextCompat.getColor(this, connected ? R.color.status_ok : R.color.status_danger);
            viewBtBottomDot.setBackgroundTintList(ColorStateList.valueOf(color));
        }
        if (tvBtBottomStatus != null) {
            if (connected) {
                String label = (deviceName != null && !deviceName.isEmpty())
                        ? "Conectado por Bluetooth (" + deviceName + ")"
                        : "Conectado por Bluetooth";
                tvBtBottomStatus.setText(label);
            } else {
                tvBtBottomStatus.setText("Desconectado de Bluetooth");
            }
        }
    }

    private void applyWifiStreamStatusUi(boolean streaming) {
        if (tvWifiStatusBadge != null) {
            tvWifiStatusBadge.setText(streaming ? "✓" : "✕");
            tvWifiStatusBadge.setBackgroundResource(streaming ? R.drawable.bg_badge_ok : R.drawable.bg_badge_error);
        }
        if (layoutStreamPlaceholder != null) {
            layoutStreamPlaceholder.setVisibility(streaming ? View.GONE : View.VISIBLE);
        }
        if (tvLiveStatus != null) {
            tvLiveStatus.setText(streaming ? "En vivo" : "Sin señal");
        }
        if (viewLiveDot != null) {
            int dotColor = ContextCompat.getColor(this, streaming ? R.color.status_danger : R.color.text_secondary);
            viewLiveDot.setBackgroundTintList(ColorStateList.valueOf(dotColor));
        }
        if (!streaming && tvStreamFps != null) {
            tvStreamFps.setText("Wi-Fi: -- FPS");
        }
    }

    private void applyLedStateUi() {
        if (btnLedToggle != null) {
            btnLedToggle.setBackgroundResource(isLedOn ? R.drawable.bg_liquid_glass_led_on : R.drawable.bg_control_button);
        }
        if (tvLedStatusLabel != null) {
            tvLedStatusLabel.setText(isLedOn ? "ON" : "OFF");
        }
    }

    /**
     * Configura los 4 botones de movimiento con OnTouchListener (multitouch):
     * - Al presionar (ACTION_DOWN / ACTION_POINTER_DOWN): envía el carácter una vez y activa
     *   el keep-alive cada 250 ms mientras el botón siga presionado.
     * - Al soltar (ACTION_UP / ACTION_POINTER_UP / ACTION_CANCEL): detiene el keep-alive y
     *   envía 'S' inmediatamente si ya no hay botones presionados.
     */
    @SuppressLint("ClickableViewAccessibility")
    private void setupMultitouchControls() {
        View.OnTouchListener directionalTouchListener = (view, event) -> {
            int action = event.getActionMasked();
            boolean pressedStateChanged = false;

            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
                setButtonPressedState(view.getId(), true);
                view.setPressed(true);
                pressedStateChanged = true;
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_POINTER_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                setButtonPressedState(view.getId(), false);
                view.setPressed(false);
                pressedStateChanged = true;
            }

            if (pressedStateChanged) {
                onDirectionStateChanged();
            }
            return true;
        };

        btnForward.setOnTouchListener(directionalTouchListener);
        btnBackward.setOnTouchListener(directionalTouchListener);
        btnLeft.setOnTouchListener(directionalTouchListener);
        btnRight.setOnTouchListener(directionalTouchListener);
    }

    private void setButtonPressedState(int viewId, boolean pressed) {
        if (viewId == R.id.btnForward) {
            isForwardPressed = pressed;
            if (pressed) isBackwardPressed = false;
        } else if (viewId == R.id.btnBackward) {
            isBackwardPressed = pressed;
            if (pressed) isForwardPressed = false;
        } else if (viewId == R.id.btnLeft) {
            isLeftPressed = pressed;
            if (pressed) isRightPressed = false;
        } else if (viewId == R.id.btnRight) {
            isRightPressed = pressed;
            if (pressed) isLeftPressed = false;
        }
    }

    private boolean isAnyDirectionPressed() {
        return isForwardPressed || isBackwardPressed || isLeftPressed || isRightPressed;
    }

    private char evaluateCurrentCommand() {
        if (isForwardPressed && isLeftPressed) {
            return 'G';
        } else if (isForwardPressed && isRightPressed) {
            return 'I';
        } else if (isBackwardPressed && isLeftPressed) {
            return 'H';
        } else if (isBackwardPressed && isRightPressed) {
            return 'J';
        } else if (isForwardPressed) {
            return 'F';
        } else if (isBackwardPressed) {
            return 'B';
        } else if (isLeftPressed) {
            return 'L';
        } else if (isRightPressed) {
            return 'R';
        } else {
            return 'S';
        }
    }

    private void onDirectionStateChanged() {
        // Detener cualquier temporizador keep-alive previo
        controlHandler.removeCallbacks(commandLoopRunnable);
        char cmd = evaluateCurrentCommand();

        if (cmd == 'S') {
            // Al soltar todos los botones (ACTION_UP), enviar inmediatamente 'S'
            bluetoothController.sendCommand('S');
        } else {
            // Enviar el carácter inmediatamente una vez y repetir cada 250 ms mientras siga presionado
            bluetoothController.sendCommand(cmd);
            controlHandler.postDelayed(commandLoopRunnable, COMMAND_INTERVAL_MS);
        }
    }

    /**
     * Actualiza el Card Liquid Glass con la distancia del sensor ultrasónico HC-SR04 ("D:xx.x\n")
     * y la alerta de Prevención de Colisión (< 20.0 cm).
     */
    private void updateDistanceAndCollisionUi(float distanceCm, int sensorState) {
        if (tvDistanceValue == null || tvCollisionStatus == null) return;

        if (sensorState == 2) {
            tvDistanceValue.setText(String.format(Locale.US, "Distancia: %.1f cm (Fijo)", distanceCm));
            tvDistanceValue.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            tvCollisionStatus.setText("⚠ ECHO (GPIO3) fijo en HIGH (¿Cable USB conectado?)");
            tvCollisionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            return;
        } else if (sensorState == 3) {
            tvDistanceValue.setText(String.format(Locale.US, "Distancia: %.1f cm (Sin eco)", distanceCm));
            tvDistanceValue.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            tvCollisionStatus.setText("⚠ Sin pulso en ECHO (GPIO3) — Revisa HC-SR04");
            tvCollisionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            return;
        }

        tvDistanceValue.setText(String.format(Locale.US, "Distancia: %.1f cm", distanceCm));

        if (distanceCm < COLLISION_THRESHOLD_CM) {
            tvDistanceValue.setTextColor(ContextCompat.getColor(this, R.color.status_danger));
            tvCollisionStatus.setText("¡PREVENCIÓN DE COLISIÓN! Avance Frenado (<20cm)");
            tvCollisionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_danger));
        } else if (distanceCm < WARNING_THRESHOLD_CM) {
            tvDistanceValue.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
            tvCollisionStatus.setText("PRECAUCIÓN: Obstáculo próximo (<40cm)");
            tvCollisionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_warn));
        } else {
            tvDistanceValue.setTextColor(ContextCompat.getColor(this, R.color.status_ok));
            tvCollisionStatus.setText("Camino despejado (Prevención <20cm activa)");
            tvCollisionStatus.setTextColor(ContextCompat.getColor(this, R.color.status_ok));
        }
    }

    private void setupActionButtons() {
        // 1. Ícono Bluetooth: si está conectado, ofrece opción de Desconectarse o Cambiar; si no, abre selector
        btnBluetoothIcon.setOnClickListener(v -> onBluetoothIconClicked());

        // 2. Ícono Wi-Fi: abre diálogo con botón "Conectar video" y botón "IP" para editar la URL
        btnWifiIcon.setOnClickListener(v -> showWifiControlDialog());

        // Botón del placeholder central del video
        if (btnPlaceholderConnectVideo != null) {
            btnPlaceholderConnectVideo.setOnClickListener(v -> {
                Toast.makeText(this, "Conectando video Wi-Fi...", Toast.LENGTH_SHORT).show();
                streamManager.startStream(esp32StreamUrl);
            });
        }

        // 3. Ícono de Engranaje: muestra toda la información de conexión y las mismas funcionalidades
        btnSettingsIcon.setOnClickListener(v -> showSettingsAndInfoDialog());

        // 4. Botón Capturar fotografía
        btnCapturePhoto.setOnClickListener(v -> {
            if (!streamManager.isStreaming() || lastReceivedFrame == null) {
                Toast.makeText(this, "Conecta primero el video Wi-Fi para capturar una foto", Toast.LENGTH_SHORT).show();
                return;
            }
            btnCapturePhoto.setEnabled(false);
            videoRecorder.savePhotoSnapshot(lastReceivedFrame, (success, message) -> {
                btnCapturePhoto.setEnabled(true);
                Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            });
        });

        // 5. Botón Grabar video MP4
        btnRecordVideo.setOnClickListener(v -> {
            if (videoRecorder.isRecording()) {
                stopVideoRecordingOnDemand();
            } else {
                if (!streamManager.isStreaming() || lastReceivedFrame == null) {
                    Toast.makeText(this, "Conecta primero el video Wi-Fi para grabar video", Toast.LENGTH_SHORT).show();
                    return;
                }
                videoRecorder.startRecording(lastReceivedFrame, (success, message) -> {
                    Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
                    if (success) {
                        controlHandler.post(recordingTimerRunnable);
                    }
                });
            }
        });

        // 6. Botón LED Flash ('W' mayúscula enciende, 'w' minúscula apaga)
        if (btnLedToggle != null) {
            btnLedToggle.setOnClickListener(v -> {
                isLedOn = !isLedOn;
                char ledCmd = isLedOn ? 'W' : 'w';
                bluetoothController.sendCommand(ledCmd);
                applyLedStateUi();
            });
        }

        // 7. Botón Central STOP ('S')
        btnEmergencyStop.setOnClickListener(v -> {
            isForwardPressed = false;
            isBackwardPressed = false;
            isLeftPressed = false;
            isRightPressed = false;
            btnForward.setPressed(false);
            btnBackward.setPressed(false);
            btnLeft.setPressed(false);
            btnRight.setPressed(false);
            onDirectionStateChanged();
        });
    }

    private void onBluetoothIconClicked() {
        if (bluetoothController != null && bluetoothController.isConnected()) {
            String dev = (connectedBtDeviceName != null && !connectedBtDeviceName.isEmpty())
                    ? connectedBtDeviceName
                    : BluetoothCarController.DEFAULT_BT_NAME;
            new AlertDialog.Builder(this)
                    .setTitle("Bluetooth Conectado")
                    .setMessage("Actualmente estás conectado a:\n• " + dev + "\n\n¿Deseas desconectarte o elegir otro dispositivo?")
                    .setPositiveButton("Desconectarse", (dialog, which) -> {
                        bluetoothController.sendCommand('S');
                        bluetoothController.disconnect();
                        connectedBtDeviceName = "";
                        applyBluetoothStatusUi(false, "");
                        Toast.makeText(this, "Bluetooth desconectado", Toast.LENGTH_SHORT).show();
                    })
                    .setNeutralButton("Cambiar dispositivo", (dialog, which) -> checkPermissionsAndSelectBluetooth())
                    .setNegativeButton("Cancelar", null)
                    .show();
        } else {
            checkPermissionsAndSelectBluetooth();
        }
    }

    /**
     * Diálogo del ícono Wi-Fi con botón "Conectar video" y botón "IP" para editar la URL.
     */
    private void showWifiControlDialog() {
        boolean streaming = streamManager != null && streamManager.isStreaming();
        String statusText = streaming ? "En vivo (" + currentFps + " FPS)" : "Desconectado";

        String message = "Red AP: Carrito_ESP32_Video (Clave: 12345678)\n"
                + "Estado actual: " + statusText + "\n"
                + "URL preestablecida:\n" + esp32StreamUrl;

        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("Transmisión de Video Wi-Fi")
                .setMessage(message)
                .setPositiveButton(streaming ? "Reconectar video" : "Conectar video", (dialog, which) -> {
                    Toast.makeText(this, "Conectando a " + esp32StreamUrl + "...", Toast.LENGTH_SHORT).show();
                    streamManager.startStream(esp32StreamUrl);
                })
                .setNeutralButton("IP", (dialog, which) -> showIpConfigDialog());

        if (streaming) {
            builder.setNegativeButton("Detener video", (dialog, which) -> streamManager.stopStream());
        } else {
            builder.setNegativeButton("Cerrar", null);
        }

        builder.show();
    }

    /**
     * Diálogo para editar la IP / URL del stream MJPEG.
     */
    private void showIpConfigDialog() {
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        input.setText(esp32StreamUrl);
        input.setSelection(input.getText().length());

        new AlertDialog.Builder(this)
                .setTitle("Configurar IP / URL de Video")
                .setMessage("URL preestablecida del ESP32-CAM:\nhttp://192.168.4.1:81/stream")
                .setView(input)
                .setPositiveButton("Conectar video", (dialog, which) -> {
                    String newUrl = input.getText().toString().trim();
                    if (!newUrl.isEmpty()) {
                        esp32StreamUrl = newUrl;
                        streamManager.startStream(esp32StreamUrl);
                    }
                })
                .setNeutralButton("Restaurar por defecto", (dialog, which) -> {
                    esp32StreamUrl = "http://192.168.4.1:81/stream";
                    streamManager.startStream(esp32StreamUrl);
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /**
     * Diálogo del ícono de Engranaje: muestra toda la información de conexión (Bluetooth, Wi-Fi,
     * URL, Sensor Ultrasónico) y ofrece acceso directo a todas las funcionalidades de los íconos.
     */
    private void showSettingsAndInfoDialog() {
        boolean btConnected = bluetoothController != null && bluetoothController.isConnected();
        boolean wifiStreaming = streamManager != null && streamManager.isStreaming();

        String btInfo = btConnected
                ? "✓ Conectado (" + (connectedBtDeviceName.isEmpty() ? BluetoothCarController.DEFAULT_BT_NAME : connectedBtDeviceName) + ")"
                : "✕ Desconectado";
        String wifiInfo = wifiStreaming
                ? "✓ En vivo (" + currentFps + " FPS)"
                : "✕ Sin señal";
        String distInfo = String.format(Locale.US, "%.1f cm (Prevención <20cm activa)", currentDistanceCm);

        String infoHeader = "Estado de Conexiones:\n"
                + "• Bluetooth: " + btInfo + "\n"
                + "• Video Wi-Fi: " + wifiInfo + "\n"
                + "• URL Video: " + esp32StreamUrl + "\n"
                + "• Sensor Ultrasónico: " + distInfo + "\n"
                + "• Orientación OV2640: Hardware 180° (vflip + hmirror)";

        String[] actions = new String[]{
                btConnected ? "Bluetooth: Desconectar / Cambiar dispositivo" : "Bluetooth: Conectar a Carrito_ESP32_BT",
                wifiStreaming ? "Wi-Fi: Reconectar / Detener transmisión de video" : "Wi-Fi: Conectar transmisión de video",
                "IP: Editar dirección URL del video"
        };

        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (18 * getResources().getDisplayMetrics().density);
        container.setPadding(pad, pad / 2, pad, 0);

        TextView tvInfo = new TextView(this);
        tvInfo.setText(infoHeader);
        tvInfo.setTextSize(13.5f);
        container.addView(tvInfo);

        new AlertDialog.Builder(this)
                .setTitle("Información y Ajustes — RC Car UPIIZ")
                .setView(container)
                .setItems(actions, (dialog, which) -> {
                    if (which == 0) {
                        onBluetoothIconClicked();
                    } else if (which == 1) {
                        showWifiControlDialog();
                    } else if (which == 2) {
                        showIpConfigDialog();
                    }
                })
                .setPositiveButton("Conectar Todo", (dialog, which) -> {
                    if (!wifiStreaming) {
                        streamManager.startStream(esp32StreamUrl);
                    }
                    if (!btConnected) {
                        checkPermissionsAndSelectBluetooth();
                    }
                })
                .setNegativeButton("Cerrar", null)
                .show();
    }

    private void stopVideoRecordingOnDemand() {
        controlHandler.removeCallbacks(recordingTimerRunnable);
        btnRecordVideo.setEnabled(false);
        if (tvRecordVideoLabel != null) {
            tvRecordVideoLabel.setText("Guardando...");
        }
        videoRecorder.stopRecording((success, message) -> {
            btnRecordVideo.setEnabled(true);
            if (tvRecordVideoLabel != null) {
                tvRecordVideoLabel.setText("Grabar");
            }
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        });
    }

    private void checkPermissionsAndSelectBluetooth() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_CONNECT);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.BLUETOOTH_SCAN);
            }
        }
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
            }
        }

        if (!needed.isEmpty()) {
            permissionLauncher.launch(needed.toArray(new String[0]));
        } else {
            showBluetoothSelectionDialog();
        }
    }

    @SuppressLint("MissingPermission")
    private void showBluetoothSelectionDialog() {
        if (!bluetoothController.isBluetoothSupported()) {
            Toast.makeText(this, "Este dispositivo no soporta Bluetooth", Toast.LENGTH_SHORT).show();
            return;
        }
        if (!bluetoothController.isBluetoothEnabled()) {
            startActivity(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE));
            return;
        }

        List<BluetoothDevice> pairedDevices = bluetoothController.getPairedDevices();
        if (pairedDevices.isEmpty()) {
            Toast.makeText(this, "Vincula primero 'Carrito_ESP32_BT' en los ajustes Bluetooth de Android", Toast.LENGTH_LONG).show();
            return;
        }

        String[] deviceLabels = new String[pairedDevices.size()];
        int preselectedIndex = 0;
        for (int i = 0; i < pairedDevices.size(); i++) {
            BluetoothDevice d = pairedDevices.get(i);
            String name = bluetoothController.getSafeDeviceName(d);
            deviceLabels[i] = name + " (" + d.getAddress() + ")";
            if (name.equalsIgnoreCase(BluetoothCarController.DEFAULT_BT_NAME)) {
                preselectedIndex = i;
            }
        }

        new AlertDialog.Builder(this)
                .setTitle("Conectar a Carrito ESP32 Bluetooth")
                .setSingleChoiceItems(deviceLabels, preselectedIndex, (dialog, which) -> {
                    dialog.dismiss();
                    bluetoothController.connectToDevice(pairedDevices.get(which));
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    @Override
    protected void onStop() {
        super.onStop();
        controlHandler.removeCallbacks(commandLoopRunnable);
        if (bluetoothController != null && bluetoothController.isConnected()) {
            bluetoothController.sendCommand('S');
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        controlHandler.removeCallbacksAndMessages(null);
        if (videoRecorder != null && videoRecorder.isRecording()) {
            videoRecorder.stopRecording((success, message) -> {});
        }
        if (streamManager != null) {
            streamManager.stopStream();
        }
        if (bluetoothController != null) {
            bluetoothController.sendCommand('S');
            bluetoothController.disconnect();
        }
    }
}
