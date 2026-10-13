package com.lightsail.camerabletest;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/** Bounded BLE packet reassembly and RFC 7845 Ogg Opus encapsulation; no audio decoding. */
public final class OggOpusWriter {
  private static final int MAX_PACKET = 8192;
  private final OutputStream output;
  private final int serial;
  private final ByteArrayOutputStream frame = new ByteArrayOutputStream();
  private boolean assembling, closed;
  private byte[] pending;
  private long samples, packets;
  private int pageSequence;

  public OggOpusWriter(OutputStream output, int sampleRate, int serial) throws IOException {
    if (output == null || sampleRate < 8000 || sampleRate > 192000)
      throw new IllegalArgumentException("Invalid Opus output/sample rate");
    this.output = output;
    this.serial = serial;
    try {
      byte[] head = new byte[19];
      copyAscii(head, 0, "OpusHead");
      head[8] = 1;
      head[9] = 1; // Mono; pre-skip is zero because the existing encoder exports no lookahead.
      put(head, 12, sampleRate, 4);
      writePage(head, 2, 0);
      byte[] vendor = "Lightsail recording test".getBytes(StandardCharsets.UTF_8);
      byte[] tags = new byte[16 + vendor.length];
      copyAscii(tags, 0, "OpusTags");
      put(tags, 8, vendor.length, 4);
      System.arraycopy(vendor, 0, tags, 12, vendor.length);
      writePage(tags, 0, 0);
    } catch (IOException error) {
      closed = true;
      try {
        output.close();
      } catch (IOException closeError) {
        error.addSuppressed(closeError);
      }
      throw error;
    }
  }

  /** FIRST/LAST (bits 0/1) delimit one complete encoded Opus packet, across any BLE MTU. */
  public void accept(byte[] payload, int flags) throws IOException {
    requireOpen();
    if (payload == null || payload.length == 0 || (flags & ~3) != 0)
      throw new IOException("Invalid Opus fragment");
    boolean first = (flags & 1) != 0;
    if (first == assembling)
      throw new IOException(first ? "Overlapping Opus packet" : "Missing Opus packet start");
    if (first) {
      frame.reset();
      assembling = true;
    }
    if (frame.size() + payload.length > MAX_PACKET)
      throw new IOException("Opus packet exceeds bounded buffer");
    frame.write(payload, 0, payload.length);
    if ((flags & 2) != 0) {
      byte[] packet = frame.toByteArray();
      int duration = packetSamples48k(packet);
      if (pending != null)
        writePage(pending, 0, samples);
      pending = packet;
      samples += duration;
      packets++;
      assembling = false;
      frame.reset();
    }
  }

  /** Only call after recording integrity verification. Retains the final packet to mark EOS. */
  public void finish() throws IOException {
    requireOpen();
    if (assembling || pending == null)
      throw new IOException(assembling ? "Truncated Opus packet" : "No Opus packets received");
    try {
      writePage(pending, 4, samples);
      output.flush();
    } finally {
      closed = true;
      pending = null;
      output.close();
    }
  }

  public void abort() throws IOException {
    if (!closed) {
      closed = true;
      pending = null;
      frame.reset();
      output.close();
    }
  }

  public long packetCount() { return packets; }
  public long durationSamples48k() { return samples; }

  private void requireOpen() throws IOException {
    if (closed)
      throw new IOException("Opus writer is closed");
  }

  /** Parses RFC 6716 packet framing and duration, including VBR lengths and padding. */
  public static int packetSamples48k(byte[] packet) throws IOException {
    if (packet == null || packet.length == 0 || packet.length > MAX_PACKET)
      throw new IOException("Invalid Opus packet size");
    int toc = packet[0] & 255;
    int config = toc >>> 3;
    int perFrame = config >= 16 ? 120 << (config & 3)
        : config >= 12 ? 480 << (config & 1) : (config & 3) == 3 ? 2880 : 480 << (config & 3);
    int code = toc & 3, count = code == 0 ? 1 : 2;
    int[] pos = {1};
    int end = packet.length;
    if (code == 0) {
      checkFrameSize(end - 1);
    } else if (code == 1) {
      if ((end - 1) % 2 != 0)
        throw new IOException("Invalid Opus CBR packet length");
      checkFrameSize((end - 1) / 2);
    } else if (code == 2) {
      int first = readLength(packet, pos, end);
      checkFrameSize(first);
      checkFrameSize(end - pos[0] - first);
    } else {
      if (end < 2)
        throw new IOException("Missing Opus frame count");
      int control = packet[pos[0]++] & 255;
      count = control & 63;
      if (count == 0 || count > 48 || (long) count * perFrame > 5760)
        throw new IOException("Invalid Opus packet duration");
      if ((control & 64) != 0) {
        int padByte;
        do {
          if (pos[0] >= end)
            throw new IOException("Truncated Opus padding");
          padByte = packet[pos[0]++] & 255;
          end -= padByte == 255 ? 254 : padByte;
          if (end < pos[0])
            throw new IOException("Invalid Opus padding size");
        } while (padByte == 255);
      }
      if ((control & 128) != 0) {
        int used = 0;
        for (int i = 1; i < count; i++) {
          int length = readLength(packet, pos, end);
          checkFrameSize(length);
          used += length;
        }
        checkFrameSize(end - pos[0] - used);
      } else {
        int remaining = end - pos[0];
        if (remaining < 0 || remaining % count != 0)
          throw new IOException("Invalid Opus CBR frame sizes");
        checkFrameSize(remaining / count);
      }
    }
    if ((long) count * perFrame > 5760)
      throw new IOException("Opus packet exceeds 120 ms");
    return count * perFrame;
  }

  private static int readLength(byte[] packet, int[] pos, int end) throws IOException {
    if (pos[0] >= end)
      throw new IOException("Truncated Opus frame length");
    int length = packet[pos[0]++] & 255;
    if (length >= 252) {
      if (pos[0] >= end)
        throw new IOException("Truncated two-byte Opus frame length");
      length += 4 * (packet[pos[0]++] & 255);
    }
    return length;
  }

  private static void checkFrameSize(int size) throws IOException {
    if (size < 0 || size > 1275)
      throw new IOException("Invalid Opus frame size");
  }

  private void writePage(byte[] packet, int flags, long granule) throws IOException {
    int segments = packet.length / 255 + 1;
    byte[] page = new byte[27 + segments + packet.length];
    copyAscii(page, 0, "OggS");
    page[5] = (byte) flags;
    put(page, 6, granule, 8);
    put(page, 14, serial, 4);
    put(page, 18, pageSequence++, 4);
    page[26] = (byte) segments;
    for (int i = 0; i < segments; i++)
      page[27 + i] = (byte) Math.min(255, packet.length - i * 255);
    System.arraycopy(packet, 0, page, 27 + segments, packet.length);
    int crc = 0;
    for (byte value : page) {
      crc ^= (value & 255) << 24;
      for (int bit = 0; bit < 8; bit++)
        crc = (crc << 1) ^ ((crc < 0) ? 0x04C11DB7 : 0);
    }
    put(page, 22, crc, 4);
    output.write(page);
  }

  private static void put(byte[] bytes, int offset, long value, int count) {
    for (int i = 0; i < count; i++)
      bytes[offset + i] = (byte) (value >>> (i * 8));
  }

  private static void copyAscii(byte[] bytes, int offset, String value) {
    byte[] ascii = value.getBytes(StandardCharsets.US_ASCII);
    System.arraycopy(ascii, 0, bytes, offset, ascii.length);
  }
}
