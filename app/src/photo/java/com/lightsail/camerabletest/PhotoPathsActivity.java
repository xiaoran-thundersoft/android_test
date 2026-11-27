package com.lightsail.camerabletest;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.*;
import android.util.Log;
import android.view.View;
import android.widget.*;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** 双连接照片实验台。主耳控制连接与所选照片连接各自维护 GATT 状态和写入队列。 */
@SuppressLint("MissingPermission")
public final class PhotoPathsActivity extends Activity {
    private static final String TAG = "PhotoPaths";
    private static final UUID CONTROL_SERVICE =
            UUID.fromString("4746414e-0000-1000-8000-00805f9b34fb");
    private static final UUID CONTROL_TX = UUID.fromString("00005555-0000-1000-8000-00805f9b34fb");
    private static final UUID CONTROL_RX = UUID.fromString("00006666-0000-1000-8000-00805f9b34fb");
    private static final UUID DIRECT_SERVICE =
            UUID.fromString("9477de01-ec3c-4976-b014-eee956ca0d29");
    private static final UUID DIRECT_TX = UUID.fromString("9477de02-ec3c-4976-b014-eee956ca0d29");
    private static final UUID DIRECT_RX = UUID.fromString("9477de03-ec3c-4976-b014-eee956ca0d29");
    private static final UUID BR_PHOTO_SERVICE =
            UUID.fromString("9477de11-ec3c-4976-b014-eee956ca0d29");
    private static final UUID BR_PHOTO_TX = UUID.fromString("9477de12-ec3c-4976-b014-eee956ca0d29");
    private static final UUID BR_PHOTO_RX = UUID.fromString("9477de13-ec3c-4976-b014-eee956ca0d29");
    private static final int DIRECT_ROUTE = 2;
    private static final int CLASSIC_ROUTE = 3;
    private static final String DIRECT_ADDRESS = "A0:90:B5:0C:64:9A";
    private static final UUID CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final String[] ROUTES = {
        "主耳 BLE 基线", "旧方案 1 · 副耳 TWS → 主耳 BLE", "方案 2 · 副耳独立 BLE", "方案 3 · GATT over BR/EDR"
    };
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Map<String, BluetoothDevice> devices = new LinkedHashMap<>();
    private final ArrayList<String> rows = new ArrayList<>();
    private final ArrayList<JSONObject> reports = new ArrayList<>();
    private BluetoothAdapter adapter;
    private BluetoothLeScanner scanner;
    private boolean scanning, destroyed;
    private int selected = -1, route = CLASSIC_ROUTE;
    private Spinner routeView, workload, triggerMode;
    private LinearLayout classicOptions;
    private EditText serviceInput, txInput, rxInput;
    private TextView status, result, controlState, dataState, instructions;
    private ImageView preview;
    private ArrayAdapter<String> deviceRows;
    private BluetoothLeScanner photoScanner;
    private boolean foreground;
    private AlertDialog devicePicker;
    private TextView selectedDevice;
    private Endpoint control, data;
    private Endpoint receiving;
    private BluetoothDevice lastClassicDevice;
    private boolean classicAutoReconnect;
    private int classicReconnectCount;
    private long receiveStart, lastProgress, lastTriggerNs, lastEndAckNs;
    private final Runnable classicReconnectTask =
            () -> {
                if (destroyed || !classicAutoReconnect || route != CLASSIC_ROUTE || lastClassicDevice == null) {
                    return;
                }
                if (data != null && !data.closed) return;
                try {
                    openClassicEndpoint(lastClassicDevice);
                } catch (IllegalArgumentException e) {
                    status.setText("BR/EDR 自动重连失败 " + e.getMessage());
                }
            };
    private JSONObject trial;
    private PhotoProtocol.Event completed;
    private final PhotoProtocol protocol = new PhotoProtocol();
    private final ExecutorService ioExecutor = Executors.newSingleThreadExecutor();
    private final Runnable scanTimeout = this::stopScan;
    private final Runnable receiveTimeout =
            () -> {
                if (receiving != null) receiving.fail("15 秒没有收到下一片照片数据或最终 ACK 确认");
            };

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        BluetoothManager manager = getSystemService(BluetoothManager.class);
        adapter = manager == null ? null : manager.getAdapter();
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(24, 24, 24, 24);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
        TextView title = label(root, "TWS 照片三路径验证");
        title.setTextSize(22);
        routeView = spinner(root, ROUTES);
        routeView.setSelection(CLASSIC_ROUTE);
        workload = spinner(root, new String[] {"无线空闲", "A2DP 播歌中（手动标记）"});
        instructions = label(root, "");
        label(root, "副耳照片地址 " + DIRECT_ADDRESS);
        button(root, "扫描 BLE 设备", this::scanWithPermission);
        classicOptions = new LinearLayout(this);
        classicOptions.setOrientation(LinearLayout.VERTICAL);
        root.addView(classicOptions);
        serviceInput = input(classicOptions, "经典照片服务 UUID", BR_PHOTO_SERVICE.toString());
        txInput = input(classicOptions, "照片通知 TX UUID", BR_PHOTO_TX.toString());
        rxInput = input(classicOptions, "照片回执 RX UUID", BR_PHOTO_RX.toString());
        button(classicOptions, "列出已配对 BT 设备", this::listBonded);
        button(classicOptions, "连接所选经典照片端", () -> connectSelected(false));
        triggerMode =
                spinner(
                        classicOptions,
                        new String[] {"真拍 res=0 qp=85", "样图 0", "样图 1", "样图 2"});
        button(classicOptions, "触发左耳拍照", () -> sendRemoteTrigger(1));
        button(classicOptions, "触发右耳拍照", () -> sendRemoteTrigger(2));
        button(classicOptions, "触发双耳同时拍照", () -> sendRemoteTrigger(3));
        deviceRows =
                new ArrayAdapter<>(this, android.R.layout.simple_list_item_single_choice, rows);
        button(root, "选择设备 · 可滚动查看全部", this::showDevicePicker);
        selectedDevice = label(root, "尚未选择设备");
        button(root, "连接所选主耳 · 保留控制连接", () -> connectSelected(true));
        button(
                root,
                "停止等待并断开照片连接",
                () -> {
                    classicAutoReconnect = false;
                    main.removeCallbacks(classicReconnectTask);
                    lastEndAckNs = 0;
                    lastTriggerNs = 0;
                    stopPhotoScan();
                    closeData();
                });
        controlState = label(root, "主耳控制连接尚未建立");
        dataState = label(root, "照片连接尚未建立");
        status = label(root, "连接主耳后，App 自动等待副耳拍照");
        result = label(root, "结果会保存在本应用 files/photo-results/，也可通过下方按钮分享报告。");
        preview = new ImageView(this);
        preview.setAdjustViewBounds(true);
        root.addView(preview, new LinearLayout.LayoutParams(-1, 400));
        button(
                root,
                "本轮停止并断开连接",
                () -> {
                    classicAutoReconnect = false;
                    main.removeCallbacks(classicReconnectTask);
                    lastEndAckNs = 0;
                    lastTriggerNs = 0;
                    stopPhotoScan();
                    failTrial("用户停止");
                    closeData();
                    if (control != null) control.close();
                    control = null;
                    updateState();
                });
        button(root, "分享本次启动以来的 JSON 报告", this::shareReports);
        routeView.setOnItemSelectedListener(
                new AdapterView.OnItemSelectedListener() {
                    public void onNothingSelected(AdapterView<?> parent) {}

                    public void onItemSelected(
                            AdapterView<?> parent, View v, int position, long id) {
                        if (route != position) {
                            classicAutoReconnect = false;
                            main.removeCallbacks(classicReconnectTask);
                            lastEndAckNs = 0;
                            lastTriggerNs = 0;
                            stopPhotoScan();
                            failTrial("切换测试路径");
                            closeData();
                            route = position;
                        }
                        updateInstructions();
                        startPhotoScan();
                    }
                });
        updateInstructions();
    }

    private TextView label(LinearLayout root, String text) {
        TextView v = new TextView(this);
        v.setText(text);
        v.setTextSize(15);
        v.setPadding(0, 12, 0, 8);
        root.addView(v);
        return v;
    }

    private void button(LinearLayout root, String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        root.addView(b);
        b.setOnClickListener(v -> action.run());
    }

    private Spinner spinner(LinearLayout root, String[] values) {
        Spinner s = new Spinner(this);
        s.setAdapter(
                new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, values));
        root.addView(s);
        return s;
    }

    private EditText input(LinearLayout root, String hint, String value) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setHint(hint);
        e.setText(value);
        root.addView(e);
        return e;
    }

    private void updateInstructions() {
        classicOptions.setVisibility(route == CLASSIC_ROUTE ? View.VISIBLE : View.GONE);
        String[] text = {
            "App 连接主耳后，在主耳串口执行 ble_photo_sample 0/1/2，真拍用 ble_camera_test 0 85 1。",
            "供旧版 TWS 中继固件复测。当前耳机固件的副耳照片命令使用方案 2。",
            "连接主耳后自动发现副耳 " + DIRECT_ADDRESS + "。两耳均可用 ble_photo_sample 1 测样图，"
                    + "或用 ble_camera_test 0 85 1 真拍。请依次在两耳触发，结果按实际收图通道记录。",
            "方案 3：无需先建立 BLE 控制连接，点击“列出已配对 BT 设备”并选择耳机连接 BR/EDR 照片服务（9477de11）。"
                    + "就绪后可用下方按钮或串口触发左/右/双耳拍照，副耳会主动切换为主耳传输。"
        };
        instructions.setText(text[route] + "\n方案 3 支持手机按钮远程触发或耳机串口触发。");
    }

    private boolean permissions() {
        if (Build.VERSION.SDK_INT >= 31)
            return checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN)
                            == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                            == PackageManager.PERMISSION_GRANTED;
        return checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    private boolean bluetoothReady() {
        if (!permissions()) {
            requestPermissions(
                    Build.VERSION.SDK_INT >= 31
                            ? new String[] {
                                Manifest.permission.BLUETOOTH_SCAN,
                                Manifest.permission.BLUETOOTH_CONNECT
                            }
                            : new String[] {Manifest.permission.ACCESS_FINE_LOCATION},
                    71);
            return false;
        }
        if (adapter == null || !adapter.isEnabled()) {
            status.setText("请开启手机蓝牙");
            return false;
        }
        return true;
    }

    // 独立弹窗由系统 ListView 管理滚动，避免与主页 ScrollView 争抢竖向手势。
    private void showDevicePicker() {
        if (destroyed || (devicePicker != null && devicePicker.isShowing())) return;
        AlertDialog picker =
                new AlertDialog.Builder(this)
                        .setTitle("选择设备（" + rows.size() + "）")
                        .setSingleChoiceItems(
                                deviceRows,
                                selected,
                                (dialog, position) -> {
                                    selected = position;
                                    selectedDevice.setText("已选设备\n" + rows.get(position));
                                    dialog.dismiss();
                                })
                        .setNegativeButton("返回", null)
                        .create();
        devicePicker = picker;
        picker.setOnDismissListener(
                dialog -> {
                    if (devicePicker == picker) devicePicker = null;
                });
        picker.show();
        picker.getListView().setVerticalScrollBarEnabled(true);
    }

    private void resetDeviceSelection() {
        if (devicePicker != null) devicePicker.dismiss();
        devices.clear();
        rows.clear();
        selected = -1;
        selectedDevice.setText("尚未选择设备");
        deviceRows.notifyDataSetChanged();
    }

    private void startPhotoScan() {
        if (!foreground
                || destroyed
                || route != DIRECT_ROUTE
                || !permissions()
                || scanning
                || photoScanner != null
                || data != null
                || control == null
                || !control.ready) return;
        try {
            BluetoothLeScanner next = adapter.getBluetoothLeScanner();
            if (next == null) throw new IllegalStateException("扫描器不可用");
            next.startScan(
                    Collections.singletonList(
                            new ScanFilter.Builder()
                                    .setServiceUuid(new ParcelUuid(DIRECT_SERVICE))
                                    .setDeviceAddress(DIRECT_ADDRESS)
                                    .build()),
                    new ScanSettings.Builder()
                            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                            .build(),
                    photoScan);
            photoScanner = next;
            status.setText("主耳已就绪，自动等待副耳拍照");
        } catch (RuntimeException e) {
            stopPhotoScan();
            status.setText("照片扫描失败 " + e.getMessage());
        }
    }

    private void stopPhotoScan() {
        BluetoothLeScanner previous = photoScanner;
        photoScanner = null;
        if (previous != null && permissions()) {
            try {
                previous.stopScan(photoScan);
            } catch (RuntimeException e) {
                Log.w(TAG, "停止照片扫描失败", e);
            }
        }
    }

    private final ScanCallback photoScan =
            new ScanCallback() {
                @Override
                public void onScanResult(int type, ScanResult result) {
                    long discovered = System.nanoTime();
                    main.post(
                            () -> {
                                if (!foreground
                                        || route != DIRECT_ROUTE
                                        || photoScanner == null
                                        || data != null
                                        || control == null
                                        || !control.ready) return;
                                BluetoothDevice device = result.getDevice();
                                if (!DIRECT_ADDRESS.equals(device.getAddress())) return;
                                stopPhotoScan();
                                Endpoint next =
                                        new Endpoint(
                                                false,
                                                BluetoothDevice.TRANSPORT_LE,
                                                DIRECT_SERVICE,
                                                DIRECT_TX,
                                                DIRECT_RX);
                                next.discoveredNs = discovered;
                                data = next;
                                next.open(device);
                                updateState();
                            });
                }

                @Override
                public void onScanFailed(int code) {
                    main.post(
                            () -> {
                                if (photoScanner == null) return;
                                stopPhotoScan();
                                status.setText("副耳照片扫描失败，状态 " + code);
                            });
                }
            };

    private void scanWithPermission() {
        if (!bluetoothReady()) return;
        stopPhotoScan();
        stopScan();
        resetDeviceSelection();
        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            status.setText("无法启动 BLE 扫描");
            return;
        }
        try {
            scanner.startScan(scan);
            scanning = true;
            main.postDelayed(scanTimeout, 10000);
            status.setText("扫描中，可在设备弹窗内上下滑动，选中后点击连接主耳");
            showDevicePicker();
        } catch (RuntimeException e) {
            status.setText("扫描失败 " + e.getMessage());
        }
    }

    private final ScanCallback scan =
            new ScanCallback() {
                @Override
                public void onScanResult(int type, ScanResult r) {
                    main.post(
                            () -> {
                                if (!destroyed && scanning)
                                    addDevice(r.getDevice(), "BLE RSSI " + r.getRssi());
                            });
                }

                @Override
                public void onScanFailed(int code) {
                    main.post(
                            () -> {
                                stopScan();
                                status.setText("扫描失败 " + code);
                            });
                }
            };

    private void addDevice(BluetoothDevice d, String source) {
        if (devices.containsKey(d.getAddress())) return;
        devices.put(d.getAddress(), d);
        rows.add(
                (d.getName() == null ? "未命名" : d.getName())
                        + "\n"
                        + d.getAddress()
                        + " · "
                        + source);
        deviceRows.notifyDataSetChanged();
        if (devicePicker != null) devicePicker.setTitle("选择设备（" + rows.size() + "）");
    }

    private void stopScan() {
        main.removeCallbacks(scanTimeout);
        if (scanning && scanner != null) {
            try {
                scanner.stopScan(scan);
            } catch (RuntimeException ignored) {
            }
        }
        scanning = false;
    }

    private void listBonded() {
        if (!bluetoothReady()) return;
        stopScan();
        resetDeviceSelection();
        for (BluetoothDevice d : adapter.getBondedDevices()) addDevice(d, "已配对 BT");
        deviceRows.notifyDataSetChanged();
        status.setText("选择已配对的耳机经典蓝牙端点");
        showDevicePicker();
    }

    private void openClassicEndpoint(BluetoothDevice device) {
        UUID svc = UUID.fromString(serviceInput.getText().toString().trim());
        UUID tx = UUID.fromString(txInput.getText().toString().trim());
        UUID rx = UUID.fromString(rxInput.getText().toString().trim());
        Endpoint endpoint =
                new Endpoint(false, BluetoothDevice.TRANSPORT_BREDR, svc, tx, rx);
        closeData();
        data = endpoint;
        endpoint.open(device);
        updateState();
    }

    private void sendRemoteTrigger(int targetMask) {
        if (route != CLASSIC_ROUTE) {
            status.setText("请先切换到方案 3 · GATT over BR/EDR");
            return;
        }
        if (data == null || !data.ready) {
            status.setText("BR/EDR 照片通道尚未就绪");
            return;
        }
        int mode = triggerMode == null ? 0 : triggerMode.getSelectedItemPosition();
        byte res = 0;
        byte qp = 85;
        byte sample = mode == 0 ? (byte) -1 : (byte) (mode - 1);
        byte[] cmd =
                new byte[] {(byte) 0x71, (byte) 0xCA, 2, 5, (byte) targetMask, res, qp, sample};
        lastTriggerNs = System.nanoTime();
        lastEndAckNs = 0;
        data.queue(
                cmd,
                () ->
                        status.setText(
                                "已确认远程拍照指令 mask="
                                        + targetMask
                                        + " mode="
                                        + (mode == 0 ? "真拍" : "样图" + sample)));
        status.setText("已下发远程拍照指令 mask=" + targetMask);
    }

    private void connectSelected(boolean primary) {
        if (!bluetoothReady()) return;
        if (!primary && route == DIRECT_ROUTE) {
            startPhotoScan();
            return;
        }
        stopPhotoScan();
        if (selected < 0 || selected >= devices.size()) {
            status.setText("请先选择设备");
            return;
        }
        if (!primary && route < 2) {
            status.setText("当前路径使用主耳控制连接，无需第二条手机连接");
            return;
        }
        if (!primary && route != CLASSIC_ROUTE && (control == null || !control.ready)) {
            status.setText("请先连接主耳并等控制通道就绪");
            return;
        }
        BluetoothDevice device = new ArrayList<>(devices.values()).get(selected);
        try {
            stopScan();
            failTrial("重新建立连接");
            if (!primary && route == CLASSIC_ROUTE) {
                lastClassicDevice = device;
                classicAutoReconnect = true;
                classicReconnectCount = 0;
                lastEndAckNs = 0;
                main.removeCallbacks(classicReconnectTask);
                openClassicEndpoint(device);
                return;
            }
            UUID svc =
                    primary
                            ? CONTROL_SERVICE
                            : UUID.fromString(serviceInput.getText().toString().trim());
            UUID tx = primary ? CONTROL_TX : UUID.fromString(txInput.getText().toString().trim());
            UUID rx = primary ? CONTROL_RX : UUID.fromString(rxInput.getText().toString().trim());
            Endpoint endpoint =
                    new Endpoint(
                            primary,
                            primary || route != CLASSIC_ROUTE
                                    ? BluetoothDevice.TRANSPORT_LE
                                    : BluetoothDevice.TRANSPORT_BREDR,
                            svc,
                            tx,
                            rx);
            if (primary) {
                closeData();
                if (control != null) control.close();
                control = endpoint;
            } else {
                closeData();
                data = endpoint;
            }
            endpoint.open(device);
            updateState();
        } catch (IllegalArgumentException e) {
            status.setText("UUID 或设备地址无效 " + e.getMessage());
        }
    }

    private boolean acceptsPhotosFrom(Endpoint endpoint) {
        if (endpoint == control) return route < 2 || route == DIRECT_ROUTE;
        return endpoint == data && route >= 2;
    }

    private void closeData() {
        if (data != null) {
            if (receiving == data) failTrial("照片连接关闭");
            data.close();
            data = null;
        }
        updateState();
    }

    private void updateState() {
        if (controlState == null) return;
        controlState.setText("主耳控制 · " + (control == null ? "未连接" : control.describe()));
        dataState.setText(
                "照片通道 · " + (route < 2 ? "使用主耳连接" : data == null ? "未连接" : data.describe()));
    }

    private final class PendingAck {
        final byte[] value;
        final Runnable confirmed;

        PendingAck(byte[] value, Runnable confirmed) {
            this.value = value;
            this.confirmed = confirmed;
        }
    }

    private final class Endpoint {
        final boolean primary;
        final int transport;
        final UUID service, txUuid, rxUuid;
        BluetoothGatt connection;
        BluetoothGattCharacteristic tx, rx;
        final ArrayDeque<PendingAck> writes = new ArrayDeque<>();
        final ArrayDeque<byte[]> earlyFrames = new ArrayDeque<>();
        PendingAck inflight;
        boolean ready, closed, subscribed, mtuKnown;
        int mtu = 23, txPhy, rxPhy;
        long connectNs, readyMs;
        long discoveredNs, connectedNs;
        boolean photoStarted;
        final Runnable operationTimeout = () -> fail("连接/发现/订阅超时");
        final Runnable ackTimeout = () -> fail("ACK 写响应超时");

        Endpoint(boolean primary, int transport, UUID service, UUID tx, UUID rx) {
            this.primary = primary;
            this.transport = transport;
            this.service = service;
            txUuid = tx;
            rxUuid = rx;
        }

        void open(BluetoothDevice device) {
            connectNs = System.nanoTime();
            try {
                connection =
                        device.connectGatt(PhotoPathsActivity.this, false, callback, transport);
                if (connection == null) {
                    fail("connectGatt 未返回连接");
                    return;
                }
                main.postDelayed(operationTimeout, 20000);
                status.setText("请求连接 " + describe());
            } catch (RuntimeException e) {
                fail("连接失败 " + e.getMessage());
            }
        }

        boolean current(BluetoothGatt g) {
            return g != null && !destroyed && !closed && connection == g;
        }

        String describe() {
            return (transport == BluetoothDevice.TRANSPORT_LE ? "请求 LE" : "请求 BR/EDR")
                    + (closed ? " · 已断开" : ready ? " · 就绪，建连 " + readyMs + " ms" : " · 准备中");
        }

        void close() {
            closed = true;
            ready = false;
            main.removeCallbacks(operationTimeout);
            main.removeCallbacks(ackTimeout);
            writes.clear();
            earlyFrames.clear();
            inflight = null;
            tx = null;
            rx = null;
            if (connection != null) {
                BluetoothGatt old = connection;
                connection = null;
                try {
                    old.disconnect();
                } finally {
                    old.close();
                }
            }
        }

        void fail(String reason) {
            if (closed) return;
            boolean reconnectClassic =
                    !primary
                            && route == CLASSIC_ROUTE
                            && classicAutoReconnect
                            && lastClassicDevice != null
                            && !destroyed
                            && classicReconnectCount < 10;
            if (receiving == this || (primary && route != CLASSIC_ROUTE && receiving != null))
                failTrial(reason);
            if (primary) {
                stopPhotoScan();
                if (route != CLASSIC_ROUTE && data != null && data.discoveredNs != 0) closeData();
            }
            if (discoveredNs != 0 && !photoStarted) {
                try {
                    JSONObject record = new JSONObject();
                    record.put("startedAtMs", System.currentTimeMillis());
                    record.put("path", ROUTES[DIRECT_ROUTE]);
                    record.put("success", false);
                    record.put("error", reason);
                    record.put(
                            "discoveryToFailureMs", (System.nanoTime() - discoveredNs) / 1000000);
                    store(record, null);
                } catch (Exception e) {
                    Log.w(TAG, "记录建连失败出错", e);
                }
            }
            close();
            if ((discoveredNs != 0 || route == CLASSIC_ROUTE) && data == this) data = null;
            if (reconnectClassic) {
                classicReconnectCount++;
                status.setText(
                        "BR/EDR 连接断开，200ms 后自动重连 (" + classicReconnectCount + "/10): " + reason);
                main.removeCallbacks(classicReconnectTask);
                main.postDelayed(classicReconnectTask, 200);
            } else {
                status.setText(reason);
            }
            updateState();
            if (discoveredNs != 0) startPhotoScan();
        }

        void subscribe() {
            // MTU 可能由系统提前通知。只有服务发现已校验并缓存 TX/RX 后才允许订阅。
            if (closed || connection == null || tx == null || rx == null || subscribed) return;
            BluetoothGattDescriptor cccd = tx.getDescriptor(CCCD);
            if (cccd == null || !connection.setCharacteristicNotification(tx, true)) {
                fail("照片 TX 缺少通知能力或 CCCD");
                return;
            }
            subscribed = true;
            Log.i(TAG, "CCCD write requested, primary=" + primary);
            cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            if (!connection.writeDescriptor(cccd)) fail("CCCD 写入被拒绝");
        }

        void queue(byte[] value, Runnable confirmed) {
            if (closed || !ready) {
                fail("ACK 通道未就绪");
                return;
            }
            writes.add(new PendingAck(value, confirmed));
            pump();
        }

        void pump() {
            if (closed || inflight != null || writes.isEmpty()) return;
            inflight = writes.remove();
            rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            rx.setValue(inflight.value);
            if (!connection.writeCharacteristic(rx)) {
                fail("ACK 无法进入 GATT 队列");
                return;
            }
            main.postDelayed(ackTimeout, 5000);
        }

        final BluetoothGattCallback callback =
                new BluetoothGattCallback() {
                    @Override
                    public void onConnectionStateChange(
                            BluetoothGatt g, int statusCode, int state) {
                        main.post(
                                () -> {
                                    if (!current(g)) return;
                                    if (statusCode != BluetoothGatt.GATT_SUCCESS
                                            || state == BluetoothGatt.STATE_DISCONNECTED) {
                                        fail("连接结束，GATT status=" + statusCode);
                                        return;
                                    }
                                    if (state != BluetoothGatt.STATE_CONNECTED) return;
                                    connectedNs = System.nanoTime();
                                    if (transport == BluetoothDevice.TRANSPORT_LE) {
                                        g.requestConnectionPriority(
                                                BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                                    }
                                    if (!g.discoverServices()) {
                                        fail("服务发现请求被拒绝");
                                    }
                                });
                    }

                    @Override
                    public void onServicesDiscovered(BluetoothGatt g, int code) {
                        main.post(
                                () -> {
                                    if (!current(g)) return;
                                    BluetoothGattService svc = g.getService(service);
                                    if (code != 0 || svc == null) {
                                        fail("未发现照片服务，需要对应路径固件，status=" + code);
                                        return;
                                    }
                                    tx = svc.getCharacteristic(txUuid);
                                    rx = svc.getCharacteristic(rxUuid);
                                    if (tx == null
                                            || rx == null
                                            || (tx.getProperties()
                                                            & BluetoothGattCharacteristic
                                                                    .PROPERTY_NOTIFY)
                                                    == 0
                                            || (rx.getProperties()
                                                            & BluetoothGattCharacteristic
                                                                    .PROPERTY_WRITE)
                                                    == 0) {
                                        fail("照片服务缺少 Notify TX 或可确认写入 RX");
                                        return;
                                    }
                                    // 经典 GATT 的 MTU 由 L2CAP 配置，跳过 LE 的 MTU/PHY 请求。
                                    Log.i(TAG, "Photo service discovered, primary=" + primary);
                                    // 提前收到的成功 MTU 结果可直接使用，避免重复发起协商。
                                    if (transport == BluetoothDevice.TRANSPORT_BREDR
                                            || mtuKnown
                                            || !g.requestMtu(517)) subscribe();
                                });
                    }

                    @Override
                    public void onMtuChanged(BluetoothGatt g, int value, int code) {
                        main.post(
                                () -> {
                                    if (!current(g)) return;
                                    if (code == 0) {
                                        mtu = value;
                                        mtuKnown = true;
                                    }
                                    Log.i(
                                            TAG,
                                            "MTU callback value="
                                                    + value
                                                    + " status="
                                                    + code
                                                    + " serviceReady="
                                                    + (tx != null && rx != null));
                                    subscribe();
                                });
                    }

                    @Override
                    public void onDescriptorWrite(
                            BluetoothGatt g, BluetoothGattDescriptor descriptor, int code) {
                        main.post(
                                () -> {
                                    if (!current(g)
                                            || !subscribed
                                            || ready
                                            || !CCCD.equals(descriptor.getUuid())) return;
                                    if (code != 0) {
                                        fail("订阅失败，status=" + code);
                                        return;
                                    }
                                    ready = true;
                                    readyMs = (System.nanoTime() - connectNs) / 1000000;
                                    main.removeCallbacks(operationTimeout);
                                    if (!primary && route == CLASSIC_ROUTE) {
                                        classicReconnectCount = 0;
                                    }
                                    if (discoveredNs != 0)
                                        main.postDelayed(operationTimeout, 15000);
                                    if (transport == BluetoothDevice.TRANSPORT_LE
                                            && Build.VERSION.SDK_INT >= 26) {
                                        main.postDelayed(
                                                () -> {
                                                    if (current(g)
                                                            && txPhy != BluetoothDevice.PHY_LE_2M) {
                                                        g.setPreferredPhy(
                                                                BluetoothDevice.PHY_LE_2M_MASK,
                                                                BluetoothDevice.PHY_LE_2M_MASK,
                                                                BluetoothDevice
                                                                        .PHY_OPTION_NO_PREFERRED);
                                                    }
                                                },
                                                200);
                                    }
                                    updateState();
                                    status.setText(
                                            discoveredNs != 0
                                                    ? "照片连接已就绪，等待副耳 JPEG"
                                                    : transport == BluetoothDevice.TRANSPORT_BREDR
                                                            ? "BR/EDR 照片通道已就绪，可触发左/右/双耳拍照"
                                                            : "测试通道已就绪，按页面提示在耳机串口触发照片");
                                    if (primary) startPhotoScan();
                                    while (!closed && ready && !earlyFrames.isEmpty()) {
                                        receive(Endpoint.this, earlyFrames.remove());
                                    }
                                });
                    }

                    @Override
                    public void onCharacteristicChanged(
                            BluetoothGatt g, BluetoothGattCharacteristic c) {
                        byte[] value = c.getValue();
                        final byte[] copy = value == null ? null : value.clone();
                        main.post(
                                () -> {
                                    if (current(g) && txUuid.equals(c.getUuid()))
                                        receive(Endpoint.this, copy);
                                });
                    }

                    @Override
                    public void onCharacteristicChanged(
                            BluetoothGatt g, BluetoothGattCharacteristic c, byte[] value) {
                        final byte[] copy = value == null ? null : value.clone();
                        main.post(
                                () -> {
                                    if (current(g) && txUuid.equals(c.getUuid()))
                                        receive(Endpoint.this, copy);
                                });
                    }

                    @Override
                    public void onCharacteristicWrite(
                            BluetoothGatt g, BluetoothGattCharacteristic c, int code) {
                        main.post(
                                () -> {
                                    if (!current(g)
                                            || !rxUuid.equals(c.getUuid())
                                            || inflight == null) return;
                                    main.removeCallbacks(ackTimeout);
                                    PendingAck done = inflight;
                                    inflight = null;
                                    if (code != 0) {
                                        fail("ACK 写入失败，status=" + code);
                                        return;
                                    }
                                    if (done.confirmed != null) done.confirmed.run();
                                    pump();
                                });
                    }

                    @Override
                    public void onPhyUpdate(BluetoothGatt g, int tx, int rxValue, int code) {
                        main.post(
                                () -> {
                                    if (current(g) && code == 0) {
                                        txPhy = tx;
                                        rxPhy = rxValue;
                                    }
                                });
                    }
                };
    }

    private void receive(Endpoint endpoint, byte[] frame) {
        if (endpoint.subscribed && !endpoint.ready && PhotoProtocol.isPhoto(frame)) {
            if (endpoint.earlyFrames.size() < 8) endpoint.earlyFrames.add(frame);
            return;
        }
        // 一次只处理一张照片，防止两条连接上的分片和回执串到同一个会话。
        if ((receiving != null && receiving != endpoint)
                || !acceptsPhotosFrom(endpoint)
                || !endpoint.ready
                || !PhotoProtocol.isPhoto(frame))
            return;
        if (route == DIRECT_ROUTE && (control == null || !control.ready)) {
            endpoint.fail("主耳控制连接已断开，本轮实验终止");
            return;
        }
        try {
            if (frame.length >= 4 && frame[3] == 1 && trial == null) {
                endpoint.photoStarted = true;
                receiveStart = System.nanoTime();
                lastProgress = receiveStart;
                receiving = endpoint;
                trial = new JSONObject();
                trial.put("startedAtMs", System.currentTimeMillis());
                trial.put("path", ROUTES[route == DIRECT_ROUTE && endpoint == control ? 0 : route]);
                trial.put("workload", workload.getSelectedItem().toString());
                trial.put(
                        "requestedTransport",
                        endpoint.transport == BluetoothDevice.TRANSPORT_BREDR ? "BR_EDR" : "LE");
                trial.put("pathVerifiedByFirmware", false);
                trial.put("pathEvidence", "需要配套固件日志中的物理耳、ACL 类型和连接句柄");
                trial.put("connectionReadyMs", endpoint.readyMs);
                trial.put(
                        "connectionAgeAtStartMs",
                        (System.nanoTime() - endpoint.connectNs) / 1000000);
                trial.put("setupIncludesScan", false);
                if (endpoint.discoveredNs != 0) {
                    trial.put(
                            "discoveryToConnectMs",
                            (endpoint.connectedNs - endpoint.discoveredNs) / 1000000);
                    trial.put(
                            "discoveryToReadyMs",
                            (endpoint.connectNs - endpoint.discoveredNs) / 1000000
                                    + endpoint.readyMs);
                    main.removeCallbacks(endpoint.operationTimeout);
                }
                trial.put(
                        "photoRequestToReceiveMs",
                        lastTriggerNs > 0
                                ? (receiveStart - lastTriggerNs) / 1000000.0
                                : JSONObject.NULL);
                trial.put(
                        "interPhotoGapMs",
                        lastEndAckNs > 0
                                ? (receiveStart - lastEndAckNs) / 1000000.0
                                : JSONObject.NULL);
                trial.put(
                        "androidMtu",
                        endpoint.transport == BluetoothDevice.TRANSPORT_BREDR
                                ? JSONObject.NULL
                                : endpoint.mtu);
                trial.put("controlOnlineAtStart", control != null && control.ready);
                trial.put("phone", Build.MANUFACTURER + " " + Build.MODEL);
                trial.put("androidApi", Build.VERSION.SDK_INT);
                trial.put("contentPass", false);
                trial.put("decodePass", false);
                trial.put("ackWriteConfirmed", false);
            }
            if (completed != null) throw new IllegalArgumentException("END 回执尚未确认时收到新数据");
            PhotoProtocol.Event event = protocol.accept(frame);
            if (trial == null || receiving != endpoint)
                throw new IllegalArgumentException("收到没有 START 的照片分片");
            trial.put("session", event.session);
            trial.put("earSide", (event.session & 0x8000) != 0 ? "R" : "L");
            if (event.type == 3) trial.put("bytes", event.size);
            trial.put("received", event.received);
            main.removeCallbacks(receiveTimeout);
            main.postDelayed(receiveTimeout, 15000);
            if (event.type == 1) {
                trial.put("protocolVersion", PhotoProtocol.VERSION);
                trial.put("firmwareMtu", PhotoProtocol.u16(frame, 10));
                status.setText(trial.getString("path") + " 收到 START，session=" + event.session);
            }
            if (event.type == 2 && System.nanoTime() - lastProgress >= 250000000L) {
                status.setText("已接收 " + event.received + " B");
                lastProgress = System.nanoTime();
            }
            if (event.type == 3) {
                trial.put("expectedCrc32", String.format(Locale.US, "%08X", PhotoProtocol.u32(frame, 10)));
                completed = event;
                double receiveMs = (System.nanoTime() - receiveStart) / 1000000.0;
                trial.put("receiveMs", receiveMs);
                trial.put(
                        "payloadRateBps",
                        receiveMs > 0 ? Math.round((event.size * 1000.0) / receiveMs) : 0);
                trial.put("crc32", String.format(Locale.US, "%08X", event.crc));
                trial.put("contentPass", event.valid);
                trial.put("androidTxPhy", endpoint.txPhy);
                trial.put("androidRxPhy", endpoint.rxPhy);
                final JSONObject record = trial;
                endpoint.queue(
                        event.ack,
                        () -> {
                            if (trial != record || completed != event) return;
                            try {
                                record.put("ackWriteConfirmed", true);
                                record.put(
                                        "ackConfirmedMs",
                                        (System.nanoTime() - receiveStart) / 1000000.0);
                            } catch (Exception e) {
                                endpoint.fail("报告保存失败 " + e.getMessage());
                                return;
                            }
                            lastEndAckNs = System.nanoTime();
                            main.removeCallbacks(receiveTimeout);
                            trial = null;
                            completed = null;
                            receiving = null;
                            status.setText(
                                    event.valid
                                            ? "整图 CRC 校验通过且 END ACK 写响应成功，正在保存结果"
                                            : "图片 CRC 或长度校验失败，已确认错误回执");
                            if (endpoint.discoveredNs != 0 && data == endpoint) {
                                closeData();
                                startPhotoScan();
                            }
                            ioExecutor.execute(() -> decodeAndStore(record, event));
                        });
            } else if (event.ack != null) endpoint.queue(event.ack, null);
        } catch (Exception e) {
            endpoint.fail("照片协议错误 " + e.getMessage());
        }
    }

    private void failTrial(String reason) {
        if (trial == null) return;
        JSONObject record = trial;
        Endpoint owner = receiving;
        trial = null;
        receiving = null;
        completed = null;
        main.removeCallbacks(receiveTimeout);
        protocol.reset();
        try {
            record.put("success", false);
            record.put("error", reason);
            store(record, null);
        } catch (Exception e) {
            if (!destroyed) result.setText("保存失败会话出错 " + e.getMessage());
        }
        if (owner != null) owner.close();
        if (!destroyed) {
            status.setText("本轮失败 " + reason + "，请重新连接后测试");
            updateState();
        }
    }

    private File resolveResultDir() {
        File directory = getExternalFilesDir("photo-results");
        if (directory == null) directory = new File(getFilesDir(), "photo-results");
        if (!directory.isDirectory() && !directory.mkdirs())
            throw new IllegalStateException("无法创建照片结果目录");
        return directory;
    }

    private String writeResultFiles(JSONObject record, byte[] jpeg) throws Exception {
        File directory = resolveResultDir();
        String id = record.getLong("startedAtMs") + "-" + System.nanoTime();
        if (jpeg != null) {
            File file = new File(directory, id + ".jpg");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(jpeg);
            }
            record.put("jpegFile", file.getName());
        }
        String serialized = record.toString(2);
        try (FileOutputStream out = new FileOutputStream(new File(directory, id + ".json"))) {
            out.write(serialized.getBytes(StandardCharsets.UTF_8));
        }
        return serialized;
    }

    private void decodeAndStore(JSONObject record, PhotoProtocol.Event event) {
        Bitmap bitmap = null;
        if (event.valid) {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(event.jpeg, 0, event.jpeg.length, bounds);
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / options.inSampleSize > 1024)
                options.inSampleSize *= 2;
            bitmap = BitmapFactory.decodeByteArray(event.jpeg, 0, event.jpeg.length, options);
        }
        final Bitmap decoded = bitmap;
        try {
            record.put("decodePass", decoded != null);
            record.put("success", event.valid && decoded != null);
            final String serialized = writeResultFiles(record, event.valid ? event.jpeg : null);
            main.post(
                    () -> {
                        if (destroyed) return;
                        if (decoded != null) preview.setImageBitmap(decoded);
                        reports.add(record);
                        result.setText(summary() + "\n本轮\n" + serialized);
                        status.setText(
                                event.valid
                                        ? "整图 CRC 校验通过且 END ACK 写响应成功，实测路径见固件日志"
                                        : "图片 CRC 或长度校验失败，已确认错误回执");
                    });
        } catch (Exception e) {
            main.post(
                    () -> {
                        if (!destroyed) result.setText("后台保存报告失败 " + e.getMessage());
                    });
        }
    }

    private void store(JSONObject record, byte[] jpeg) throws Exception {
        String serialized = writeResultFiles(record, jpeg);
        reports.add(record);
        result.setText(summary() + "\n本轮\n" + serialized);
    }

    private String summary() {
        Map<String, List<Double>> groups = new LinkedHashMap<>();
        Map<String, Integer> attempts = new LinkedHashMap<>();
        for (JSONObject r : reports) {
            String key =
                    r.optString("path")
                            + " / "
                            + r.optString("workload")
                            + " / "
                            + r.optInt("bytes")
                            + " B / "
                            + r.optString("expectedCrc32", "未取得 START 元数据");
            Integer count = attempts.get(key);
            attempts.put(key, count == null ? 1 : count + 1);
            if (!groups.containsKey(key)) {
                groups.put(key, new ArrayList<>());
            }
            if (r.optBoolean("success")) groups.get(key).add(r.optDouble("receiveMs"));
        }
        StringBuilder text = new StringBuilder("本次启动已记录 " + reports.size() + " 张照片会话\n");
        for (String key : attempts.keySet()) {
            List<Double> values = groups.get(key);
            Collections.sort(values);
            int n = values.size();
            text.append(key).append("\n成功 ").append(n).append('/').append(attempts.get(key));
            if (n > 0) {
                double p50 =
                        n % 2 == 0
                                ? (values.get(n / 2 - 1) + values.get(n / 2)) / 2
                                : values.get(n / 2);
                double p95 = values.get((int) Math.ceil(n * .95) - 1);
                text.append(String.format(Locale.US, "，接收 P50 %.1f ms，P95 %.1f ms", p50, p95));
            }
            text.append('\n');
        }
        return text.toString();
    }

    private void shareReports() {
        if (reports.isEmpty()) {
            status.setText("本次启动尚无照片报告");
            return;
        }
        org.json.JSONArray all = new org.json.JSONArray();
        for (JSONObject r : reports) all.put(r);
        Intent intent = new Intent(Intent.ACTION_SEND);
        intent.setType("text/plain");
        intent.putExtra(Intent.EXTRA_TEXT, all.toString());
        startActivity(Intent.createChooser(intent, "分享照片测试报告"));
    }

    @Override
    protected void onStart() {
        super.onStart();
        foreground = true;
        startPhotoScan();
    }

    @Override
    protected void onStop() {
        foreground = false;
        stopPhotoScan();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        classicAutoReconnect = false;
        main.removeCallbacks(classicReconnectTask);
        stopPhotoScan();
        if (devicePicker != null) devicePicker.dismiss();
        failTrial("测试页面关闭");
        stopScan();
        if (data != null) data.close();
        if (control != null) control.close();
        ioExecutor.shutdownNow();
        main.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
