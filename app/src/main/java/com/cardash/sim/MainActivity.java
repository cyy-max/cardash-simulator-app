package com.cardash.sim;

import android.Manifest;
import android.app.Activity;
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
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.text.method.ScrollingMovementMethod;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

public class MainActivity extends Activity {
    private static final int MODE_AMBIENT = 0;
    private static final int MODE_DASH = 1;

    private static final UUID AMBIENT_SERVICE = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0001");
    private static final UUID AMBIENT_WRITE = UUID.fromString("885caa10-1230-4ef2-960f-c9ae53dc0002");
    private static final String AMBIENT_NAME = "CarDash-Ambient";

    private static final UUID NUS_SERVICE = UUID.fromString("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");
    private static final UUID NUS_WRITE = UUID.fromString("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");
    private static final UUID NUS_NOTIFY = UUID.fromString("6E400005-B5A3-F393-E0A9-E50E24DCCA9E");
    private static final UUID CCCD_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String DASH_NAME = "Yushu-Dash";

    private static final int REQ_PERM = 100;
    private static final int REQ_ENABLE_BT = 101;

    private static final int BG = Color.rgb(10, 16, 25);
    private static final int CARD = Color.rgb(19, 28, 42);
    private static final int TEXT = Color.rgb(238, 245, 255);
    private static final int MUTED = Color.rgb(143, 163, 188);
    private static final int CYAN = Color.rgb(64, 205, 255);
    private static final int AMBER = Color.rgb(255, 172, 58);
    private static final int GREEN = Color.rgb(62, 215, 150);
    private static final int RED = Color.rgb(240, 86, 86);

    private int mode = MODE_AMBIENT;
    private int turnMode = 0;
    private int steer = 0;
    private int brake = 0;
    private int throttle = 0;
    private int speed = 0;

    private TextView tvStatus;
    private TextView tvModeHint;
    private TextView tvPreview;
    private TextView tvSteer;
    private TextView tvBrake;
    private TextView tvThrottle;
    private TextView tvSpeed;
    private Button btnScan;
    private Button btnDisconnect;
    private Button btnModeAmbient;
    private Button btnModeDash;
    private Button btnLeft;
    private Button btnRight;
    private Button btnHazard;
    private Button btnTurnOff;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeScanner scanner;
    private BluetoothGatt bluetoothGatt;
    private volatile BluetoothGattCharacteristic writeCharacteristic;
    private volatile boolean connected = false;
    private boolean scanning = false;
    private volatile int currentMtu = 23;

    private final ArrayDeque<byte[]> writeQueue = new ArrayDeque<>();
    private boolean writing = false;
    private volatile byte[] currentAmbientPacket = buildAmbientPacket();

    private final Runnable sendLoop = new Runnable() {
        @Override
        public void run() {
            if (connected && writeCharacteristic != null) {
                if (mode == MODE_AMBIENT) {
                    enqueueWrite(currentAmbientPacket);
                } else {
                    enqueueText(buildDashFrame());
                }
            }
            handler.postDelayed(this, 200);
        }
    };

    private final Runnable scanTimeout = new Runnable() {
        @Override
        public void run() {
            if (!scanning) return;
            stopScanInternal();
            scanning = false;
            setStatus("没有发现目标设备，请确认设备已上电并靠近车机", AMBER);
        }
    };

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, ScanResult result) {
            if (result == null || result.getDevice() == null || !scanning) return;
            BluetoothDevice device = result.getDevice();
            String name = null;
            try {
                name = device.getName();
            } catch (SecurityException ignored) {}
            if (name == null && result.getScanRecord() != null) {
                name = result.getScanRecord().getDeviceName();
            }
            UUID wantedService = mode == MODE_AMBIENT ? AMBIENT_SERVICE : NUS_SERVICE;
            String wantedPrefix = mode == MODE_AMBIENT ? AMBIENT_NAME : DASH_NAME;
            boolean nameOk = name != null && name.startsWith(wantedPrefix);
            boolean serviceOk = false;
            if (result.getScanRecord() != null) {
                List<ParcelUuid> uuids = result.getScanRecord().getServiceUuids();
                if (uuids != null) {
                    for (ParcelUuid pu : uuids) {
                        if (wantedService.equals(pu.getUuid())) {
                            serviceOk = true;
                            break;
                        }
                    }
                }
            }
            if (!nameOk && !serviceOk) return;

            stopScanInternal();
            scanning = false;
            final String foundName = name != null ? name : wantedPrefix;
            setStatus("发现 " + foundName + "，正在连接…", CYAN);
            connectDevice(device);
        }

        @Override
        public void onScanFailed(int errorCode) {
            scanning = false;
            setStatus("扫描失败，错误码 " + errorCode, RED);
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                setStatus("蓝牙已连接，协商 MTU…", GREEN);
                currentMtu = 23;
                boolean requested = false;
                try {
                    requested = gatt.requestMtu(512);
                } catch (SecurityException ignored) {}
                if (!requested) {
                    try {
                        gatt.discoverServices();
                    } catch (SecurityException ignored) {}
                }
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                connected = false;
                writeCharacteristic = null;
                writing = false;
                synchronized (writeQueue) {
                    writeQueue.clear();
                }
                handler.removeCallbacks(sendLoop);
                setStatus("已断开，点击“扫描并连接”重试", RED);
                try {
                    gatt.close();
                } catch (Exception ignored) {}
            }
        }

        @Override
        public void onMtuChanged(BluetoothGatt gatt, int mtu, int status) {
            if (status == BluetoothGatt.GATT_SUCCESS && mtu > 23) currentMtu = mtu;
            try {
                gatt.discoverServices();
            } catch (SecurityException ignored) {}
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt gatt, int status) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                setStatus("发现服务失败，status=" + status, RED);
                return;
            }
            UUID serviceUuid = mode == MODE_AMBIENT ? AMBIENT_SERVICE : NUS_SERVICE;
            UUID writeUuid = mode == MODE_AMBIENT ? AMBIENT_WRITE : NUS_WRITE;
            BluetoothGattService service = gatt.getService(serviceUuid);
            if (service == null) {
                setStatus("设备上未找到目标服务，可能模式选错了", RED);
                return;
            }
            BluetoothGattCharacteristic wc = service.getCharacteristic(writeUuid);
            if (wc == null) {
                setStatus("未找到写入特征", RED);
                return;
            }
            writeCharacteristic = wc;

            if (mode == MODE_DASH) {
                BluetoothGattCharacteristic notify = service.getCharacteristic(NUS_NOTIFY);
                if (notify != null) {
                    try {
                        gatt.setCharacteristicNotification(notify, true);
                        BluetoothGattDescriptor descriptor = notify.getDescriptor(CCCD_UUID);
                        if (descriptor != null) {
                            descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                            gatt.writeDescriptor(descriptor);
                        }
                    } catch (SecurityException ignored) {}
                }
            }

            connected = true;
            setStatus("已连接 · " + (mode == MODE_AMBIENT ? "氛围灯模式" : "圆屏模式") + " · 正在发送", GREEN);
            handler.removeCallbacks(sendLoop);

            if (mode == MODE_DASH) {
                enqueueText("#Y,0123456789ABCDEF\n");
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (connected) {
                            enqueueText(buildDashFrame());
                        }
                    }
                }, 250);
            } else {
                enqueueWrite(currentAmbientPacket);
            }
            handler.postDelayed(sendLoop, 200);
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            writing = false;
            synchronized (writeQueue) {
                if (!writeQueue.isEmpty()) writeQueue.poll();
            }
            drainWriteQueue();
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (Build.VERSION.SDK_INT >= 21) {
            getWindow().setStatusBarColor(BG);
            getWindow().setNavigationBarColor(BG);
        }
        setContentView(buildUi());
        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        bluetoothAdapter = bm != null ? bm.getAdapter() : null;
        refreshAll();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        stopScanInternal();
        disconnectSilently();
        super.onDestroy();
    }

    private View buildUi() {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setFillViewport(true);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(18);
        root.setPadding(p, dp(20), p, dp(28));
        scroll.addView(root, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        TextView title = makeText("车况蓝牙模拟器", 26, TEXT, true);
        root.addView(title);

        TextView sub = makeText("第一阶段 · 手动模拟车况，通过 BLE 发给 ESP32", 13, MUTED, false);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(4);
        root.addView(sub, subLp);

        LinearLayout modeRow = makeRow();
        LinearLayout.LayoutParams modeLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        modeLp.topMargin = dp(18);
        root.addView(modeRow, modeLp);
        btnModeAmbient = makeButton("氛围灯", CARD, TEXT);
        btnModeDash = makeButton("圆屏", CARD, TEXT);
        addWeighted(modeRow, btnModeAmbient, 1f);
        addGap(modeRow, dp(10), true);
        addWeighted(modeRow, btnModeDash, 1f);
        btnModeAmbient.setOnClickListener(v -> switchMode(MODE_AMBIENT));
        btnModeDash.setOnClickListener(v -> switchMode(MODE_DASH));

        tvModeHint = makeText("", 12, MUTED, false);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hintLp.topMargin = dp(8);
        root.addView(tvModeHint, hintLp);

        LinearLayout connectRow = makeRow();
        LinearLayout.LayoutParams connectLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        connectLp.topMargin = dp(14);
        root.addView(connectRow, connectLp);
        btnScan = makeButton("扫描并连接", CYAN, Color.rgb(5, 18, 28));
        btnDisconnect = makeButton("断开", Color.rgb(45, 58, 76), TEXT);
        addWeighted(connectRow, btnScan, 2f);
        addGap(connectRow, dp(10), true);
        addWeighted(connectRow, btnDisconnect, 1f);
        btnScan.setOnClickListener(v -> beginConnect());
        btnDisconnect.setOnClickListener(v -> {
            disconnectSilently();
            setStatus("已断开", MUTED);
        });

        LinearLayout statusCard = makeCard();
        LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cardLp.topMargin = dp(14);
        root.addView(statusCard, cardLp);
        tvStatus = makeText("尚未连接", 13, MUTED, false);
        statusCard.addView(tvStatus);

        root.addView(sectionTitle("转向 / 双闪"));
        LinearLayout turnRow = makeRow();
        btnLeft = makeButton("左转", CARD, TEXT);
        btnRight = makeButton("右转", CARD, TEXT);
        btnHazard = makeButton("双闪", CARD, TEXT);
        btnTurnOff = makeButton("关闭", CARD, TEXT);
        addWeighted(turnRow, btnLeft, 1f);
        addGap(turnRow, dp(8), true);
        addWeighted(turnRow, btnRight, 1f);
        addGap(turnRow, dp(8), true);
        addWeighted(turnRow, btnHazard, 1f);
        addGap(turnRow, dp(8), true);
        addWeighted(turnRow, btnTurnOff, 1f);
        root.addView(turnRow);
        btnLeft.setOnClickListener(v -> setTurn(1));
        btnRight.setOnClickListener(v -> setTurn(2));
        btnHazard.setOnClickListener(v -> setTurn(3));
        btnTurnOff.setOnClickListener(v -> setTurn(0));

        LinearLayout steerHeader = makeSliderHeader("方向盘角度（氛围灯）", "0°", true);
        root.addView(steerHeader);
        tvSteer = (TextView) steerHeader.getTag();
        SeekBar sbSteer = makeSeekBar(1080, 540);
        root.addView(sbSteer);
        sbSteer.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                steer = progress - 540;
                tvSteer.setText(steer + "°");
                refreshPreview();
            }
        });
        LinearLayout steerQuick = makeRow();
        Button qLeft = makeButton("-300°", CARD, TEXT);
        Button qCenter = makeButton("回正", CARD, TEXT);
        Button qRight = makeButton("+300°", CARD, TEXT);
        addWeighted(steerQuick, qLeft, 1f);
        addGap(steerQuick, dp(8), true);
        addWeighted(steerQuick, qCenter, 1f);
        addGap(steerQuick, dp(8), true);
        addWeighted(steerQuick, qRight, 1f);
        root.addView(steerQuick);
        qLeft.setOnClickListener(v -> {
            steer = -300;
            sbSteer.setProgress(steer + 540);
        });
        qCenter.setOnClickListener(v -> {
            steer = 0;
            sbSteer.setProgress(540);
        });
        qRight.setOnClickListener(v -> {
            steer = 300;
            sbSteer.setProgress(steer + 540);
        });

        LinearLayout brakeHeader = makeSliderHeader("刹车", "0%", false);
        root.addView(brakeHeader);
        tvBrake = (TextView) brakeHeader.getTag();
        SeekBar sbBrake = makeSeekBar(100, 0);
        root.addView(sbBrake);
        sbBrake.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                brake = progress;
                tvBrake.setText(brake + "%");
                refreshPreview();
            }
        });

        LinearLayout throttleHeader = makeSliderHeader("油门", "0%", false);
        root.addView(throttleHeader);
        tvThrottle = (TextView) throttleHeader.getTag();
        SeekBar sbThrottle = makeSeekBar(100, 0);
        root.addView(sbThrottle);
        sbThrottle.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                throttle = progress;
                tvThrottle.setText(throttle + "%");
                refreshPreview();
            }
        });

        LinearLayout speedHeader = makeSliderHeader("车速（圆屏）", "0 km/h", false);
        root.addView(speedHeader);
        tvSpeed = (TextView) speedHeader.getTag();
        SeekBar sbSpeed = makeSeekBar(180, 0);
        root.addView(sbSpeed);
        sbSpeed.setOnSeekBarChangeListener(new SimpleSeekListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                speed = progress;
                tvSpeed.setText(speed + " km/h");
                refreshPreview();
            }
        });

        root.addView(sectionTitle("当前发送数据"));
        LinearLayout previewCard = makeCard();
        LinearLayout.LayoutParams previewLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        previewLp.topMargin = dp(2);
        root.addView(previewCard, previewLp);
        tvPreview = makeText("", 11, CYAN, false);
        tvPreview.setTypeface(Typeface.MONOSPACE);
        tvPreview.setMovementMethod(new ScrollingMovementMethod());
        tvPreview.setLineSpacing(dp(2), 1f);
        previewCard.addView(tvPreview);

        TextView note = makeText("说明：当前为第一阶段联调版，只手动模拟车况信号，不读取 BYD 实车 CAN/DiLink 数据；后续接入实车需要比亚迪开放平台权限或车端采集方案。", 11, MUTED, false);
        LinearLayout.LayoutParams noteLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        noteLp.topMargin = dp(14);
        root.addView(note, noteLp);

        return scroll;
    }

    private void switchMode(int newMode) {
        if (mode == newMode) return;
        mode = newMode;
        stopScanInternal();
        scanning = false;
        disconnectSilently();
        setStatus("已切换到" + (mode == MODE_AMBIENT ? "氛围灯模式" : "圆屏模式") + "，请重新连接", MUTED);
        refreshAll();
    }

    private void refreshAll() {
        if (btnModeAmbient == null) return;
        styleModeButton(btnModeAmbient, mode == MODE_AMBIENT);
        styleModeButton(btnModeDash, mode == MODE_DASH);
        tvModeHint.setText(mode == MODE_AMBIENT
                ? "设备名 CarDash-Ambient · 10 字节 A2 数据包"
                : "设备名 Yushu-Dash · NUS 文本帧（$V / #L）");
        refreshTurnButtons();
        refreshPreview();
    }

    private void styleModeButton(Button b, boolean selected) {
        b.setBackgroundTintList(ColorStateList.valueOf(selected ? CYAN : CARD));
        b.setTextColor(selected ? Color.rgb(5, 18, 28) : TEXT);
    }

    private void setTurn(int target) {
        if (target == 0) turnMode = 0;
        else turnMode = (turnMode == target) ? 0 : target;
        refreshTurnButtons();
        refreshPreview();
        if (connected) {
            if (mode == MODE_AMBIENT) {
                enqueueWrite(currentAmbientPacket);
            } else {
                enqueueText(buildDashFrame());
            }
        }
    }

    private void refreshTurnButtons() {
        styleTurnButton(btnLeft, turnMode == 1, AMBER);
        styleTurnButton(btnRight, turnMode == 2, AMBER);
        styleTurnButton(btnHazard, turnMode == 3, RED);
        styleTurnButton(btnTurnOff, turnMode == 0, CYAN);
    }

    private void styleTurnButton(Button b, boolean selected, int color) {
        if (b == null) return;
        b.setBackgroundTintList(ColorStateList.valueOf(selected ? color : CARD));
        b.setTextColor(selected ? Color.rgb(12, 18, 25) : TEXT);
    }

    private void refreshPreview() {
        currentAmbientPacket = buildAmbientPacket();
        if (tvPreview == null) return;
        if (mode == MODE_AMBIENT) {
            tvPreview.setText("模式：氛围灯\nHEX：" + toHex(currentAmbientPacket));
        } else {
            tvPreview.setText(buildDashFrame());
        }
    }

    private byte[] buildAmbientPacket() {
        byte[] p = new byte[10];
        p[0] = (byte) 0xA2;
        int flags = 0;
        if (turnMode == 3) flags |= 0x01;
        if (turnMode != 0) flags |= 0x02;
        if (brake > 0) flags |= 0x10;
        if (throttle > 0) flags |= 0x20;
        p[1] = (byte) flags;
        int side = 0;
        if (turnMode == 1 || turnMode == 3) side |= 0x01;
        if (turnMode == 2 || turnMode == 3) side |= 0x02;
        p[2] = (byte) side;
        p[3] = (byte) (steer & 0xFF);
        p[4] = (byte) ((steer >> 8) & 0xFF);
        p[5] = (byte) Math.max(0, Math.min(100, brake));
        p[6] = (byte) Math.max(0, Math.min(100, throttle));
        return p;
    }

    private String buildDashFrame() {
        int turnCode = 1;
        if (turnMode == 1) turnCode = 2;
        else if (turnMode == 2) turnCode = 4;
        else if (turnMode == 3) turnCode = 6;
        String l = String.format(Locale.US, "#L,0,1,1,60,%d,0,0\n", turnCode);
        String v = String.format(Locale.US,
                "$V,%.1f,%.1f,%d,%s,%d,%d,%d,%.1f,%d,%d,%d,%d,%d,%d,%.1f,%.1f,%d,%d,%d,%d,%d,%.2f,%.2f\n",
                (float) speed, 78.0f, 320, "D", 0,
                Math.max(0, Math.min(100, throttle)),
                Math.max(0, Math.min(100, brake)),
                -1.0f, -1, -1, -1, -1, -1, -1,
                -1.0f, -1.0f, -1, -1, -1, -1, -1, -1.0f, -1.0f);
        return l + v;
    }

    private void beginConnect() {
        if (bluetoothAdapter == null) {
            setStatus("这台设备没有蓝牙适配器", RED);
            return;
        }
        if (Build.VERSION.SDK_INT >= 31) {
            boolean scan = checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
            boolean conn = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
            if (!scan || !conn) {
                requestPermissions(new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT}, REQ_PERM);
                return;
            }
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQ_PERM);
                return;
            }
        }
        boolean enabled;
        try {
            enabled = bluetoothAdapter.isEnabled();
        } catch (SecurityException e) {
            enabled = false;
        }
        if (!enabled) {
            setStatus("请先打开蓝牙", AMBER);
            try {
                startActivityForResult(new Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_ENABLE_BT);
            } catch (Exception e) {
                Toast.makeText(this, "请手动打开系统蓝牙", Toast.LENGTH_SHORT).show();
            }
            return;
        }
        startScanInternal();
    }

    private void startScanInternal() {
        disconnectSilently();
        try {
            scanner = bluetoothAdapter.getBluetoothLeScanner();
        } catch (SecurityException e) {
            scanner = null;
        }
        if (scanner == null) {
            setStatus("蓝牙扫描器不可用，请确认系统蓝牙已开启", RED);
            return;
        }
        try {
            ScanSettings settings = new ScanSettings.Builder()
                    .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                    .build();
            scanner.startScan(null, settings, scanCallback);
            scanning = true;
            setStatus("正在扫描 " + (mode == MODE_AMBIENT ? AMBIENT_NAME : DASH_NAME) + " …", CYAN);
            handler.removeCallbacks(scanTimeout);
            handler.postDelayed(scanTimeout, 9000);
        } catch (SecurityException e) {
            scanning = false;
            setStatus("缺少蓝牙扫描权限", RED);
        }
    }

    private void stopScanInternal() {
        handler.removeCallbacks(scanTimeout);
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scanCallback);
            } catch (Exception ignored) {}
        }
        scanning = false;
    }

    private void connectDevice(BluetoothDevice device) {
        disconnectSilently();
        try {
            bluetoothGatt = device.connectGatt(this, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
            if (bluetoothGatt == null) {
                setStatus("连接失败：connectGatt 返回空", RED);
            }
        } catch (SecurityException e) {
            setStatus("缺少蓝牙连接权限", RED);
        }
    }

    private void disconnectSilently() {
        handler.removeCallbacks(sendLoop);
        connected = false;
        writing = false;
        writeCharacteristic = null;
        synchronized (writeQueue) {
            writeQueue.clear();
        }
        if (bluetoothGatt != null) {
            try {
                bluetoothGatt.disconnect();
                bluetoothGatt.close();
            } catch (Exception ignored) {}
            bluetoothGatt = null;
        }
    }

    private void enqueueText(String text) {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        int chunk = Math.max(20, currentMtu - 3);
        if (bytes.length <= chunk) {
            enqueueWrite(bytes);
            return;
        }
        for (int i = 0; i < bytes.length; i += chunk) {
            int end = Math.min(bytes.length, i + chunk);
            byte[] part = new byte[end - i];
            System.arraycopy(bytes, i, part, 0, part.length);
            enqueueWrite(part);
        }
    }

    private void enqueueWrite(byte[] data) {
        if (data == null || data.length == 0) return;
        synchronized (writeQueue) {
            if (writeQueue.size() >= 24) {
                writeQueue.poll();
            }
            writeQueue.add(data);
        }
        drainWriteQueue();
    }

    private void drainWriteQueue() {
        if (writing || !connected || writeCharacteristic == null) return;
        final byte[] next;
        synchronized (writeQueue) {
            next = writeQueue.peek();
            if (next == null) return;
        }
        writing = true;
        boolean ok = false;
        try {
            BluetoothGattCharacteristic wc = writeCharacteristic;
            if (Build.VERSION.SDK_INT >= 33) {
                int result = bluetoothGatt.writeCharacteristic(wc, next, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                ok = result == BluetoothGatt.GATT_SUCCESS;
            } else {
                wc.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
                wc.setValue(next);
                ok = bluetoothGatt.writeCharacteristic(wc);
            }
        } catch (Exception e) {
            ok = false;
        }
        if (!ok) {
            writing = false;
            synchronized (writeQueue) {
                writeQueue.poll();
            }
        }
    }

    private void setStatus(String msg, int color) {
        runOnUiThread(() -> {
            if (tvStatus != null) {
                tvStatus.setText(msg);
                tvStatus.setTextColor(color);
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_PERM) return;
        boolean allOk = grantResults.length > 0;
        for (int r : grantResults) {
            if (r != PackageManager.PERMISSION_GRANTED) allOk = false;
        }
        if (allOk) beginConnect();
        else setStatus("蓝牙权限被拒绝，无法扫描设备", RED);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_ENABLE_BT && resultCode == RESULT_OK) {
            beginConnect();
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private TextView makeText(String text, float sp, int color, boolean bold) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return tv;
    }

    private TextView sectionTitle(String text) {
        TextView tv = makeText(text, 14, TEXT, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(20);
        lp.bottomMargin = dp(10);
        tv.setLayoutParams(lp);
        return tv;
    }

    private LinearLayout makeRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private LinearLayout makeCard() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackgroundColor(CARD);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        return card;
    }

    private Button makeButton(String text, int bg, int fg) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        b.setTextColor(fg);
        b.setBackgroundTintList(ColorStateList.valueOf(bg));
        b.setPadding(dp(8), 0, dp(8), 0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        return b;
    }

    private void addWeighted(LinearLayout parent, View child, float weight) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight);
        parent.addView(child, lp);
    }

    private void addGap(LinearLayout parent, int width, boolean horizontal) {
        View gap = new View(this);
        if (horizontal) parent.addView(gap, new LinearLayout.LayoutParams(width, 1));
        else parent.addView(gap, new LinearLayout.LayoutParams(1, width));
    }

    private LinearLayout makeSliderHeader(String label, String value, boolean topMarginLarge) {
        LinearLayout row = makeRow();
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(topMarginLarge ? 18 : 14);
        lp.bottomMargin = dp(4);
        row.setLayoutParams(lp);
        TextView title = makeText(label, 13, TEXT, false);
        TextView val = makeText(value, 13, CYAN, true);
        row.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(val);
        row.setTag(val);
        return row;
    }

    private SeekBar makeSeekBar(int max, int progress) {
        SeekBar sb = new SeekBar(this);
        sb.setMax(max);
        sb.setProgress(progress);
        sb.setProgressTintList(ColorStateList.valueOf(CYAN));
        sb.setThumbTintList(ColorStateList.valueOf(CYAN));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(36));
        lp.bottomMargin = dp(2);
        sb.setLayoutParams(lp);
        return sb;
    }

    private static abstract class SimpleSeekListener implements SeekBar.OnSeekBarChangeListener {
        @Override
        public void onStartTrackingTouch(SeekBar seekBar) {}

        @Override
        public void onStopTrackingTouch(SeekBar seekBar) {}
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < data.length; i++) {
            if (i > 0) sb.append(' ');
            sb.append(String.format(Locale.US, "%02X", data[i] & 0xFF));
        }
        return sb.toString();
    }
}
