#!/usr/bin/env python3
"""编译并执行 Activity 的真实订阅/服务/MTU 方法，复现 apk.log 中的回调顺序。"""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
source = (ROOT / 'app/src/photo/java/com/lightsail/camerabletest/PhotoPathsActivity.java').read_text()


def method(signature):
    start = source.index(signature)
    brace = source.index('{', start)
    depth = 1
    end = brace + 1
    while depth:
        if source[end] == '{':
            depth += 1
        elif source[end] == '}':
            depth -= 1
        end += 1
    return source[start:end]


STUBS = r'''
import java.util.UUID;
public final class PhotoConnectionOrderTest {
 static final UUID CCCD=UUID.randomUUID();
 static final String TAG="test";
 static class Log { static void i(String tag,String text) {} }
 static class Handler { void post(Runnable action) { action.run(); } }
 static class BluetoothDevice { static final int TRANSPORT_BREDR=1; }
 static class BluetoothGattDescriptor {
  static final byte[] ENABLE_NOTIFICATION_VALUE={1,0};
  void setValue(byte[] value) {}
 }
 static class BluetoothGattCharacteristic {
  static final int PROPERTY_NOTIFY=16,PROPERTY_WRITE=8;
  int properties;
  BluetoothGattDescriptor descriptor=new BluetoothGattDescriptor();
  BluetoothGattCharacteristic(int p) { properties=p; }
  int getProperties() { return properties; }
  BluetoothGattDescriptor getDescriptor(UUID id) { return descriptor; }
 }
 static class BluetoothGattService {
  BluetoothGattCharacteristic tx=new BluetoothGattCharacteristic(16);
  BluetoothGattCharacteristic rx=new BluetoothGattCharacteristic(8);
  UUID txUuid;
  BluetoothGattService(UUID id) { txUuid=id; }
  BluetoothGattCharacteristic getCharacteristic(UUID id) { return id.equals(txUuid)?tx:rx; }
 }
 static class BluetoothGatt {
  BluetoothGattService service;
  int writes,mtuRequests;
  boolean requestAccepted=true,writeAccepted=true;
  BluetoothGattService getService(UUID id) { return service; }
  boolean requestMtu(int n) { mtuRequests++;return requestAccepted; }
  boolean setCharacteristicNotification(BluetoothGattCharacteristic c,boolean enabled) { return true; }
  boolean writeDescriptor(BluetoothGattDescriptor d) { writes++;return writeAccepted; }
 }
 static class Endpoint {
  Handler main=new Handler();
  BluetoothGatt connection=new BluetoothGatt();
  UUID service=UUID.randomUUID(),txUuid=UUID.randomUUID(),rxUuid=UUID.randomUUID();
  BluetoothGattCharacteristic tx,rx;
  boolean closed,subscribed,mtuKnown,primary=true;
  int mtu=23,transport=2;
  String error;
  boolean current(BluetoothGatt g) { return g!=null && !closed && connection==g; }
  void fail(String message) { closed=true;error=message; }
  void discovered() { connection.service=new BluetoothGattService(txUuid);onServicesDiscovered(connection,0); }
'''
TESTS = r'''
 }
 static void check(boolean condition) { if(!condition)throw new AssertionError(); }
 public static void main(String[] args) {
  // 日志原始顺序，MTU 已成功而服务表仍为空。
  Endpoint early=new Endpoint();early.onMtuChanged(early.connection,517,0);
  check(!early.closed && early.connection.writes==0 && early.mtu==517);
  early.discovered();check(early.connection.writes==1 && early.connection.mtuRequests==0);
  early.onMtuChanged(early.connection,517,0);check(early.connection.writes==1);
  // 正常顺序，先服务发现，再等待本次 MTU 协商。
  Endpoint normal=new Endpoint();normal.discovered();check(normal.connection.writes==0);
  normal.onMtuChanged(normal.connection,247,0);check(normal.connection.writes==1 && normal.mtu==247);
  normal.discovered();check(normal.connection.writes==1);
  // 提前失败的 MTU 回调不会让空服务进入订阅，发现后仍可正常协商。
  Endpoint failedEarly=new Endpoint();failedEarly.onMtuChanged(failedEarly.connection,23,1);
  failedEarly.discovered();check(failedEarly.connection.mtuRequests==1 && failedEarly.connection.writes==0);
  failedEarly.onMtuChanged(failedEarly.connection,23,1);check(failedEarly.connection.writes==1);
  Endpoint rejected=new Endpoint();rejected.connection.requestAccepted=false;
  rejected.discovered();check(rejected.connection.writes==1);
  Endpoint classic=new Endpoint();classic.transport=1;classic.discovered();
  check(classic.connection.writes==1 && classic.connection.mtuRequests==0);
  Endpoint absent=new Endpoint();absent.onServicesDiscovered(absent.connection,0);
  check(absent.closed && absent.connection.writes==0);
  Endpoint incomplete=new Endpoint();incomplete.connection.service=new BluetoothGattService(incomplete.txUuid);
  incomplete.connection.service.tx=null;incomplete.onServicesDiscovered(incomplete.connection,0);
  check(incomplete.closed && incomplete.connection.writes==0);
  Endpoint stale=new Endpoint();stale.onMtuChanged(new BluetoothGatt(),517,0);
  check(stale.mtu==23 && stale.connection.writes==0);
  stale.closed=true;stale.onMtuChanged(stale.connection,517,0);check(stale.connection.writes==0);
  Endpoint noCccd=new Endpoint();noCccd.connection.service=new BluetoothGattService(noCccd.txUuid);
  noCccd.connection.service.tx.descriptor=null;noCccd.connection.requestAccepted=false;
  noCccd.onServicesDiscovered(noCccd.connection,0);check(noCccd.closed);
  System.out.println("PASS: real Activity methods, early MTU, service-first, duplicates, failures, classic and stale connections");
 }
}
'''
java_home = os.environ.get('JAVA_HOME')
javac = str(Path(java_home) / 'bin/javac') if java_home else shutil.which('javac')
java = str(Path(java_home) / 'bin/java') if java_home else shutil.which('java')
if not javac or not java:
    raise SystemExit('JDK 17 required; set JAVA_HOME')
with tempfile.TemporaryDirectory(prefix='photo-connection-order-') as name:
    directory = Path(name)
    test = directory / 'PhotoConnectionOrderTest.java'
    test.write_text(STUBS + '\n'.join(method(s) for s in (
        'void subscribe()',
        'public void onServicesDiscovered(BluetoothGatt g, int code)',
        'public void onMtuChanged(BluetoothGatt g, int value, int code)',
    )) + TESTS)
    subprocess.run([javac, '-d', str(directory), str(test)], check=True)
    subprocess.run([java, '-cp', str(directory), 'PhotoConnectionOrderTest'], check=True)
