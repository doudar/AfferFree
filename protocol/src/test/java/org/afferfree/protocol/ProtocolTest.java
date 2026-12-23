package org.afferfree.protocol;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class ProtocolTest {
    private static byte[] hex(String s) { return HexFormat.of().parseHex(s.replace(" ", "")); }

    private static byte[] identity() {
        return ByteBuffer.allocate(256).put(hex("deadfeed deadbeef"))
                .putInt(24, 0x00050005).put(32, (byte) 0xba).array();
    }

    // Literal synthetic sensor bytes. No encoder or application constants involved.
    private static byte[] frame() {
        ByteBuffer b = ByteBuffer.allocate(256);
        b.put(hex("deadbeef 1a0c130a 0f050123 00050007 41424344 45464748 494a4b4c 4d4e4f50"));
        b.put(hex("00000057 0000002b 00000030 ffffffe0 00000fa0 00000064 00001f40"));
        b.put(hex("00000001 00000bcd 000056ce 01040309 1a0c130a 0f050123"));
        b.position(120).put(hex("00010006 3fc00000"));
        b.position(235).put(hex("fffe 0f 00 01 01 012c 423a0000 02 0a 0b 4b 32 ccddeeff"));
        return b.array();
    }

    @Test public void platformAndFirmwareGate() {
        byte[] raw = identity();
        Titan t = new Titan(raw);
        assertTrue(t.supports(Titan.POWER_FOLLOW));
        assertTrue(t.supports(Titan.FORMAT_V2));
        assertTrue(t.supports(7));
        assertFalse(t.supports(128));
        raw[27] = 4;
        assertFalse(new Titan(raw).supports(Titan.FORMAT_V2));
        raw[27] = 5;
        ByteBuffer.wrap(raw).putInt(50, 0xf1fff0f3);
        assertThrows(IllegalArgumentException.class, () -> new Titan(raw));
        assertThrows(IllegalArgumentException.class, () -> new Titan(frame()));
    }

    @Test public void legacyMetricsAndUnalignedFields() {
        byte[] raw = frame();
        BikeStatus s = new BikeStatus(raw, false, false);
        assertEquals("26:12:19:10:15:5:291", s.packetTime());
        assertEquals("5.7", s.firmware);
        assertEquals("ABCDEFGHIJKLMNOP", s.frameSerial());
        assertEquals(87, s.rpm);
        assertEquals(222.22, s.watts(), 0.001);
        assertEquals(43, s.resistance);
        assertEquals(48, s.target);
        assertEquals(-32, s.load);
        assertEquals(4000, s.position);
        assertEquals(100, s.start);
        assertEquals(8000, s.end);
        assertEquals(1, s.calibration);
        assertEquals(0xbcd, s.angle);
        assertEquals(3, s.errorIndex);
        assertEquals(9, s.errorCode(0));
        assertEquals(s.packetTime(), s.errorTime(0));
        assertEquals(2, s.errorMap()[1]);
        assertEquals(1.5f, s.tableEntry(0), 0);
        assertEquals(-2, s.appliedOffset());
        assertEquals(15, s.stallThreshold());
        assertTrue(s.logAvailable());
        assertEquals(300, s.setPoint);
        assertEquals(46.5f, s.powerTarget, 0);
        assertEquals(75, s.maxResistance);
        assertEquals(50, s.minRpm);
        raw[0] = 0;
        s.bytes()[0] = 0;
        assertArrayEquals(frame(), s.bytes());
    }

    @Test public void v2OverlayDoesNotShiftPower() {
        byte[] raw = frame();
        raw[52] = 4;
        raw[58] = 1;
        raw[59] = 67;
        BikeStatus s = new BikeStatus(raw, true, true);
        assertTrue(s.immersive);
        assertEquals(67, s.baseline);
        assertEquals(0, s.start);
        assertEquals(8000, s.end);
        assertEquals(1, s.errorIndex);
        assertEquals(22222, s.powerRaw);
        assertArrayEquals(new int[]{16, 254, 0, 0, 0}, s.extendedErrors());
        assertEquals(0, new BikeStatus(raw, true, false).health);
    }

    @Test public void malformedAndOutOfBounds() {
        assertThrows(IllegalArgumentException.class, () -> new BikeStatus(new byte[255], false, false));
        byte[] raw = frame();
        raw[255] = 0;
        assertThrows(IllegalArgumentException.class, () -> new BikeStatus(raw, false, false));
        byte[] high = ByteBuffer.wrap(frame()).putInt(32, 251).putInt(36, -1)
                .putInt(40, 101).putInt(68, 250001).array();
        BikeStatus s = new BikeStatus(high, false, false);
        assertEquals(250, s.rpm);
        assertEquals(0, s.resistance);
        assertEquals(100, s.target);
        assertEquals(250000, s.powerRaw);
        assertArrayEquals(high, s.bytes());
    }

    @Test public void resyncAfterTruncationAndNoise() throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        raw.write(hex("123456"));
        raw.write(frame(), 0, 219);
        raw.write(frame());
        raw.write(frame());
        raw.write(hex("dead"));
        for (int chunk : new int[]{1, 3, 64, 255, 256, 1024}) {
            StatusStream stream = new StatusStream();
            List<byte[]> out = new ArrayList<>();
            byte[] all = raw.toByteArray();
            for (int i = 0; i < all.length; i += chunk) {
                byte[] next = Arrays.copyOfRange(all, i, Math.min(all.length, i + chunk));
                stream.accept(next, next.length, out::add);
            }
            assertEquals(2, out.size());
            assertArrayEquals(frame(), out.get(0));
            assertArrayEquals(frame(), out.get(1));
            assertEquals(224, stream.skippedBytes());
        }
    }

    @Test public void commandsMatchWireExamples() {
        assertArrayEquals(hex("f50026f6"), Titan.identify());
        assertArrayEquals(hex("f55259f6"), Titan.poll());
        assertArrayEquals(hex("f56459f6 2d"), Control.RESISTANCE.encode(45));
        assertThrows(IllegalArgumentException.class, () -> Control.POSITION.encode(128));
        assertThrows(IllegalArgumentException.class, () -> Control.POSITION.encode(8000));
        assertArrayEquals(hex("f57873f6 0f00"), Control.POWER.encode(15));
        assertArrayEquals(hex("f57873f6 2003"), Control.POWER.encode(800));
        assertArrayEquals(hex("f57a75f6 05"), Control.RAMP_DOWN.encode(5));
        assertArrayEquals(hex("f57a75f6 0a"), Control.RAMP_DOWN.encode(10));
        assertThrows(IllegalArgumentException.class, () -> Control.POWER.encode(0));
        assertArrayEquals(hex("f57873f6 2c01"), Control.POWER.encode(300));
        assertArrayEquals(hex("f57772f6"), Control.POWER_OFF.encode(null));
        assertArrayEquals(hex("f5786df6"), Control.HOME.encode(null));
        assertArrayEquals(hex("f56257f6"), Control.CALIBRATE.encode(null));
        assertArrayEquals(hex("f57d78f6 01"), Control.IMMERSIVE.encode(1));
        assertArrayEquals(hex("f57e79f6 64"), Control.BASELINE.encode(100));
        assertArrayEquals(hex("f56d62f6 1a0c130a 0f052301"),
                Control.clock(java.time.LocalDateTime.parse("2026-12-19T10:15:05.291")));
        for (Control c : Control.values()) {
            if (c == Control.POSITION) {
                assertThrows(IllegalArgumentException.class, () -> c.encode(null));
                assertThrows(IllegalArgumentException.class, () -> c.encode(0));
            } else if (c.takesValue()) {
                assertThrows(IllegalArgumentException.class, () -> c.encode(c.min - 1));
                assertThrows(IllegalArgumentException.class, () -> c.encode(c.max + 1));
                assertThrows(IllegalArgumentException.class, () -> c.encode(null));
                c.encode(c.min);
                c.encode(c.max);
            } else {
                assertThrows(IllegalArgumentException.class, () -> c.encode(1));
                assertEquals(c == Control.SYNC_TIME ? 12 : 4, c.encode(null).length);
            }
        }
    }

    @Test public void diagnosticSectionsCheckLengthsAndChecksums() {
        byte[] header = hex("00000000 00000002 00000002");
        byte[] part = ByteBuffer.allocate(256).putInt(1).putInt(9).putInt(2).putInt(252, 11).array();
        assertArrayEquals(hex("00000009 00000002"), Diagnostics.assemble(header, part));
        part[5]++;
        assertThrows(IllegalArgumentException.class, () -> Diagnostics.assemble(header, part));
        assertThrows(IllegalArgumentException.class, () -> Diagnostics.assemble(header));
        assertArrayEquals(hex("f58081f6 4321 0003"), Diagnostics.crash(Diagnostics.Crash.PART, 0x4321, 3).command());
        byte[] log = ByteBuffer.allocate(80).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0xc0ffeec1).putInt(64).putInt(2).putShort((short) 0x1234).putInt(0xdeadbeef).array();
        assertArrayEquals(hex("3412"), Diagnostics.logPayload(log));
        log[8] = 127;
        assertThrows(IllegalArgumentException.class, () -> Diagnostics.logPayload(log));
    }

    @Test public void factoryRequestsAreSeparateFrames() {
        assertArrayEquals(hex("f50afff6 4142"), Maintenance.WRITE_BOARD_SERIAL.serial("AB"));
        assertArrayEquals(hex("f50c01f6 50"), Maintenance.WRITE_P_SERIAL.serial("P"));
        assertArrayEquals(hex("f51409f6 46"), Maintenance.WRITE_FRAME_SERIAL.serial("F"));
        assertArrayEquals(hex("f50b00f6 51"), Maintenance.WRITE_Q_SERIAL.serial("Q"));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.READ_LOAD.encode(new byte[61]));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.WRITE_Q_SERIAL.serial(""));
        assertThrows(IllegalArgumentException.class, () -> Maintenance.READ_RPM.serial("x"));
    }

    private static final class FakePort implements Transport {
        final List<String> writes = new ArrayList<>();
        byte[] reply = new byte[0];
        int offset;
        boolean offline, closed;
        byte[] id = identity(), status = frame();

        @Override public void write(byte[] request) throws IOException {
            if (closed) throw new IOException("Closed");
            String command = HexFormat.of().formatHex(request);
            writes.add(command);
            offset = 0;
            reply = switch (command) {
                case "f50026f6" -> id;
                case "f55259f6" -> status;
                default -> new byte[0];
            };
        }

        @Override public int read(byte[] dst, int timeout) {
            if (offline) return 0;
            int length = Math.min(17, reply.length - offset);
            System.arraycopy(reply, offset, dst, 0, length);
            offset += length;
            return length;
        }

        @Override public void close() { closed = true; }
    }

    private static FakePort checkedTitan(int features) {
        FakePort port = new FakePort();
        ByteBuffer.wrap(port.id).putShort(26, (short) 11).put(32, (byte) features).putInt(252, 0xfeeddead);
        for (int i = 0; i < 251; i++) port.id[251] += port.id[i];
        ByteBuffer.wrap(port.status).putShort(14, (short) 11).put(240, (byte) 0);
        return port;
    }

    @Test public void powerAndStopEachRequireOneNewMatchingReadback() throws Exception {
        FakePort port = checkedTitan(0xff);
        try (BikeSession bike = new BikeSession(port)) {
            bike.connect();
            bike.poll();
            port.status[240] = 1;
            bike.send(Control.POWER, 300);
            assertEquals(Integer.valueOf(300), bike.snapshot().targetWatts);
            assertThrows(IllegalStateException.class, () -> bike.send(Control.RESISTANCE, 50));
            port.status[240] = 0; // Stale setpoint is still present when disabled.
            bike.send(Control.POWER_OFF, null);
            assertNull(bike.snapshot().targetWatts);
            bike.send(Control.RESISTANCE, 50);
            port.status[249] = 10;
            bike.send(Control.RAMP_DOWN, 10);
            assertEquals(10, bike.snapshot().rampDown);
            assertEquals(List.of("f50026f6", "f55259f6", "f57873f62c01", "f55259f6",
                    "f57772f6", "f55259f6", "f56459f632", "f57a75f60a", "f55259f6"), port.writes);
        }
    }

    @Test public void wrongModeWattsOrRampAndLostReplyNeverResend() throws Exception {
        for (int mode : new int[]{0, 1, 2}) {
            FakePort port = checkedTitan(0xff);
            try (BikeSession bike = new BikeSession(port)) {
                bike.connect();
                bike.poll();
                port.status[240] = (byte) mode;
                int watts = mode == 1 ? 299 : 300;
                assertThrows(IllegalStateException.class, () -> bike.send(Control.POWER, watts));
                assertEquals(4, port.writes.size());
                assertEquals("f55259f6", port.writes.get(3));
                bike.connect();
                bike.poll();
                assertEquals(6, port.writes.size());
            }
        }
        FakePort port = checkedTitan(0xff);
        try (BikeSession bike = new BikeSession(port)) {
            bike.connect();
            port.status[240] = 1;
            assertThrows(IllegalStateException.class, () -> bike.send(Control.POWER_OFF, null));
            assertThrows(IllegalStateException.class, () -> bike.send(Control.RAMP_DOWN, 5));
            port.offline = true;
            assertThrows(IOException.class, () -> bike.send(Control.POWER, 300));
            assertNull(bike.snapshot());
            assertThrows(IOException.class, () -> bike.send(Control.POWER, 300));
            port.offline = false;
            bike.connect();
            bike.poll();
            assertEquals(List.of("f50026f6", "f57772f6", "f55259f6", "f57a75f605", "f55259f6",
                    "f57873f62c01", "f55259f6", "f50026f6", "f55259f6"), port.writes);
        }
    }

    @Test public void invalidOrUnsupportedWritesStopBeforeTransport() throws Exception {
        for (FakePort port : List.of(checkedTitan(0xff), checkedTitan(0xfd), new FakePort())) {
            try (BikeSession bike = new BikeSession(port)) {
                Titan platform = bike.connect();
                for (int value = 0; value <= 8000; value += 8) {
                    int counts = value;
                    assertThrows(IllegalArgumentException.class, () -> bike.send(Control.POSITION, counts));
                }
                for (int watts : new int[]{0, 14, 801, 32767}) {
                    assertThrows(IllegalArgumentException.class, () -> bike.send(Control.POWER, watts));
                }
                assertThrows(IllegalArgumentException.class, () -> bike.send(Control.RAMP_DOWN, 11));
                if (!platform.is511() || !platform.supports(Titan.POWER_FOLLOW)) {
                    assertThrows(IllegalArgumentException.class, () -> bike.send(Control.POWER, 300));
                    assertThrows(IllegalArgumentException.class, () -> bike.send(Control.RAMP_DOWN, 8));
                }
                assertEquals(List.of("f50026f6"), port.writes);
            }
        }
    }

    @Test public void unplugExpiryAndReconnectNeverReplayWrites() throws Exception {
        AtomicLong now = new AtomicLong();
        FakePort port = new FakePort();
        try (BikeSession bike = new BikeSession(port, now::get)) {
            assertThrows(IOException.class, () -> bike.send(Control.RESISTANCE, 42));
            bike.connect();
            assertSame(bike.poll(), bike.snapshot());
            now.addAndGet(501_000_000);
            assertNull(bike.snapshot());
            bike.send(Control.RESISTANCE, 42);
            assertThrows(IllegalArgumentException.class, () -> bike.send(Control.POWER, 300));
            assertThrows(IllegalArgumentException.class, () -> bike.send(Control.POSITION, 8));
            assertThrows(IllegalArgumentException.class, () -> bike.send(Control.SET_ERROR, 6));
            assertEquals(87, bike.poll().rpm);
            port.offline = true;
            assertThrows(IOException.class, bike::poll);
            assertNull(bike.snapshot());
            assertThrows(IOException.class, () -> bike.send(Control.RESISTANCE, 55));
            port.offline = false;
            bike.connect();
            assertEquals(87, bike.poll().rpm);
            assertEquals(List.of("f50026f6", "f55259f6", "f56459f62a",
                    "f55259f6", "f55259f6", "f50026f6", "f55259f6"), port.writes);
        }
        assertTrue(port.closed);
    }
}
