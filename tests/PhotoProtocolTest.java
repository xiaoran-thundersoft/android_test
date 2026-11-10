import com.lightsail.camerabletest.PhotoProtocol;

import java.util.Arrays;
import java.util.zip.CRC32;

public final class PhotoProtocolTest {
    private static byte[] frame(int type, int size) {
        byte[] p = new byte[size];
        PhotoProtocol.put16(p, 0, 0xCA71);
        p[2] = 1;
        p[3] = (byte) type;
        PhotoProtocol.put16(p, 4, 65535);
        return p;
    }

    private static byte[] start(byte[] data, int prn) {
        byte[] p = frame(1, 17);
        PhotoProtocol.put32(p, 6, data.length);
        CRC32 crc = new CRC32();
        crc.update(data);
        PhotoProtocol.put32(p, 10, crc.getValue());
        p[14] = (byte) prn;
        PhotoProtocol.put16(p, 15, 517);
        return p;
    }

    private static byte[] data(byte[] b, int offset, int from, int count) {
        byte[] p = frame(2, 12 + count);
        PhotoProtocol.put32(p, 6, offset);
        PhotoProtocol.put16(p, 10, count);
        System.arraycopy(b, from, p, 12, count);
        return p;
    }

    private static byte[] end(byte[] b) {
        byte[] p = frame(3, 14);
        PhotoProtocol.put32(p, 6, b.length);
        CRC32 crc = new CRC32();
        crc.update(b);
        PhotoProtocol.put32(p, 10, crc.getValue());
        return p;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void rejects(Runnable r) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("invalid frame accepted");
    }

    public static void main(String[] args) throws Exception {
        byte[] bytes = "123456789".getBytes("US-ASCII");
        PhotoProtocol p = new PhotoProtocol();
        PhotoProtocol.Event first = p.accept(start(bytes, 2));
        check(
                first.ack.length == 16
                        && PhotoProtocol.u16(first.ack, 4) == 65535
                        && first.ack[6] == 1);
        check(p.accept(data(bytes, 0, 0, 4)).ack == null);
        PhotoProtocol.Event second = p.accept(data(bytes, 4, 4, 5));
        check(second.ack[6] == 2 && PhotoProtocol.u32(second.ack, 8) == 9);
        PhotoProtocol.Event last = p.accept(end(bytes));
        check(
                last.valid
                        && last.crc == 0xCBF43926L
                        && Arrays.equals(last.jpeg, bytes)
                        && last.ack[6] == 3
                        && !p.active());
        p.accept(start(bytes, 40));
        p.accept(data(bytes, 0, 0, 4));
        check(!p.accept(end(bytes)).valid); // 提前 END
        p.accept(start(bytes, 40));
        byte[] bad = bytes.clone();
        bad[3] ^= 1;
        p.accept(data(bad, 0, 0, bad.length));
        check(!p.accept(end(bytes)).valid); // 内容损坏
        p.accept(start(bytes, 40));
        rejects(() -> p.accept(data(bytes, 1, 0, 4)));
        p.reset();
        p.accept(start(bytes, 40));
        p.accept(data(bytes, 0, 0, 4));
        rejects(() -> p.accept(data(bytes, 0, 0, 4)));
        p.reset();
        p.accept(start(bytes, 40));
        byte[] wrongSession = data(bytes, 0, 0, 4);
        wrongSession[4] ^= 1;
        rejects(() -> p.accept(wrongSession));
        rejects(() -> p.accept(start(bytes, 40)));
        p.reset();
        byte[] oversize = start(bytes, 40);
        PhotoProtocol.put32(oversize, 6, 0x80000000L);
        rejects(() -> p.accept(oversize));
        rejects(() -> p.accept(start(bytes, 0)));
        rejects(() -> p.accept(new byte[] {0x71, (byte) 0xCA}));
        p.accept(start(bytes, 40));
        byte[] invalidOffset = data(bytes, 0, 0, 4);
        PhotoProtocol.put32(invalidOffset, 6, 0xffffffffL);
        rejects(() -> p.accept(invalidOffset));
        p.reset();
        check(!PhotoProtocol.isPhoto(new byte[] {0x55, 0x55}));
        // 默认 MTU 下的 8 字节 DATA 载荷，以及最终不足一个窗口的 ACK。
        p.accept(start(bytes, 40));
        check(p.accept(data(bytes, 0, 0, 8)).ack == null);
        check(p.accept(data(bytes, 8, 8, 1)).ack != null);
        check(p.accept(end(bytes)).valid);
        System.out.println(
                "PASS: photo framing, CRC, PRN, unsigned values, truncation, offsets and sessions");
    }
}
