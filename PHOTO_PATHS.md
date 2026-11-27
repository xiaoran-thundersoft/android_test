# TWS 照片三路径 Android 测试端

本分支 `poc/tws-photo-paths` 提供独立照片测试入口，包名 `com.lightsail.camerabletest.photos`，可与音频测试 App 同时安装。本分支仅将照片入口和照片协议编入 APK，原音频源码保留在仓库。
安装包为新构建的 `app/build/outputs/apk/debug/app-debug.apk`，应用名为“TWS 照片预研”。

## 测试步骤

1. 打开 App，授予蓝牙权限。选择测试路径和无线空闲/A2DP 工况，后者由测试者确认手机确实在播歌。
2. 扫描 BLE 后自动弹出设备选择列表，可上下滑动查看全部设备。选中主耳后，主页显示其名称和地址，再点击“连接所选主耳”。可用“选择设备”按钮重新打开列表。等待主耳控制通道就绪。
3. 按下表连接照片端，再从对应耳机串口发起样图或真拍。

| 页面路径 | 手机连接方式 | 耳机侧操作和前提 |
| --- | --- | --- |
| 主耳 BLE 基线 | 主耳控制连接同时接收照片 | 主耳 `ble_photo_sample 0/1/2` 或 `ble_camera_test 2 75 1` |
| 方案 1 | 保持主耳连接 | 副耳 `photo_relay on`，等待握手后 `ble_photo_sample 0/1/2` 或真拍 |
| 方案 2 | 保持主耳连接，再扫描并选中副耳照片广播，点击“连接所选照片端” | 固件必须已实现独立身份和照片服务。当前 photo_tws_baseline 固件尚未实现此通道。可在页面填配套固件的 Service/TX/RX UUID |
| 方案 3 | 保持主耳连接，点击“列出已配对 BT 设备”，选择真实经典端点，再连接照片端 | 固件必须已启用经典 GATT 照片服务。当前 photo_tws_baseline 固件尚未实现此通道。App 显式请求 TRANSPORT_BREDR，跳过 LE MTU/PHY 请求 |

默认 Service/TX/RX 为 `4746414e-0000-1000-8000-00805f9b34fb`、`00005555-0000-1000-8000-00805f9b34fb`、`00006666-0000-1000-8000-00805f9b34fb`。

方案 2/3 使用第二条独立 BluetoothGatt，连接照片端时保留主耳控制连接。
重新连接主耳或切换路径会终止当前照片会话。主耳断开时，正在进行的第二通道照片会话也判为失败。
“仅断开照片连接”可反复测试手动按需连接。当前协议没有副耳 PHOTO_READY 自动发现消息和 App 拍照命令，因此照片仍由串口触发。
BLE 设备列表和已配对 BT 列表是调试用端点列表，主耳和照片端的状态在同一页面显示。

## 协议与成功条件

沿用 CA71 v1 的 START/DATA/END/ACK 协议。接收上限为 512 KiB，按 START 的 PRN 数量应答，最终不足一个窗口时也应答。
检测序号会话、字节偏移、分片长度、完整照片长度和 CRC32，最终解码 JPEG 并预览。
ACK 使用有响应写入，每条连接各自串行排队，下一条 ACK 等待 `onCharacteristicWrite`。
ACK 在 5 秒内没有写响应、接收 15 秒没有进展、断连、切换路径或用户停止均产生失败记录。
最终成功要求完整字节/CRC、JPEG 解码以及 END ACK 的写响应全部成功。
固件是否实际收到 END ACK，仍以对应串口的成功结果为依据。

## 计时与结果

每个有 START 的会话在本应用 `files/photo-results/` 保存一个 JSON，完整校验的 JPEG 另存为 JPG。
可以点击“分享 JSON 报告”，或者在安装 debug 包后通过 adb 获取文件。

```sh
adb pull /sdcard/Android/data/com.lightsail.camerabletest.photos/files/photo-results/
```

- `receiveMs` 从收到 START 到完整内容 CRC 校验完成，主要用于比较照片接收时延。
- `ackConfirmedMs` 从 START 到 Android 收到 END ACK 写响应。
- `connectionReadyMs` 从调用 connectGatt 到 CCCD 写成功，包含建连、服务发现和订阅，扫描不在其中。
- `connectionAgeAtStartMs` 表示收到本张照片时连接已经存在多久，不能把多张照片都算成冷建连。
- `photoRequestToReceiveMs` 为 null，因为当前固件不支持 App 发拍照命令。界面不会把 START 接收时延当作拍照总时延。
- LE 记录 Android 实际 MTU 和 PHY 更新结果，PHY 为 0 时表示尚未取得结果。BR/EDR 的 MTU 从固件 START 元数据辅助查看。
- 页面按路径、手动工况、照片长度和预期 CRC 分组，统计本次启动内的成功/失败数和接收 P50/P95，P95 采用最近秩法。
- JSON 含 `requestedTransport` 和 `pathVerifiedByFirmware=false`。原协议未包含实际物理耳、转发路径和 ACL 句柄，需结合固件日志证明路径，App 选项本身不能证明副耳直传或经典承载成功。

首次配对由系统执行。独立照片身份的配对持久化与双耳换主后的复用，需由相应固件实现并做实机验证。

## 编译和协议测试

沿用 JDK 17、Gradle 8.7、Android SDK 35。

```sh
gradle --no-daemon :app:assembleDebug :app:lintDebug
javac -d /tmp/photo-protocol-tests app/src/photo/java/com/lightsail/camerabletest/PhotoProtocol.java tests/PhotoProtocolTest.java
java -cp /tmp/photo-protocol-tests PhotoProtocolTest
```

协议测试包括已知 CRC、MTU 23 下的分片、最终半窗口、损坏数据、提前 END、超长图片、重复/缺失偏移及不匹配会话。
APK 编译和协议测试不替代真实手机、双耳照片、ANCS、音频共存和换主测试。

## v2.2 连接时序修复

apk.log 中的两次崩溃均为 MTU 回调早于服务发现完成，订阅方法访问空的 BluetoothGattService。
本版先记录 MTU，在服务发现完成并确认 TX/RX 特征后才写 CCCD，重复 MTU 回调不会重复订阅。
收到提前成功的 MTU 结果时直接使用该结果。新增 PhotoPaths 日志记录 MTU、服务发现和 CCCD 提交顺序。

```sh
JAVA_HOME=/path/to/jdk17 python3 tests/test_photo_connection_order.py
```

此回归测试提取 Activity 的实际 subscribe/onServicesDiscovered/onMtuChanged 方法，在主机替身环境覆盖提前 MTU、服务先到、重复事件、失败 MTU、缺失服务/特征、经典 GATT 和旧连接事件。
该检查不替代手机蓝牙栈实机连接验证。
