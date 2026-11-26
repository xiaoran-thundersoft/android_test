package com.lightsail.camerabletest;

import java.util.Arrays;
import java.util.zip.CRC32;

/** CA71 v2 照片接收器。只在单一连接的串行事件线程调用。 */
public final class PhotoProtocol {
    public static final int VERSION = 2;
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
    private int session, received;
    private final CRC32 crc = new CRC32();

    public boolean active() {
        return image != null;
    }

    public int session() {
        return session;
    }

    public void reset() {
        image = null;
        received = 0;
        crc.reset();
    }

    public static boolean isPhoto(byte[] frame) {
        return frame != null && frame.length >= 2 && u16(frame, 0) == 0xCA71;
    }

    public Event accept(byte[] frame) {
        if (!isPhoto(frame) || frame.length < 6 || frame[2] != VERSION)
            throw new IllegalArgumentException("照片帧头或版本错误");
        int type = frame[3] & 255, incoming = u16(frame, 4);
        if (type == 1) {
            if (active()) throw new IllegalArgumentException("上一张照片尚未结束就收到 START");
            if (frame.length != 12) throw new IllegalArgumentException("START 长度错误");
            long limit = u32(frame, 6);
            if (limit == 0 || limit > MAX_SIZE)
                throw new IllegalArgumentException("图片大小上限超出范围");
            image = new byte[(int) limit];
            session = incoming;
            received = 0;
            crc.reset();
            return new Event(type, session, 0, 0, ack(1, 0, 0), null, 0, true);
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
            crc.update(frame, 12, payload);
            return new Event(type, session, received, 0, null, null, 0, true);
        }
        if (type == 3) {
            if (frame.length != 14) throw new IllegalArgumentException("END 长度错误");
            long declaredSize = u32(frame, 6);
            long actual = crc.getValue();
            boolean valid = received > 0 && declaredSize == received && u32(frame, 10) == actual;
            Event result = new Event(type, session, received, received,
                    ack(3, valid ? 0 : 1, actual), valid ? Arrays.copyOf(image, received) : null,
                    actual, valid);
            reset();
            return result;
        }
        throw new IllegalArgumentException("未知照片帧类型");
    }

    private byte[] ack(int phase, int status, long crc) {
        byte[] out = new byte[16];
        put16(out, 0, 0xCA71);
        out[2] = VERSION;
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
