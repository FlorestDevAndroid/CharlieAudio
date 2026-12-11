package ru.florestdev.charlieaudio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.text.TextUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {

    private static final UUID SERVICE_UUID =
            UUID.fromString("12345678-1234-1234-1234-123456789abc");
    private static final UUID WIFI_CHAR_UUID =
            UUID.fromString("87654321-4321-4321-4321-cba987654321");
    private static final UUID STATUS_CHAR_UUID =
            UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID CCCD_UUID =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final String DEVICE_NAME = "Charlie-Assistant";
    private static final int REQ_PERMS = 100;

    private EditText etSsid, etPassword;
    private Button btnSend, btnScan;
    private TextView tvStatus, tvLog;

    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner bleScanner;
    private BluetoothGatt bluetoothGatt;
    private BluetoothGattCharacteristic wifiChar;
    private BluetoothGattCharacteristic statusChar;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean scanning = false;

    // ======================= helpers =======================

    /** Проверка BLUETOOTH_CONNECT (или BLUETOOTH до Android 12). */
    private boolean hasConnectPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(this,
                    Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this,
                Manifest.permission.BLUETOOTH) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasScanPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return ContextCompat.checkSelfPermission(this,
                    Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean ensurePermissions() {
        List<String> needed = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (!hasScanPermission()) needed.add(Manifest.permission.BLUETOOTH_SCAN);
            if (!hasConnectPermission()) needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            if (ContextCompat.checkSelfPermission(this,
                    Manifest.permission.ACCESS_FINE_LOCATION)
                    != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
            }
        }
        if (!needed.isEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toArray(new String[0]), REQ_PERMS);
            return false;
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            toast("Включите Bluetooth");
            return false;
        }
        return true;
    }

    // ======================= lifecycle =======================

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        etSsid = findViewById(R.id.etSsid);
        etPassword = findViewById(R.id.etPassword);
        btnSend = findViewById(R.id.btnSend);
        btnScan = findViewById(R.id.btnScan);
        tvStatus = findViewById(R.id.tvStatus);
        tvLog = findViewById(R.id.tvLog);

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        if (bm != null) bluetoothAdapter = bm.getAdapter();

        btnScan.setOnClickListener(v -> { if (ensurePermissions()) startScan(); });

        btnSend.setOnClickListener(v -> {
            if (!ensurePermissions()) return;
            String ssid = etSsid.getText().toString().trim();
            String pass = etPassword.getText().toString();
            if (TextUtils.isEmpty(ssid)) { toast("Введите SSID"); return; }
            if (bluetoothGatt == null || wifiChar == null) {
                toast("Нет подключения. Нажмите «Сканировать»");
                return;
            }
            sendWifiCredentials(ssid, pass);
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopScan();
        disconnectGatt();
    }

    // ======================= scanning =======================

    @SuppressLint("MissingPermission") // проверяется через ensurePermissions()
    private void startScan() {
        if (bluetoothAdapter == null || !hasScanPermission()) return;
        bleScanner = bluetoothAdapter.getBluetoothLeScanner();
        if (bleScanner == null) { toast("BLE недоступен"); return; }

        disconnectGatt();

        List<ScanFilter> filters = new ArrayList<>();
        filters.add(new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build());

        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        scanning = true;
        setStatus("Сканирование...");
        log("Поиск устройства...");
        try {
            bleScanner.startScan(filters, settings, scanCallback);
        } catch (SecurityException e) {
            log("SecurityException: " + e.getMessage());
            scanning = false;
            return;
        }
        handler.postDelayed(this::stopScan, 15000);
    }

    @SuppressLint("MissingPermission")
    private void stopScan() {
        if (scanning && bleScanner != null && hasScanPermission()) {
            try { bleScanner.stopScan(scanCallback); } catch (Exception ignored) {}
        }
        scanning = false;
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            BluetoothDevice device = result.getDevice();
            String name = null;
            if (hasConnectPermission()) {
                try { name = device.getName(); } catch (SecurityException ignored) {}
            }
            if (DEVICE_NAME.equals(name)) {
                log("Найдено: " + name + " [" + device.getAddress() + "]");
                stopScan();
                connectToDevice(device);
            }
        }

        @Override
        public void onScanFailed(int errorCode) {
            log("Scan failed: " + errorCode);
            setStatus("Ошибка сканирования");
        }
    };

    // ======================= GATT =======================

    @SuppressLint("MissingPermission")
    private void connectToDevice(BluetoothDevice device) {
        if (!hasConnectPermission()) {
            toast("Нет разрешения BLUETOOTH_CONNECT");
            return;
        }
        setStatus("Подключение...");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                bluetoothGatt = device.connectGatt(this, false, gattCallback,
                        BluetoothDevice.TRANSPORT_LE);
            } else {
                bluetoothGatt = device.connectGatt(this, false, gattCallback);
            }
        } catch (SecurityException e) {
            log("connectGatt SecurityException: " + e.getMessage());
        }
    }

    @SuppressLint("MissingPermission")
    private void disconnectGatt() {
        if (bluetoothGatt != null) {
            try {
                if (hasConnectPermission()) bluetoothGatt.disconnect();
            } catch (SecurityException ignored) {}
            try { bluetoothGatt.close(); } catch (Exception ignored) {}
            bluetoothGatt = null;
        }
        wifiChar = null;
        statusChar = null;
    }

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("GATT connected, discovering services...");
                try {
                    if (hasConnectPermission()) gatt.discoverServices();
                } catch (SecurityException e) {
                    log("discoverServices: " + e.getMessage());
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("GATT disconnected");
                setStatus("Отключено");
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                log("Service discovery failed");
                return;
            }
            if (!hasConnectPermission()) {
                log("Нет BLUETOOTH_CONNECT");
                return;
            }
            BluetoothGattService svc = gatt.getService(SERVICE_UUID);
            if (svc == null) { log("Сервис не найден"); return; }

            wifiChar = svc.getCharacteristic(WIFI_CHAR_UUID);
            statusChar = svc.getCharacteristic(STATUS_CHAR_UUID);

            if (statusChar != null) {
                try {
                    gatt.setCharacteristicNotification(statusChar, true);
                    BluetoothGattDescriptor desc = statusChar.getDescriptor(CCCD_UUID);
                    if (desc != null) {
                        desc.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                        gatt.writeDescriptor(desc);
                    }
                } catch (SecurityException e) {
                    log("notify setup: " + e.getMessage());
                }
            }

            setStatus("Готово. Введите данные Wi-Fi");
            log("Сервис найден");
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt,
                                          BluetoothGattCharacteristic characteristic,
                                          int status) {
            if (WIFI_CHAR_UUID.equals(characteristic.getUuid())) {
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    log("Отправлено ✔");
                    setStatus("Отправлено. Ждём статус...");
                } else {
                    log("Ошибка записи: " + status);
                }
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt,
                                            BluetoothGattCharacteristic characteristic) {
            if (!STATUS_CHAR_UUID.equals(characteristic.getUuid())) return;
            String val = new String(characteristic.getValue(), StandardCharsets.UTF_8);
            log("Status: " + val);
            try {
                JSONObject o = new JSONObject(val);
                String s = o.optString("status", "");
                String ip = o.optString("ip", "");
                if ("connected".equals(s)) setStatus("WiFi OK, IP: " + ip);
                else if ("failed".equals(s)) setStatus("WiFi не подключился");
                else if ("connecting".equals(s)) setStatus("Подключаемся к Wi-Fi...");
            } catch (Exception e) {
                setStatus(val);
            }
        }
    };

    // ======================= send =======================

    @SuppressLint("MissingPermission")
    private void sendWifiCredentials(String ssid, String password) {
        if (!hasConnectPermission()) {
            toast("Нет разрешения BLUETOOTH_CONNECT");
            return;
        }
        if (bluetoothGatt == null || wifiChar == null) {
            toast("Нет соединения с устройством");
            return;
        }
        try {
            JSONObject json = new JSONObject();
            json.put("ssid", ssid);
            json.put("password", password);
            byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);

            wifiChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            wifiChar.setValue(bytes);

            boolean ok;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                int rc = bluetoothGatt.writeCharacteristic(
                        wifiChar, bytes, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ok = rc == BluetoothGatt.GATT_SUCCESS;
            } else {
                ok = bluetoothGatt.writeCharacteristic(wifiChar);
            }
            log("writeCharacteristic -> " + ok);
            if (!ok) toast("Не удалось записать характеристику");
        } catch (SecurityException e) {
            log("SecurityException: " + e.getMessage());
            toast("Нет разрешения BLUETOOTH_CONNECT");
        } catch (Exception e) {
            log("Exception: " + e.getMessage());
        }
    }

    // ======================= misc =======================

    private void setStatus(String s) { handler.post(() -> tvStatus.setText(s)); }
    private void log(String s)       { handler.post(() -> tvLog.append(s + "\n")); }
    private void toast(String s)     { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions,
                                           @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMS) {
            boolean ok = true;
            for (int r : grantResults) if (r != PackageManager.PERMISSION_GRANTED) ok = false;
            toast(ok ? "Разрешения получены" : "Разрешения не выданы");
        }
    }
}