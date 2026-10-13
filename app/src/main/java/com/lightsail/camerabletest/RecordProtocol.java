package com.lightsail.camerabletest;

import java.io.ByteArrayOutputStream;

/** Little-endian A071 v1 framing shared with record_ble_test.h. No Android dependencies. */
final class RecordProtocol {
  static final int MAGIC = 0xA071, START = 1, DATA = 2, END = 3, ACK = 4, COMMAND = 5, RESULT = 6;
  static long u32(byte[] b, int o) {
    return (b[o] & 255L) | ((b[o + 1] & 255L) << 8) | ((b[o + 2] & 255L) << 16)
        | ((b[o + 3] & 255L) << 24);
  }
  static int u16(byte[] b, int o) {
    return (b[o] & 255) | ((b[o + 1] & 255) << 8);
  }
  static void put32(byte[] b, int o, long v) {
    for (int i = 0; i < 4; i++) b[o + i] = (byte) (v >>> (8 * i));
  }
  static void put16(byte[] b, int o, int v) {
    b[o] = (byte) v;
    b[o + 1] = (byte) (v >>> 8);
  }
  static byte[] frame(int type, long session, long offset, int flags, byte[] body) {
    byte[] b = new byte[16 + body.length];
    put16(b, 0, MAGIC);
    b[2] = 1;
    b[3] = (byte) type;
    put32(b, 4, session);
    put32(b, 8, offset);
    put16(b, 12, body.length);
    put16(b, 14, flags);
    System.arraycopy(body, 0, b, 16, body.length);
    return b;
  }
  static boolean valid(byte[] b) {
    return b != null && b.length >= 16 && u16(b, 0) == MAGIC && b[2] == 1
        && u16(b, 12) == b.length - 16;
  }
  static boolean integrity(
      long[] w, long bytes, long crc, int mode, boolean bad, long missing, long duplicate) {
    return !bad && missing == 0 && duplicate == 0 && w[7] == 0 && bytes == w[0] && bytes == w[1]
        && bytes == w[6] && crc == w[3]
        && (mode == 2 || (bytes == w[2] && crc == w[4] && crc == w[5]));
  }
  static boolean finalPass(boolean provisionalPass, boolean endReceived, boolean bad, long errors,
      boolean endAckConfirmed) {
    return provisionalPass && endReceived && endAckConfirmed && !bad && errors == 0;
  }
  /** Retain logical identity across COMMAND fragments, including MTU 23. */
  static final class WriteRequest {
    final byte[] frame;
    final int type, op, ackPhase;
    final long session;
    final boolean last;
    WriteRequest(byte[] frame, int op) {
      if (!valid(frame))
        throw new IllegalArgumentException("invalid write frame");
      this.frame = frame;
      this.type = frame[3] & 255;
      this.session = u32(frame, 4);
      this.op = type == COMMAND ? op : 0;
      this.ackPhase = type == ACK ? (int) u32(frame, 8) : 0;
      this.last = (u16(frame, 14) & 2) != 0;
    }
    String identity() {
      String name = type == COMMAND ? "COMMAND" : ackPhase == START ? "START_ACK"
          : ackPhase == END ? "END_ACK" : "ACK";
      return name + " op=" + op + " session=" + session + " ackPhase=" + ackPhase
          + " offset=" + u32(frame, 8);
    }
    boolean completesArm() {
      return type == COMMAND && op == 1 && last;
    }
  }
  static final class Metadata {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private long session = -1;
    private int type = -1;
    byte[] accept(byte[] frame) {
      int flags = u16(frame, 14), incoming = frame[3] & 255;
      long sid = u32(frame, 4), offset = u32(frame, 8);
      if ((flags & 1) != 0) {
        bytes.reset();
        session = sid;
        type = incoming;
      }
      if (sid != session || incoming != type || offset != bytes.size()
          || bytes.size() + frame.length - 16 > 128)
        throw new IllegalArgumentException("metadata fragment order/size");
      bytes.write(frame, 16, frame.length - 16);
      return (flags & 2) != 0 ? bytes.toByteArray() : null;
    }
    void reset() {
      bytes.reset();
      session = -1;
      type = -1;
    }
  }
  static byte[] words(long... words) {
    byte[] b = new byte[words.length * 4];
    for (int i = 0; i < words.length; i++) put32(b, 4 * i, words[i]);
    return b;
  }
}
