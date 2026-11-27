# 当前照片三路径预研分支

当前启动页为“TWS 照片预研”，使用独立包名，可与音频测试 App 同时安装。
新界面、三条路径、固件前提与计时口径见 [PHOTO_PATHS.md](PHOTO_PATHS.md)。

以下保留原相机和录音页面的历史说明。

# Camera BLE Test APK

Standalone Android receiver for the earphone `camera_ble_test` eShell command.

It scans BLE devices, connects to the firmware interaction service, requests MTU 517,
subscribes to notifications, rebuilds one JPEG in RAM, verifies CRC-32, and writes the
START/DATA/END acknowledgements required by the earphone firmware.

## Test procedure

1. Install `app-debug.apk`, grant Bluetooth permissions, then turn on Bluetooth.
2. Tap **扫描耳机**, select the intended earphone, and wait for **测试通道已就绪**.
3. In the earphone eShell, run `camera_ble_test 2 75 1`.
4. The APK displays image bytes, APP receive duration, APP receive throughput, and CRC.
   The earphone `[CAM_BLE_TEST]` line is the authoritative end-to-end measurement because
   it ends only after the APP END ACK has been received.

## BLE service

| Item | UUID |
|---|---|
| Service | `4746414e-0000-1000-8000-00805f9b34fb` |
| Earphone -> APP Notification | `00005555-0000-1000-8000-00805f9b34fb` |
| APP -> Earphone Write ACK | `00006666-0000-1000-8000-00805f9b34fb` |

The protocol is documented in the firmware repository at
`vendor/lightsail/apps/app_camera/camera_ble_test_protocol.md`.

## Recording + Flash + BLE 2M test

The first page retains the camera receiver. Open **录音 / Flash / BLE 2M 并发测试**
for the new `0xA071` v1 test protocol (independent of camera `0xCA71`).

1. Scan, select the earphone and wait for the channel to be ready. The APK discovers
   services, requests MTU, writes CCCD, then requests high connection priority and
   TX/RX 2M. PHY callbacks show actual results; a request alone is not a pass.
2. Tap **准备录音并发测试**, wait for **ARM所有片写响应完成**, then start/stop
   headset or HFP recording using the existing earphone business controls. The APK does not start/stop business recording.
3. START and END metadata are reassembled even with MTU 23. DATA is written on a
   background executor with running CRC32. Missing/duplicate offsets, bad framing,
   write errors and disconnects fail the session.
4. Each session retains raw concatenated Opus bytes (`.opus`, no container) and a
   `.json` report for byte/CRC comparison. Paired playback firmware additionally
   advertises framed headset/HFP modes 3/4 and produces `.opus.ogg` for playback.
   After complete END/RESULT and successful END-ACK write response, verified audio
   enables **播放已接收录音**; **停止播放** stops it. Playback is unavailable during
   reception/speed tests and stops when leaving the screen or starting a new session.
   Failed, partial or legacy mode-0/1 streams cannot be played. A 2M negotiation
   failure still fails 2M acceptance, but otherwise verified audio remains playable. A LIMIT or other firmware
   error flag fails strict acceptance even when the accepted prefix is complete.
5. A pass requires produced/accepted/submitted/APP byte counts and stream CRC32 to
   agree; recording additionally requires Flash byte count, write CRC and readback
   CRC to agree; both Android actual PHY and firmware actual PHY must be TX/RX 2M.

**运行 24 组合满载测试** runs MTU 247/517 × connection interval 6/12/24 units
(7.5/15/30 ms) × in-flight window 1/2/4/6, 60 seconds per combination. The two MTU
groups use fresh connections because MTU cannot be reduced on the same connection.
Android 14 may force MTU 517; the requested 247 cases are reported as not adopted and
cannot win. Full-load DATA validates the deterministic `(offset * 31 + 7) & 255`
pattern, does not write earphone Flash, and saves a binary file and JSON report.
The highest rate among integrity-valid, actual-2M, actually adopted configurations
is shown. Local END reception throughput includes END metadata/Flash readback delay;
the firmware RESULT frame provides END-ACK completion duration. END produces a
provisional JSON report (`pass=false`, `resultPending=true`), then the APP queues
END ACK. Only a complete RESULT (type 6: error flags and END-ACK milliseconds)
plus a successful Android END-ACK write response can finalize a pass and qualify
a best throughput combination. Control/ACK writes use WRITE_TYPE_DEFAULT, advance
only on onCharacteristicWrite, and fail on a 5-second timeout. Missing RESULT
for 15 seconds or an ACK write failure fails the session. Firmware and APP error
flags are merged before final acceptance. CRC failure still sends END ACK so the
firmware can terminate; ACK alone is not an APP integrity pass.

**停止测试** stops only the test side channel, not the underlying business recorder.
A disconnect or Activity close produces a failed partial-session report. No session
resumes automatically. Reports include notification bytes and payload bytes separately.
No physical-device throughput or audio-continuity results are claimed by this code.

## Build and protocol regression checks

Use JDK 17, Gradle 8.7, Android SDK platform 35 and build tools 35.0.0:

```sh
gradle --no-daemon assembleDebug
javac -d /tmp/record-protocol-tests app/src/main/java/com/lightsail/camerabletest/RecordProtocol.java tests/RecordProtocolTest.java
java -cp /tmp/record-protocol-tests com.lightsail.camerabletest.RecordProtocolTest
```

APK: `app/build/outputs/apk/debug/app-debug.apk`. Protocol checks cover MTU-23
fragment assembly, out-of-order metadata, malformed lengths, unsigned session IDs,
known CRC32, byte-count/CRC mismatches, all firmware error flags and duplicates/gaps.
Hardware tests still required: short/long headset and HFP recordings, 20 start/stop
cycles, tail block, queue overflow, CCCD cancellation, disconnect, capacity limit,
2M rejection and full-load sweep. On a debug installation reports can be copied with
`adb pull /sdcard/Android/data/com.lightsail.camerabletest/files/`.

## Write-response diagnostics

Recording tests emit `RecordBleTest` logcat entries for COMMAND/START_ACK/END_ACK
queueing, submission and write-response status, START/END/RESULT, disconnect status,
and actual PHY/MTU. No device addresses or audio payloads are logged. A missing ATT
write response is reported with the outstanding message type, logical command op,
session and fragment offset. All ARM fragments require successful write responses
before the UI declares the recorder prepared. A rejected, failed or timed-out write
invalidates the channel and requires reconnection; commands are never automatically
retried. Keep WRITE_TYPE_DEFAULT so missing server responses cannot be hidden by
switching to writes without response.

## Playback protocol extension

A071 v1 header/CRC/offsets are unchanged. START mode 3 is framed headset and 4 is
framed HFP; speed remains 2. Old APKs reject the new recording modes, so install
the paired APK and firmware. New APKs can verify legacy modes 0/1 but cannot play
those files. In framed DATA, FIRST/LAST identify an entire Opus packet, not each
notification: 1 starts, 0 continues, 2 ends, 3 is a complete single-fragment packet.
No notification combines packets; fragments use the negotiated MTU. A Flash limit
inside an Opus packet retains the same accepted raw-byte prefix but omits LAST;
this prevents a truncated packet from being treated as playable audio.

The background writer checks frame ordering/size, derives duration from Opus TOC,
and writes mono Ogg Opus with 48 kHz granule positions, Ogg CRC and final EOS.
Original Opus bytes are preserved, not re-encoded. The current encoder does not
provide lookahead or exact unpadded PCM duration to this protocol: OpusHead pre-skip
is 0, so encoder delay and padded tail remain audible; this is an audition feature,
not sample-exact trimming. Playback uses MediaPlayer asynchronously, without
changing transfer success results on device playback errors.

Playback on the actual phone remains to be tested: record, stop normally, wait
for the final result and enabled playback button, play/stop twice, leave screen,
and repeat for headset/HFP. Confirm missing fragments, partial frames, LIMIT and
disconnect do not enable playback; speed DATA never creates an Ogg file.
