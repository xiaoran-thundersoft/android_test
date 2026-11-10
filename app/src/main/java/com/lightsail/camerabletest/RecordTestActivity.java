package com.lightsail.camerabletest;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.bluetooth.*;
import android.bluetooth.le.*;
import android.content.pm.PackageManager;
import android.os.*;
import android.media.MediaPlayer;
import android.widget.*;
import android.util.Log;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.CRC32;
import org.json.JSONObject;

/** Recording integrity receiver and reproducible 24-case throughput sweep. */
@SuppressLint("MissingPermission")
public final class RecordTestActivity extends Activity {
  private static final String TAG = "RecordBleTest";
  private static final UUID SERVICE = UUID.fromString("4746414e-0000-1000-8000-00805f9b34fb"),
                            TX = UUID.fromString("00005555-0000-1000-8000-00805f9b34fb"),
                            RX = UUID.fromString("00006666-0000-1000-8000-00805f9b34fb"),
                            CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService worker = Executors.newSingleThreadExecutor();
  private final Map<String, BluetoothDevice> devices = new LinkedHashMap<>();
  private final ArrayList<String> rows = new ArrayList<>();
  private ArrayAdapter<String> listAdapter;
  private TextView status, stats, results;
  private BluetoothAdapter adapter;
  private BluetoothLeScanner scanner;
  private volatile BluetoothGatt gatt;
  private BluetoothGattCharacteristic rx;
  private BluetoothDevice selected;
  private volatile int mtu = 23, txPhy = 0, rxPhy = 0;
  private volatile boolean ready, scanning, destroyed;
  private int requestedMtu = 517, requestedInterval = 6, requestedWindow = 6, sweepCase = -1;
  private long commandId = 1;
  private volatile boolean sweeping;
  private volatile int runGeneration;
  private int writeGeneration;
  private final ArrayDeque<RecordProtocol.WriteRequest> writes = new ArrayDeque<>();
  private RecordProtocol.WriteRequest inFlightWrite;
  private boolean writing;
  private long inFlightEndAckSession = -1;
  private final RecordProtocol.Metadata metadata = new RecordProtocol.Metadata();
  private long session = -1, bytes, notifications, notificationBytes, missing, duplicate, startNs;
  private int mode;
  private volatile boolean active;
  private boolean bad;
  private long metadataNotifications, metadataBytes, lastNotificationNs;
  private JSONObject pendingReport;
  private boolean endReceived, provisionalPass;
  private double pendingRate;
  private long endReceivedNs;
  private boolean endAckWriteConfirmed;
  private byte[] pendingResult;
  private CRC32 crc = new CRC32();
  private FileOutputStream output;
  private File sessionFile, oggFile;
  private OggOpusWriter ogg;
  private volatile File playableFile;
  private Button playButton;
  private MediaPlayer player;
  private int playbackGeneration;
  private double bestRate;
  private String bestCase = "尚无通过组合";
  private final Runnable ticker = new Runnable() {
    public void run() {
      if (destroyed)
        return;
      worker.execute(() -> renderStats());
      main.postDelayed(this, 1000);
    }
  };
  @Override
  public void onCreate(Bundle b) {
    super.onCreate(b);
    getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    adapter = ((BluetoothManager) getSystemService(BLUETOOTH_SERVICE)).getAdapter();
    LinearLayout root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    root.setPadding(24, 24, 24, 24);
    ScrollView scroll = new ScrollView(this);
    scroll.addView(root);
    setContentView(scroll);
    TextView title = new TextView(this);
    title.setText("录音 + Flash + BLE 2M 测试");
    title.setTextSize(21);
    root.addView(title);
    button(root, "扫描耳机", this::scan);
    ListView list = new ListView(this);
    listAdapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1, rows);
    list.setAdapter(listAdapter);
    root.addView(list, new LinearLayout.LayoutParams(-1, 300));
    list.setOnItemClickListener((p, v, pos, id) -> {
      selected = new ArrayList<>(devices.values()).get(pos);
      sweeping = false;
      requestedMtu = 517;
      connect();
    });
    button(root, "准备录音并发测试（然后按耳机业务按钮录音）", () -> {
      stopPlayback();
      sweeping = false;
      requestedInterval = 6;
      requestedWindow = 6;
      sendCommand(1);
    });
    button(root, "运行 24 组合满载测试（每组 60 秒）", () -> {
      if (selected == null) {
        show("先选择耳机");
        return;
      }
      stopPlayback();
      sweeping = true;
      sweepCase = 0;
      bestRate = 0;
      bestCase = "尚无通过组合";
      nextCase();
    });
    button(root, "停止测试", () -> {
      sweeping = false;
      sendCommand(3);
    });
    playButton = new Button(this);
    playButton.setText("播放已接收录音");
    playButton.setEnabled(false);
    playButton.setOnClickListener(v -> playRecording());
    root.addView(playButton);
    button(root, "停止播放", this::stopPlayback);
    status = new TextView(this);
    stats = new TextView(this);
    results = new TextView(this);
    root.addView(status);
    root.addView(stats);
    root.addView(results);
    show("接收文件与 JSON 报告保存在 APP 专属外部 files 目录。摄像头测试在上一页。");
    main.postDelayed(ticker, 1000);
  }
  private void button(LinearLayout l, String text, Runnable action) {
    Button b = new Button(this);
    b.setText(text);
    b.setOnClickListener(v -> action.run());
    l.addView(b);
  }
  private void stopPlayback() {
    playbackGeneration++;
    if (player != null) {
      player.release();
      player = null;
    }
  }
  private void playRecording() {
    File file = playableFile;
    if (file == null || active || sweeping) {
      show("录音完整接收并校验后才能播放");
      return;
    }
    stopPlayback();
    final int generation = playbackGeneration;
    MediaPlayer next = new MediaPlayer();
    player = next;
    next.setOnPreparedListener(p -> {
      if (!destroyed && player == p && generation == playbackGeneration) {
        p.start();
        show("播放中：" + file.getName());
      }
    });
    next.setOnCompletionListener(p -> {
      if (player == p) {
        stopPlayback();
        show("播放完成：" + file.getName());
      }
    });
    next.setOnErrorListener((p, what, extra) -> {
      if (player == p) {
        stopPlayback();
        show("播放失败：" + what + "/" + extra + "；原始录音及校验报告已保留");
      }
      return true;
    });
    try {
      next.setDataSource(file.getAbsolutePath());
      next.prepareAsync();
      show("正在准备播放…");
    } catch (IOException | RuntimeException e) {
      stopPlayback();
      show("播放失败：" + e.getMessage());
    }
  }
  private void show(String text) {
    main.post(() -> {
      if (!destroyed)
        status.setText(text);
    });
  }
  private void result(String text) {
    main.post(() -> {
      if (!destroyed)
        results.append(text + "\n");
    });
  }
  private boolean permitted() {
    return Build.VERSION.SDK_INT >= 31
        ? checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
            && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        : checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
  }
  private void scan() {
    if (!permitted()) {
      requestPermissions(Build.VERSION.SDK_INT >= 31
              ? new String[] {Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT}
              : new String[] {Manifest.permission.ACCESS_FINE_LOCATION},
          100);
      return;
    }
    if (adapter == null || !adapter.isEnabled()) {
      show("请打开蓝牙");
      return;
    }
    if (scanning)
      return;
    devices.clear();
    rows.clear();
    listAdapter.notifyDataSetChanged();
    scanner = adapter.getBluetoothLeScanner();
    scanner.startScan(scanCallback);
    scanning = true;
    main.postDelayed(this::stopScan, 10000);
    show("扫描中…");
  }
  private void stopScan() {
    if (scanning && scanner != null)
      scanner.stopScan(scanCallback);
    scanning = false;
  }
  @Override
  public void onRequestPermissionsResult(int code, String[] p, int[] r) {
    super.onRequestPermissionsResult(code, p, r);
    if (code == 100 && permitted())
      scan();
  }
  private final ScanCallback scanCallback = new ScanCallback() {
    @Override
    public void onScanResult(int type, ScanResult r) {
      main.post(() -> {
        BluetoothDevice d = r.getDevice();
        if (!devices.containsKey(d.getAddress())) {
          devices.put(d.getAddress(), d);
          rows.add((d.getName() == null ? "BLE" : d.getName()) + " " + d.getAddress());
          listAdapter.notifyDataSetChanged();
        }
      });
    }
    @Override
    public void onScanFailed(int error) {
      scanning = false;
      show("扫描失败 " + error);
    }
  };
  private void closeGatt() {
    writeGeneration++;
    ready = false;
    rx = null;
    writes.clear();
    writing = false;
    inFlightWrite = null;
    BluetoothGatt old = gatt;
    gatt = null;
    if (old != null) {
      old.disconnect();
      old.close();
    }
  }
  private void connect() {
    stopScan();
    closeGatt();
    mtu = 23;
    txPhy = rxPhy = 0;
    worker.execute(() -> failActive("重新连接"));
    show("连接 / 服务发现…");
    gatt = selected.connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE);
  }
  private boolean current(BluetoothGatt g) {
    return g == gatt && !destroyed;
  }
  private final BluetoothGattCallback callback = new BluetoothGattCallback() {
    @Override
    public void onConnectionStateChange(BluetoothGatt g, int s, int state) {
      if (!current(g))
        return;
      Log.i(TAG, "connection state=" + state + " status=" + s + " actualPhy=" + txPhy
          + "/" + rxPhy + " mtu=" + mtu);
      if (state == BluetoothProfile.STATE_CONNECTED && s == 0) {
        if (!g.discoverServices())
          show("服务发现未启动");
      } else if (state == BluetoothProfile.STATE_DISCONNECTED) {
        ready = false;
        worker.execute(() -> failActive("断连 status=" + s));
        main.post(() -> {
          sweeping = false;
          writeGeneration++;
          writes.clear();
          writing = false;
          inFlightWrite = null;
          show("断连，测试失败 " + s + "；请重新连接");
          g.close();
          if (gatt == g)
            gatt = null;
        });
      }
    }
    @Override
    public void onServicesDiscovered(BluetoothGatt g, int s) {
      if (!current(g))
        return;
      BluetoothGattService service = g.getService(SERVICE);
      rx = service == null ? null : service.getCharacteristic(RX);
      if (s != 0 || rx == null || service.getCharacteristic(TX) == null) {
        show("未发现测试 GATT 服务");
        return;
      }
      if (!g.requestMtu(requestedMtu))
        subscribe(g);
      main.postDelayed(() -> {
        if (current(g) && !ready)
          show("配置超时：MTU / CCCD 未完成，请重新连接");
      }, 15000);
    }
    @Override
    public void onMtuChanged(BluetoothGatt g, int m, int s) {
      if (!current(g))
        return;
      if (s == 0)
        mtu = m;
      subscribe(g);
    }
    @Override
    public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int s) {
      if (!current(g) || !CCCD.equals(d.getUuid()))
        return;
      if (s != 0) {
        show("CCCD 订阅失败 " + s);
        return;
      }
      ready = true;
      g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
      if (Build.VERSION.SDK_INT >= 26) {
        g.setPreferredPhy(BluetoothDevice.PHY_LE_2M, BluetoothDevice.PHY_LE_2M,
            BluetoothDevice.PHY_OPTION_NO_PREFERRED);
        g.readPhy();
      }
      show("通道就绪 MTU=" + mtu + "；等待实际 PHY 回调。录音需先准备，再用耳机业务按钮启动。");
      if (sweeping)
        main.postDelayed(() -> sendCommand(2), 1000);
    }
    @Override
    public void onPhyUpdate(BluetoothGatt g, int tx, int r, int s) {
      phy(g, tx, r, s);
    }
    @Override
    public void onPhyRead(BluetoothGatt g, int tx, int r, int s) {
      phy(g, tx, r, s);
    }
    @Override
    public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int s) {
      if (!current(g) || !RX.equals(c.getUuid()))
        return;
      main.post(() -> {
        if (!current(g) || !writing)
          return;
        RecordProtocol.WriteRequest completed = inFlightWrite;
        Log.i(TAG, "write callback status=" + s + " " + completed.identity()
            + " queue=" + writes.size());
        long ackSession = inFlightEndAckSession;
        writing = false;
        writeGeneration++;
        if (s != 0) {
          invalidateWrites(completed.identity() + " 写响应失败 status=" + s);

        } else {
          inFlightWrite = null;
          if (completed.completesArm())
            show("已准备录音并发测试：ARM所有片写响应完成；请按耳机业务按钮录音");
          if (ackSession >= 0)
            worker.execute(() -> {
              if (active && session == ackSession && endReceived) {
                endAckWriteConfirmed = true;
                if (pendingResult != null) {
                  try {
                    finishResult(pendingResult);
                  } catch (Exception e) {
                    sweeping = false;
                    failActive("RESULT报告失败 " + e.getMessage());
                  }
                }
              }
            });
          drainWrites();
        }
      });
    }
    @Override
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
      byte[] b = c.getValue();
      receive(g, c, b == null ? null : b.clone());
    }
    @Override
    public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] b) {
      receive(g, c, b.clone());
    }
  };
  private void phy(BluetoothGatt g, int tx, int r, int s) {
    if (current(g))
      Log.i(TAG, "PHY callback status=" + s + " tx=" + tx + " rx=" + r + " mtu=" + mtu);
    if (current(g) && s == 0) {
      txPhy = tx;
      rxPhy = r;
      show("实际 PHY TX=" + tx + " RX=" + r + " MTU=" + mtu
          + (tx == 2 && r == 2 ? "" : "；2M 验收不达标"));
    }
  }
  private void subscribe(BluetoothGatt g) {
    BluetoothGattCharacteristic tx = g.getService(SERVICE).getCharacteristic(TX);
    BluetoothGattDescriptor d = tx.getDescriptor(CCCD);
    if (d == null || !g.setCharacteristicNotification(tx, true)) {
      show("无法订阅通知");
      return;
    }
    d.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
    if (!g.writeDescriptor(d))
      show("CCCD写入未进入队列");
  }
  private void sendCommand(int op) {
    if (!ready) {
      show("通道尚未就绪");
      return;
    }
    enqueueMessage(RecordProtocol.COMMAND, commandId++,
        RecordProtocol.words(op, requestedMtu, requestedInterval, requestedWindow, 60000));
    show("等待命令写响应 op=" + op + " MTU=" + requestedMtu + " interval=" + requestedInterval
        + " window=" + requestedWindow);
    int generation = ++runGeneration;
    if (op == 2)
      main.postDelayed(() -> {
        if (sweeping && generation == runGeneration) {
          worker.execute(() -> {
            if (active)
              failActive("满载 START/END 超时");
          });
          sweeping = false;
          show("满载超时，停止组合扫描");
        }
      }, 75000);
  }
  private void enqueueMessage(int type, long sid, byte[] body) {
    main.post(() -> {
      if (!ready) {
        Log.i(TAG, "drop unsent COMMAND session=" + sid + "; reconnect required");
        return;
      }
      int max = mtu - 19;
      if (max <= 0) {
        show("MTU不足");
        return;
      }
      for (int offset = 0; offset < body.length; offset += max) {
        int end = Math.min(body.length, offset + max);
        RecordProtocol.WriteRequest request = new RecordProtocol.WriteRequest(
            RecordProtocol.frame(type, sid, offset,
                (offset == 0 ? 1 : 0) | (end == body.length ? 2 : 0),
                Arrays.copyOfRange(body, offset, end)),
            type == RecordProtocol.COMMAND ? (int) RecordProtocol.u32(body, 0) : 0);
        writes.add(request);
        Log.i(TAG, "enqueue " + request.identity() + " queue=" + writes.size());
      }
      drainWrites();
    });
  }
  private void ack(long sid, int phase) {
    main.post(() -> {
      if (!ready) {
        Log.i(TAG, "drop unsent ACK session=" + sid + " phase=" + phase
            + "; reconnect required");
        return;
      }
      RecordProtocol.WriteRequest request = new RecordProtocol.WriteRequest(
          RecordProtocol.frame(RecordProtocol.ACK, sid, phase, 3, new byte[0]), 0);
      writes.add(request);
      Log.i(TAG, "enqueue " + request.identity() + " queue=" + writes.size());
      drainWrites();
    });
  }
  private void drainWrites() {
    if (writing || writes.isEmpty() || !ready || gatt == null || rx == null)
      return;
    RecordProtocol.WriteRequest request = writes.remove();
    byte[] b = request.frame;
    inFlightWrite = request;
    BluetoothGatt sendingGatt = gatt;
    Log.i(TAG, "submit " + request.identity() + " queue=" + writes.size());
    rx.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
    rx.setValue(b);
    writing = true;
    inFlightEndAckSession = (b[3] == RecordProtocol.ACK && RecordProtocol.u32(b, 8) == 3)
        ? RecordProtocol.u32(b, 4)
        : -1;
    if (!sendingGatt.writeCharacteristic(rx)) {
      invalidateWrites("GATT拒绝写入 " + request.identity());
      return;
    }
    int generation = ++writeGeneration;
    main.postDelayed(() -> {
      if (current(sendingGatt) && writing && generation == writeGeneration)
        invalidateWrites("GATT请求写入5秒未完成 " + request.identity());
    }, 5000);
  }
  private void invalidateWrites(String reason) {
    ready = false;
    writing = false;
    writeGeneration++;
    writes.clear();
    inFlightWrite = null;
    sweeping = false;
    Log.i(TAG, "write invalidated " + reason + " actualPhy=" + txPhy + "/" + rxPhy
        + " mtu=" + mtu + "; reconnect required");
    worker.execute(() -> failActive(reason));
    show(reason + "；请重新连接");
  }
  private void receive(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] b) {
    if (!current(g) || !TX.equals(c.getUuid()) || b == null)
      return;
    worker.execute(() -> {
      if (current(g))
        handle(b);
    });
  }
  private void handle(byte[] b) {
    if (!RecordProtocol.valid(b)) {
      if (active) {
        bad = true;
        missing++;
      }
      return;
    }
    lastNotificationNs = System.nanoTime();
    int type = b[3] & 255;
    long sid = RecordProtocol.u32(b, 4);
    if (type != 1 && type != 2 && type != 3 && type != RecordProtocol.RESULT)
      return;
    try {
      if (type == 2) {
        if (!active || sid != session)
          return;
        if (endReceived)
          throw new IOException("END之后收到DATA");
        notifications++;
        notificationBytes += b.length;
        long offset = RecordProtocol.u32(b, 8);
        int count = b.length - 16;
        if (count == 0) {
          bad = true;
          return;
        }
        if (offset < bytes) {
          duplicate++;
          bad = true;
          return;
        }
        if (offset != bytes) {
          missing++;
          bad = true;
          return;
        }
        if (mode == 2)
          for (int i = 0; i < count; i++)
            if ((b[16 + i] & 255) != (int) (((offset + i) * 31 + 7) & 255)) {
              bad = true;
              break;
            }
        if (ogg != null)
          ogg.accept(Arrays.copyOfRange(b, 16, b.length), RecordProtocol.u16(b, 14));
        output.write(b, 16, count);
        crc.update(b, 16, count);
        bytes += count;
        return;
      }
      if ((RecordProtocol.u16(b, 14) & 1) != 0) {
        metadataNotifications = metadataBytes = 0;
      }
      metadataNotifications++;
      metadataBytes += b.length;
      byte[] body = metadata.accept(b);
      if (body == null)
        return;
      if (type == 1)
        start(sid, body);
      else if (active && sid == session) {
        notifications += metadataNotifications;
        notificationBytes += metadataBytes;
        if (type == RecordProtocol.END)
          end(body);
        else
          finishResult(body);
      }
    } catch (Exception e) {
      bad = true;
      sweeping = false;
      failActive("协议/文件错误: " + e.getMessage());
      show("测试失败: " + e.getMessage());
    }
  }
  private void start(long sid, byte[] b) throws IOException {
    if (b.length != 24)
      throw new IOException("START长度");
    failActive("新会话覆盖");
    session = sid;
    mode = (int) RecordProtocol.u32(b, 0);
    if (mode < 0 || mode > 4)
      throw new IOException("录音模式无效");
    bytes = notifications = notificationBytes = missing = duplicate = 0;
    bad = false;
    endReceived = false;
    pendingReport = null;
    pendingResult = null;
    endAckWriteConfirmed = false;
    crc = new CRC32();
    startNs = System.nanoTime();
    lastNotificationNs = startNs;
    notifications = metadataNotifications;
    notificationBytes = metadataBytes;
    File dir = getExternalFilesDir(null);
    if (dir == null)
      dir = getFilesDir();
    sessionFile = new File(
        dir, "record-" + System.currentTimeMillis() + "-" + sid + (mode == 2 ? ".bin" : ".opus"));
    active = true;
    output = new FileOutputStream(sessionFile);
    oggFile = null;
    playableFile = null;
    main.post(() -> {
      stopPlayback();
      playButton.setEnabled(false);
    });
    if (mode == 3 || mode == 4) {
      if (RecordProtocol.u32(b, 4) != 16000 || RecordProtocol.u32(b, 8) != 60)
        throw new IOException("不支持的录音格式");
      oggFile = new File(sessionFile.getPath() + ".ogg");
      ogg = new OggOpusWriter(new BufferedOutputStream(new FileOutputStream(oggFile)), 16000, (int) sid);
    }
    active = true;
    Log.i(TAG, "START session=" + sid + " mode=" + mode + " actualPhy=" + txPhy
        + "/" + rxPhy + " mtu=" + mtu);
    ack(sid, 1);
    show("START session=" + sid + " mode=" + mode + "；接收中");
  }
  private void end(byte[] b) throws Exception {
    if (b.length != 64 || endReceived)
      throw new IOException("END长度/重复END");
    long[] w = new long[16];
    for (int i = 0; i < 16; i++) w[i] = RecordProtocol.u32(b, i * 4);
    output.flush();
    output.close();
    output = null;
    endReceived = true;
    endReceivedNs = System.nanoTime();
    runGeneration++;
    long elapsed = Math.max(1, (System.nanoTime() - startNs) / 1000000);
    double rate = bytes * 1000.0 / elapsed;
    boolean integrity = bytes > 0
        && RecordProtocol.integrity(w, bytes, crc.getValue(), mode, bad, missing, duplicate);
    boolean phy = w[12] == 2 && w[13] == 2 && txPhy == 2 && rxPhy == 2;
    boolean configured =
        mode != 2 || (w[10] == requestedMtu && w[11] == requestedInterval && mtu == requestedMtu);
    boolean pass = integrity && phy && configured;
    JSONObject report = new JSONObject();
    report.put("session", session);
    report.put("mode", mode);
    report.put("pass", false);
    report.put("provisionalIntegrityPass", pass);
    report.put("resultPending", true);
    report.put("integrity", integrity);
    report.put("phy2m", phy);
    report.put("configurationAdopted", configured);
    report.put("appBytes", bytes);
    report.put("frameBoundaries", mode == 3 || mode == 4);
    report.put("playbackAvailable", false);
    report.put("appCrc32", crc.getValue());
    report.put("missing", missing);
    report.put("duplicate", duplicate);
    report.put("notifications", notifications);
    report.put("notificationBytes", notificationBytes);
    report.put("appElapsedMs", elapsed);
    report.put("payloadBytesPerSec", rate);
    report.put("notificationBytesPerSec", notificationBytes * 1000.0 / elapsed);
    report.put("requestedMtu", requestedMtu);
    report.put("requestedIntervalUnits", requestedInterval);
    report.put("requestedWindow", requestedWindow);
    report.put("androidTxPhy", txPhy);
    report.put("androidRxPhy", rxPhy);
    String[] names = {"producedBytes", "acceptedBytes", "flashBytes", "streamCrc32", "flashCrc32",
        "readbackCrc32", "submittedBytes", "errorFlags", "droppedBytes", "flashOpMaxMs", "mtu",
        "intervalUnits", "txPhy", "rxPhy", "txOctets", "firmwareElapsedMs"};
    for (int i = 0; i < 16; i++) report.put(names[i], w[i]);
    pendingReport = report;
    provisionalPass = pass;
    pendingRate = rate;
    writeReport(report);
    Log.i(TAG, "END session=" + session + " bytes=" + bytes + " crc=" + crc.getValue()
        + " provisionalPass=" + pass + " errorFlags=" + w[7]);
    ack(session, 3);
    if (ogg != null) {
      try {
        ogg.finish();
        pendingReport.put("oggFile", oggFile.getName());
      } catch (IOException e) {
        bad = true;
        provisionalPass = false;
        pendingReport.put("playbackError", e.getMessage());
        ogg.abort();
        oggFile = null;
      } finally {
        ogg = null;
      }
      writeReport(pendingReport);
    }
    show("END校验完成，等待固件RESULT确认END ACK；尚未判定通过");
  }
  private void finishResult(byte[] body) throws Exception {
    if (body.length != 8 || !endReceived || pendingReport == null)
      throw new IOException("RESULT长度/无END");
    if (!endAckWriteConfirmed) {
      pendingResult = body.clone();
      return;
    }
    long resultErrors = RecordProtocol.u32(body, 0);
    Log.i(TAG, "RESULT session=" + session + " errors=" + resultErrors
        + " endAckMs=" + RecordProtocol.u32(body, 4));
    long errors = resultErrors | pendingReport.getLong("errorFlags");
    boolean pass =
        RecordProtocol.finalPass(provisionalPass, endReceived, bad, errors, endAckWriteConfirmed);
    pendingReport.put("pass", pass);
    pendingReport.put("resultPending", false);
    pendingReport.put("resultErrorFlags", resultErrors);
    pendingReport.put("errorFlags", errors);
    pendingReport.put("endAckMs", RecordProtocol.u32(body, 4));
    pendingReport.put("totalNotificationBytes", notificationBytes);
    pendingReport.put("totalNotifications", notifications);
    boolean playable = mode != 2 && oggFile != null && pendingReport.getBoolean("integrity")
        && !bad && errors == 0;
    pendingReport.put("playbackAvailable", playable);
    writeReport(pendingReport);
    active = false;
    if (playable) {
      playableFile = oggFile;
      main.post(() -> {
        if (!destroyed)
          playButton.setEnabled(true);
      });
      result("录音可播放：" + oggFile.getName());
    } else if (mode == 0 || mode == 1) {
      result("旧固件未提供Opus帧边界，仅保存原始数据；请更新配套固件后重测");
    }
    result(
        String.format(Locale.US, "%s session=%d %d B %.0f B/s CRC=%08X error=%d END ACK=%d ms %s",
            pass ? "通过" : "失败", session, bytes, pendingRate, crc.getValue(), errors,
            RecordProtocol.u32(body, 4), pendingReport.getBoolean("phy2m") ? "" : "2M 验收不达标"));
    double rate = pendingRate;
    if (sweeping) {
      if (pass && rate > bestRate) {
        bestRate = rate;
        bestCase =
            "MTU=" + requestedMtu + " interval=" + requestedInterval + " window=" + requestedWindow;
      }
      main.postDelayed(() -> {
        if (sweeping) {
          sweepCase++;
          nextCase();
        }
      }, 1000);
    }
  }
  private void writeReport(JSONObject report) throws IOException {
    try (FileOutputStream f = new FileOutputStream(sessionFile.getPath() + ".json")) {
      f.write(report.toString(2).getBytes(java.nio.charset.StandardCharsets.UTF_8));
    } catch (org.json.JSONException e) {
      throw new IOException(e);
    }
  }
  private void failActive(String reason) {
    if (!active)
      return;
    bad = true;
    active = false;
    try {
      if (ogg != null) {
        ogg.abort();
        ogg = null;
      }
      if (output != null)
        output.close();
      output = null;
      JSONObject r = pendingReport == null ? new JSONObject() : pendingReport;
      r.put("pass", false);
      r.put("resultPending", false);
      r.put("reason", reason);
      r.put("session", session);
      r.put("appBytes", bytes);
      r.put("appCrc32", crc.getValue());
      writeReport(r);
    } catch (Exception ignored) {
    }
    Log.i(TAG, "session failed session=" + session + " reason=" + reason);
    result("失败 session=" + session + " " + reason);
  }
  private void renderStats() {
    if (!active)
      return;
    if (System.nanoTime() - (endReceived ? endReceivedNs : lastNotificationNs) > 15_000_000_000L) {
      failActive(endReceived ? "15秒未收到RESULT，END ACK未确认"
                             : "15秒未收到数据或END，录音连续性/结束校验失败");
      sweeping = false;
      return;
    }
    long ms = Math.max(1, (System.nanoTime() - startNs) / 1000000);
    String s = String.format(Locale.US,
        "接收 %d B | %d 通知 | 丢失 %d / 重复 %d\n有效载荷 %.0f B/s | 通知 %.0f B/s | CRC "
            + "%08X\n实际 PHY %d/%d MTU %d",
        bytes, notifications, missing, duplicate, bytes * 1000.0 / ms,
        notificationBytes * 1000.0 / ms, crc.getValue(), txPhy, rxPhy, mtu);
    main.post(() -> {
      if (!destroyed)
        stats.setText(s);
    });
  }
  private void nextCase() {
    if (sweepCase >= 24) {
      sweeping = false;
      result("24组合结束，最佳通过组合：" + bestCase + " " + Math.round(bestRate) + " B/s");
      return;
    }
    int[] intervals = {6, 12, 24}, windows = {1, 2, 4, 6};
    requestedMtu = sweepCase < 12 ? 247 : 517;
    requestedInterval = intervals[(sweepCase % 12) / 4];
    requestedWindow = windows[sweepCase % 4];
    if (sweepCase == 0 || sweepCase == 12) {
      connect();
    } else
      sendCommand(2);
  }
  @Override
  protected void onStop() {
    stopPlayback();
    super.onStop();
  }
  @Override
  protected void onDestroy() {
    stopPlayback();
    destroyed = true;
    sweeping = false;
    main.removeCallbacksAndMessages(null);
    stopScan();
    closeGatt();
    worker.execute(() -> failActive("Activity关闭"));
    worker.shutdown();
    super.onDestroy();
  }
}
