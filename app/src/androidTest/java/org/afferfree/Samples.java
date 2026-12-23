package org.afferfree;

import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.TreadStatus;
import org.afferfree.protocol.V1Status;

import java.nio.ByteBuffer;

final class Samples {
    private Samples() {}

    static V1Status original() { return new V1Status(83, 21850, 42, 654, "3.1", new byte[12]); }

    static BikeStatus plus() {
        return new BikeStatus(ByteBuffer.allocate(256).putInt(0xdeadbeef)
                .putInt(32, 80).putInt(36, 43).putInt(40, 46).putInt(48, 2301)
                .putInt(68, 22025).putInt(252, 0xccddeeff).array(), false, false);
    }

    private static int sum(byte[] bytes, int length) {
        int sum = 0;
        for (int i = 0; i < length; i++) sum += bytes[i] & 255;
        return sum;
    }

    static BikeStatus titan(int mode) {
        byte[] id = ByteBuffer.allocate(256).putInt(0xdeadfeed).putInt(0xdeadbeef)
                .putShort(24, (short) 5).putShort(26, (short) 11).put(32, (byte) 2)
                .put(48, (byte) 0).putInt(252, 0xfeeddead).array();
        id[251] = (byte) sum(id, 251);
        byte[] status = ByteBuffer.wrap(plus().bytes()).putShort(12, (short) 5).putShort(14, (short) 11)
                .put(238, (byte) 255).put(240, (byte) mode).putShort(241, (short) 325)
                .putFloat(243, 44.25f).array();
        return new BikeStatus(status, new Titan(id));
    }

    static TreadStatus treadmill(int key, int lock) {
        return treadmill(key, lock, 256);
    }

    static TreadStatus treadmill(int key, int lock, int health) {
        byte[] id = ByteBuffer.allocate(256).putInt(0xdeadfeed).putInt(0xc0ffeec0)
                .put(24, (byte) 74).put(26, (byte) 2).put(32, (byte) (lock < 0 ? 8 : 0x88))
                .putInt(252, 0xfeeddead).array();
        id[251] = (byte) sum(id, 251);
        byte[] data = ByteBuffer.allocate(256).putInt(0xc0eeffc0)
                .put(16, (byte) 2).put(17, (byte) 3).put(52, (byte) 0xaa)
                .put(89, (byte) 125).put(90, (byte) 125).put(92, (byte) 61)
                .put(93, (byte) 35).put(94, (byte) 63).put(95, (byte) 40)
                .put(96, (byte) 1).put(97, (byte) 1).put(128, (byte) 0xaa)
                .put(134, (byte) key).put(153, (byte) 143).put(195, (byte) 3)
                .put(108, (byte) 2).put(110, (byte) 74).put(196, (byte) 7).put(197, (byte) 1)
                .putInt(201, Integer.reverseBytes(health)).put(205, (byte) lock).putInt(250, 0xefbeadde).array();
        ByteBuffer.wrap(data).putShort(254, (short) sum(data, 250));
        return new TreadStatus(data, new Prism(id), false);
    }
}
