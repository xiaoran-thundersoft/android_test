package com.lightsail.camerabletest;

import java.util.zip.CRC32;

/** CA71 v1 照片接收器。只在单一连接的串行事件线程调用。 */
public final class PhotoProtocol {
    public static final int MAX_SIZE = 512 * 1024;

    public static final class Event {
        public final int type, session, received, size;
        public final byte[] ack, jpeg;
        public final long crc;
        public final boolean valid;

        Event(
                int type,
                int session,
                int received,
                int size,
                byte[] ack,
                byte[] jpeg,
                long crc,
                boolean valid) {
            this.type = type;
            this.session = session;
            this.received = received;
            this.size = size;
            this.ack = ack;
            this.jpeg = jpeg;
            this.crc = crc;
            this.valid = valid;
        }
    }

    private byte[] image;
    private int session, received, window, packets;
    private long expectedCrc;

    public boolean active() {
        return image != null;
    }

    public int session() {
        return session;
    }

    public void reset() {
        image = null;
        received = packets = 0;
    }

    public static boolean isPhoto(byte[] frame) {
        return frame != null && frame.length >= 2 && u16(frame, 0) == 0xCA71;
    }

    public Event accept(byte[] frame) {
        if (!isPhoto(frame) || frame.length < 6 || frame[2] != 1)
            throw new IllegalArgumentException("照片帧头或版本错误");
        int type = frame[3] & 255, incoming = u16(frame, 4);
        if (type == 1) {
            if (active()) throw new IllegalArgumentException("上一张照片尚未结束就收到 START");
            if (frame.length != 17) throw new IllegalArgumentException("START 长度错误");
            long size = u32(frame, 6);
            int prn = frame[14] & 255;
            if (size == 0 || size > MAX_SIZE || prn == 0)
                throw new IllegalArgumentException("图片大小或 PRN 超出范围");
            image = new byte[(int) size];
            session = incoming;
            received = packets = 0;
            window = prn;
            expectedCrc = u32(frame, 10);
            return event(type, ack(1, 0, 0), null, expectedCrc, true);
        }
        if (!active() || session != incoming) throw new IllegalArgumentException("照片会话不匹配");
        if (type == 2) {
            if (frame.length < 12) throw new IllegalArgumentException("DATA 长度错误");
            int payload = u16(frame, 10);
            if (payload == 0
                    || payload != frame.length - 12
                    || u32(frame, 6) != received
                    || payload > image.length - received)
                throw new IllegalArgumentException("图片分片缺失、重复或偏移越界");
            System.arraycopy(frame, 12, image, received, payload);
            received += payload;
            packets++;
            byte[] response = null;
            if (packets >= window || received == image.length) {
                response = ack(2, 0, 0);
                packets = 0;
            }
            return event(type, response, null, expectedCrc, true);
        }
        if (type == 3) {
            if (frame.length != 14) throw new IllegalArgumentException("END 长度错误");
            CRC32 crc = new CRC32();
            crc.update(image, 0, received);
            long actual = crc.getValue();
            boolean valid =
                    received == image.length
                            && u32(frame, 6) == image.length
                            && u32(frame, 10) == expectedCrc
                            && actual == expectedCrc;
            Event result =
                    event(type, ack(3, valid ? 0 : 1, actual), valid ? image : null, actual, valid);
            image = null;
            return result;
        }
        throw new IllegalArgumentException("未知照片帧类型");
    }

    private Event event(int type, byte[] ack, byte[] jpeg, long crc, boolean valid) {
        return new Event(type, session, received, image.length, ack, jpeg, crc, valid);
    }

    private byte[] ack(int phase, int status, long crc) {
        byte[] out = new byte[16];
        put16(out, 0, 0xCA71);
        out[2] = 1;
        out[3] = 4;
        put16(out, 4, session);
        out[6] = (byte) phase;
        out[7] = (byte) status;
        put32(out, 8, received);
        put32(out, 12, crc);
        return out;
    }

    public static int u16(byte[] data, int offset) {
        return (data[offset] & 255) | ((data[offset + 1] & 255) << 8);
    }

    public static long u32(byte[] data, int offset) {
        return (u16(data, offset) | ((long) u16(data, offset + 2) << 16));
    }

    public static void put16(byte[] data, int offset, int n) {
        data[offset] = (byte) n;
        data[offset + 1] = (byte) (n >>> 8);
    }

    public static void put32(byte[] data, int offset, long n) {
        put16(data, offset, (int) n);
        put16(data, offset + 2, (int) (n >>> 16));
    }
}
