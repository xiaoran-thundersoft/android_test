package com.lightsail.camerabletest;
import java.util.*;
import java.util.zip.CRC32;
public final class RecordProtocolTest {
  static void check(boolean b) {
    if (!b)
      throw new AssertionError();
  }
  public static void main(String[] args) {
    byte[] words = RecordProtocol.words(1, 16000, 60, 517, 6, 6);
    RecordProtocol.Metadata m = new RecordProtocol.Metadata();
    byte[] assembled = null;
    for (int i = 0; i < words.length; i += 4) {
      byte[] f = RecordProtocol.frame(1, 0xFEDCBA98L, i,
          (i == 0 ? 1 : 0) | (i + 4 == words.length ? 2 : 0), Arrays.copyOfRange(words, i, i + 4));
      check(f.length == 20);
      check(RecordProtocol.valid(f));
      assembled = m.accept(f);
    }
    check(Arrays.equals(words, assembled));
    check(RecordProtocol.u32(RecordProtocol.frame(4, 0xFEDCBA98L, 3, 3, new byte[0]), 4)
        == 0xFEDCBA98L);
    byte[] corrupt = RecordProtocol.frame(2, 3, 0, 3, new byte[4]);
    corrupt[12] = 5;
    check(!RecordProtocol.valid(corrupt));
    m.reset();
    m.accept(RecordProtocol.frame(1, 1, 0, 1, new byte[4]));
    boolean rejected = false;
    try {
      m.accept(RecordProtocol.frame(1, 1, 8, 2, new byte[4]));
    } catch (IllegalArgumentException e) {
      rejected = true;
    }
    check(rejected);
    CRC32 c = new CRC32();
    c.update("123456789".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    check(c.getValue() == 0xCBF43926L);
    long[] end = {
        9, 9, 9, c.getValue(), c.getValue(), c.getValue(), 9, 0, 0, 0, 517, 6, 2, 2, 251, 100};
    check(RecordProtocol.integrity(end, 9, c.getValue(), 0, false, 0, 0));
    for (int i : new int[] {0, 1, 2, 3, 4, 5, 6}) {
      long original = end[i];
      end[i]++;
      check(!RecordProtocol.integrity(end, 9, c.getValue(), 0, false, 0, 0));
      end[i] = original;
    }
    for (long error : new long[] {1, 2, 4, 8, 16, 32, 64, 128}) {
      end[7] = error;
      check(!RecordProtocol.integrity(end, 9, c.getValue(), 0, false, 0, 0));
    }
    end[7] = 0;
    check(!RecordProtocol.integrity(end, 9, c.getValue(), 0, false, 1, 0));
    check(!RecordProtocol.integrity(end, 9, c.getValue(), 0, false, 0, 1));
    end[2] = end[4] = end[5] = 0;
    check(RecordProtocol.integrity(end, 9, c.getValue(), 2, false, 0, 0));
    m.reset();
    byte[] resultWords = RecordProtocol.words(0, 123);
    check(m.accept(RecordProtocol.frame(
              RecordProtocol.RESULT, 7, 0, 1, Arrays.copyOfRange(resultWords, 0, 4)))
        == null);
    byte[] result = m.accept(RecordProtocol.frame(
        RecordProtocol.RESULT, 7, 4, 2, Arrays.copyOfRange(resultWords, 4, 8)));
    check(Arrays.equals(result, resultWords));
    check(RecordProtocol.finalPass(true, true, false, 0, true));
    check(!RecordProtocol.finalPass(true, false, false, 0, true)); // No END / no final RESULT.
    check(!RecordProtocol.finalPass(false, true, false, 0, true)); // Provisional CRC failed.
    check(!RecordProtocol.finalPass(true, true, true, 0, true)); // ACK-write failure.
    check(!RecordProtocol.finalPass(true, true, false, 64, true)); // Firmware END ACK timed out.
    check(!RecordProtocol.finalPass(true, true, false, 0, false)); // Android END ACK incomplete.
    byte[] arm = RecordProtocol.words(1, 517, 6, 6, 60000);
    int armCompleted = 0;
    for (int offset = 0; offset < arm.length; offset += 4) {
      RecordProtocol.WriteRequest request = new RecordProtocol.WriteRequest(
          RecordProtocol.frame(RecordProtocol.COMMAND, 17, offset,
              (offset == 0 ? 1 : 0) | (offset + 4 == arm.length ? 2 : 0),
              Arrays.copyOfRange(arm, offset, offset + 4)), 1);
      check(request.identity().contains("COMMAND op=1 session=17"));
      check(!request.identity().contains("START_ACK"));
      check(request.completesArm() == (offset + 4 == arm.length));
      if (request.completesArm())
        armCompleted++;
    }
    check(armCompleted == 1); // MTU 23: ready only after all five write responses.
    RecordProtocol.WriteRequest startAck = new RecordProtocol.WriteRequest(
        RecordProtocol.frame(RecordProtocol.ACK, 17, 1, 3, new byte[0]), 0);
    RecordProtocol.WriteRequest endAck = new RecordProtocol.WriteRequest(
        RecordProtocol.frame(RecordProtocol.ACK, 17, 3, 3, new byte[0]), 0);
    check(startAck.identity().contains("START_ACK"));
    check(endAck.identity().contains("END_ACK"));
    check(!startAck.completesArm() && !endAck.completesArm());
    check(!new RecordProtocol.WriteRequest(
        RecordProtocol.frame(RecordProtocol.COMMAND, 18, 0, 3, arm), 2).completesArm());
    System.out.println("Record protocol boundary/integrity tests passed");
  }
}
