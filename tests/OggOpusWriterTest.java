package com.lightsail.camerabletest;

import java.io.*;
import java.nio.file.*;
import java.util.*;

public final class OggOpusWriterTest {
  interface Action { void run() throws IOException; }
  static void check(boolean condition) {
    if (!condition) throw new AssertionError();
  }
  static void rejects(Action action) throws IOException {
    try { action.run(); } catch (IOException expected) { return; }
    throw new AssertionError("Malformed packet accepted");
  }
  static long u32(byte[] b, int o) {
    return (b[o] & 255L) | (b[o + 1] & 255L) << 8 | (b[o + 2] & 255L) << 16
        | (b[o + 3] & 255L) << 24;
  }
  static List<byte[]> pages(byte[] file) {
    List<byte[]> result = new ArrayList<>();
    for (int offset = 0; offset < file.length;) {
      check(file[offset] == 'O' && file[offset + 1] == 'g'
          && file[offset + 2] == 'g' && file[offset + 3] == 'S');
      int segments = file[offset + 26] & 255, length = 27 + segments;
      for (int i = 0; i < segments; i++) length += file[offset + 27 + i] & 255;
      byte[] page = Arrays.copyOfRange(file, offset, offset + length);
      // Independent bit-by-bit division of the full page with its checksum field zeroed.
      long expected = u32(page, 22), crc = 0;
      Arrays.fill(page, 22, 26, (byte) 0);
      for (byte value : page)
        for (int bit = 7; bit >= 0; bit--) {
          long top = crc >>> 31;
          crc = ((crc << 1) | ((value >>> bit) & 1)) & 0xffffffffL;
          if (top != 0) crc ^= 0x04c11db7L;
        }
      // The non-reflected Ogg algorithm appends 32 zero bits to this representation.
      for (int i = 0; i < 32; i++) {
        long top = crc >>> 31;
        crc = (crc << 1) & 0xffffffffL;
        if (top != 0) crc ^= 0x04c11db7L;
      }
      check(crc == expected);
      result.add(Arrays.copyOfRange(file, offset, offset + length));
      offset += length;
    }
    return result;
  }
  static void feed(OggOpusWriter writer, byte[] packet, int fragmentSize) throws IOException {
    for (int i = 0; i < packet.length; i += fragmentSize) {
      int end = Math.min(packet.length, i + fragmentSize);
      writer.accept(Arrays.copyOfRange(packet, i, end), (i == 0 ? 1 : 0)
          | (end == packet.length ? 2 : 0));
    }
  }
  public static void main(String[] args) throws Exception {
    if (args.length == 3) {
      // Real encoder fixture: little-endian u32 length followed by one Opus packet.
      byte[] fixture = Files.readAllBytes(Paths.get(args[0]));
      try (FileOutputStream out = new FileOutputStream(args[1])) {
        OggOpusWriter writer = new OggOpusWriter(out, 16000, 0x12345678);
        for (int offset = 0; offset < fixture.length;) {
          int length = (int) u32(fixture, offset);
          offset += 4;
          feed(writer, Arrays.copyOfRange(fixture, offset, offset + length),
              Integer.parseInt(args[2]));
          offset += length;
        }
        writer.finish();
      }
      pages(Files.readAllBytes(Paths.get(args[1])));
      return;
    }
    check(OggOpusWriter.packetSamples48k(new byte[] {0}) == 480);
    check(OggOpusWriter.packetSamples48k(new byte[] {24}) == 2880);
    check(OggOpusWriter.packetSamples48k(new byte[] {(byte) 128}) == 120);
    check(OggOpusWriter.packetSamples48k(new byte[] {(byte) 152}) == 960);
    check(OggOpusWriter.packetSamples48k(new byte[] {25}) == 5760);
    check(OggOpusWriter.packetSamples48k(new byte[] {3, 3, 1, 2, 3}) == 1440);
    check(OggOpusWriter.packetSamples48k(new byte[] {3, (byte) 0x82, 1, 4, 5}) == 960);
    check(OggOpusWriter.packetSamples48k(new byte[] {3, 0x41, 1, 4, 0}) == 480);
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[0]));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {3}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {3, 0}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {27, 3}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {1, 1}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {2, (byte) 252}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {2, 5, 1}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {3, 0x41, (byte) 255}));
    rejects(() -> OggOpusWriter.packetSamples48k(new byte[] {3, (byte) 0x82, 8, 1}));
    for (int mtu : new int[] {23, 247, 517}) {
      ByteArrayOutputStream output = new ByteArrayOutputStream();
      OggOpusWriter writer = new OggOpusWriter(output, 16000, 77);
      byte[] packet = new byte[255]; packet[0] = 24;
      feed(writer, packet, mtu - 3 - 16);
      check(pages(output.toByteArray()).size() == 2); // Last packet withheld for EOS.
      feed(writer, new byte[] {0, 1}, mtu - 3 - 16);
      writer.finish();
      List<byte[]> p = pages(output.toByteArray());
      check(p.size() == 4 && p.get(0)[5] == 2 && p.get(3)[5] == 4);
      for (int i = 0; i < p.size(); i++) {
        check(u32(p.get(i), 14) == 77 && u32(p.get(i), 18) == i);
        check(u32(p.get(i), 10) == 0);
      }
      check(u32(p.get(0), 6) == 0 && u32(p.get(1), 6) == 0);
      check(u32(p.get(2), 6) == 2880 && u32(p.get(3), 6) == 3360);
      check((p.get(2)[26] & 255) == 2 && (p.get(2)[27] & 255) == 255
          && p.get(2)[28] == 0);
      check(writer.packetCount() == 2 && writer.durationSamples48k() == 3360);
      rejects(() -> writer.accept(new byte[] {0}, 3));
    }
    boolean[] closedOnFailure = {false};
    OutputStream broken = new OutputStream() {
      public void write(int value) throws IOException { throw new IOException("disk full"); }
      public void close() { closedOnFailure[0] = true; }
    };
    rejects(() -> new OggOpusWriter(broken, 16000, 1));
    check(closedOnFailure[0]);
    OggOpusWriter writer = new OggOpusWriter(new ByteArrayOutputStream(), 16000, 1);
    rejects(writer::finish);
    rejects(() -> writer.accept(new byte[] {0}, 2));
    rejects(() -> writer.accept(new byte[] {0}, 4));
    writer.accept(new byte[] {0}, 1);
    rejects(() -> writer.accept(new byte[] {0}, 1));
    rejects(writer::finish);
    writer.abort();
    rejects(writer::finish);
    OggOpusWriter large = new OggOpusWriter(new ByteArrayOutputStream(), 16000, 2);
    rejects(() -> large.accept(new byte[8193], 3));
    large.abort();
    System.out.println("Ogg Opus fragmentation, lacing, duration, CRC, EOS and rejection tests passed");
  }
}
