package org.afferfree.protocol;

import org.junit.Test;

import java.io.IOException;
import java.net.ProtocolException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.*;

public class EquipmentTest {
    private static byte[] hex(String s) { return HexFormat.of().parseHex(s.replace(" ", "")); }
    private static final byte[] RPM = hex("f14103 363830 d3f6");
    private static final byte[] POWER = hex("f14405 3539313230 3bf6");
    private static final byte[] ADC = hex("f14a04 35373630 11f6");
    private static final byte[] LEVEL = hex("f14903 343430 d5f6");

    private static final class Port implements Transport {
        final ArrayDeque<byte[]> replies = new ArrayDeque<>();
        final ArrayList<String> writes = new ArrayList<>();
        int index;
        byte[] next;
        boolean closed;

        Port(byte[]... frames) { replies.addAll(Arrays.asList(frames)); }

        @Override public void write(byte[] request) throws IOException {
            if (closed) throw new IOException("Closed");
            writes.add(HexFormat.of().formatHex(request));
            index = 0;
            next = replies.poll();
        }

        @Override public int read(byte[] buffer, int timeoutMs) {
            assertTrue(timeoutMs > 0);
            if (next == null) return 0;
            int n = Math.min(3, next.length - index);
            System.arraycopy(next, index, buffer, 0, n);
            index += n;
            return n;
        }

        @Override public void close() { closed = true; }
    }

    @Test public void bikePollingAndUnits() throws Exception {
        Port port = new Port(RPM, POWER, ADC, LEVEL);
        try (V1Session session = new V1Session(port)) {
            V1Status s = session.poll();
            assertEquals(86, s.rpm);
            assertEquals(219.5, s.watts(), 0);
            assertEquals(21950, s.powerRaw);
            assertEquals(675, s.adc);
            assertEquals(44, s.resistance);
            assertEquals(35, s.bytes().length);
            assertEquals(List.of("f54136f6", "f54439f6", "f54a3ff6", "f5493ef6"), port.writes);
            assertEquals(44, V1.Query.RESISTANCE.decode(hex("f14904 34343030 06f6")));
        }
        assertTrue(port.closed);
    }

    @Test public void invalidBikeFramesAreDistinctFromTransportLoss() {
        ProtocolException invalid = assertThrows(ProtocolException.class, () ->
                V1Session.readRound(query -> LEVEL)); // Resistance in reply to a cadence request.
        assertTrue(invalid.getCause() instanceof IllegalArgumentException);
        IOException lost = new IOException("Connection lost");
        assertSame(lost, assertThrows(IOException.class, () ->
                V1Session.readRound(query -> { throw lost; })));
    }

    @Test public void rejectsWrongTypeLengthChecksumDigitAndPartialRound() {
        for (byte[] reply : List.of(LEVEL, hex("f14104363830d3f6"), hex("f14103363830d4f6"),
                hex("f14103363830d3f7"), hex("f14103363a30d5f6"), hex("f14103"))) {
            Port port = new Port(reply, POWER, ADC, LEVEL);
            V1Session session = new V1Session(port);
            assertThrows(IOException.class, session::poll);
            assertTrue(port.closed);
            assertEquals(1, port.writes.size());
        }
        Port port = new Port(RPM, POWER, ADC);
        V1Session session = new V1Session(port);
        assertThrows(IOException.class, session::poll);
        assertThrows(IOException.class, session::poll);
        assertEquals(4, port.writes.size());
    }

    @Test public void readsOnlyFactoryTableAndRejectsInterruptedRead() throws Exception {
        Port port = new Port();
        for (int i = 0; i < 31; i++) port.replies.add(hex("f1f70435373630bef6"));
        try (V1Session session = new V1Session(port)) {
            int[] points = session.calibration();
            assertEquals(31, points.length);
            assertEquals(675, points[0]);
            assertEquals(675, points[30]);
            assertEquals("f700f7f6", port.writes.get(0));
            assertEquals("f71e15f6", port.writes.get(30));
            assertThrows(IOException.class, session::calibration);
        }
    }

    @Test public void bikeReplaySkipsBadRoundsAndRecognizesTabletPadding() throws Exception {
        byte[] capture = Files.readAllBytes(Path.of("..", "examples", "bike.bin"));
        capture[16] ^= 1; // first power checksum
        V1Stream stream = new V1Stream();
        List<V1Status> samples = new ArrayList<>();
        for (byte b : capture) stream.accept(new byte[]{b}, 1, samples::add);
        assertEquals(3, samples.size());
        assertEquals(35, stream.skippedBytes());
        assertEquals(219.5, samples.get(1).watts(), 0);
        for (byte[] field : List.of(RPM, POWER, ADC, LEVEL)) {
            stream.accept(Arrays.copyOf(field, 12), 12, samples::add);
        }
        assertEquals(4, samples.size());
        assertEquals(44, samples.get(3).resistance);
        assertEquals(48, stream.skippedBytes());
    }

    private static byte[] identity(int minor, int features) {
        ByteBuffer b = ByteBuffer.allocate(256);
        b.put(hex("deadfeed c0ffeec0")).put(24, (byte) minor).put(26, (byte) 2).put(32, (byte) features);
        b.putInt(252, 0xfeeddead);
        int check = 0;
        for (int i = 0; i < 251; i++) check += b.get(i) & 255;
        return b.put(251, (byte) check).array();
    }

    private static byte[] tread() throws IOException {
        byte[] data = Files.readAllBytes(Path.of("..", "examples", "tread.bin"));
        return Arrays.copyOfRange(data, 512, 768);
    }

    private static void seal(byte[] frame) {
        int sum = 0;
        for (int i = 0; i < 250; i++) sum += frame[i] & 255;
        ByteBuffer.wrap(frame).putShort(254, (short) sum);
    }

    private static byte[] ack(int id) {
        ByteBuffer b = ByteBuffer.allocate(84).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(0xc0defeed).putInt(id).putInt(80, 0xdeadbeef);
        int sum = 0;
        for (int i = 0; i < 76; i++) sum += b.get(i) & 255;
        return b.putShort(76, (short) sum).array();
    }

    @Test public void prismIdentificationAndStatusLayouts() throws Exception {
        assertEquals(206, new Prism(identity(21, 255)).statusSize);
        assertEquals(256, new Prism(identity(22, 255)).statusSize);
        assertFalse(new Prism(identity(29, 255)).supports(3));
        Prism p = new Prism(identity(30, 0x88));
        assertTrue(p.supports(7));
        assertTrue(p.supports(3));
        assertEquals(2, p.major);
        assertEquals(30, p.minor);
        assertThrows(IllegalArgumentException.class, () -> new Titan(identity(30, 0x88)));
        byte[] corrupt = identity(30, 0x88);
        corrupt[251]++;
        assertThrows(IllegalArgumentException.class, () -> new Prism(corrupt));
        Port other = new Port(ByteBuffer.allocate(256).put(hex("deadfeeddeadbeef")).array());
        try (TreadSession session = new TreadSession(other)) {
            assertThrows(IOException.class, session::connect);
            assertThrows(IOException.class, session::poll);
            assertEquals(List.of("f50026f6"), other.writes);
        }
        Port legacy = new Port(identity(21, 0), Arrays.copyOf(tread(), 206));
        try (TreadSession session = new TreadSession(legacy)) {
            session.connect();
            TreadStatus sample = session.poll();
            assertEquals(65, sample.speed);
            assertEquals(30, sample.incline);
            assertEquals(70, sample.targetSpeed);
            assertEquals(35, sample.targetIncline);
            assertEquals(1, sample.key);
            assertEquals(1, sample.person);
            assertEquals(130, sample.rpm);
            assertEquals("1.2.3", sample.firmware);
            assertEquals("2.30", sample.scFirmware);
            assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.INCLINE, 50));
            assertEquals(2, legacy.writes.size());
        }
    }

    @Test public void variantHealthLockAndAdcLayoutIsReadOnly() throws Exception {
        byte[] data = tread();
        ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(12, 513).putInt(201, 256)
                .put(205, (byte) 0).putShort(206, (short) 123).putShort(208, (short) 1789).put(210, (byte) 1);
        seal(data);
        TreadStatus legacy = new TreadStatus(data, true);
        assertEquals(0, legacy.health);
        assertEquals(-1, legacy.sleepLock());
        byte[] platform = identity(30, 0x88);
        platform[33] = 3;
        platform[251] += 3;
        for (int product : new int[]{Prism.PRODUCT_L, Prism.PRODUCT_B}) {
            Port port = new Port(platform, data);
            try (TreadSession session = new TreadSession(port, product)) {
                assertTrue(session.connect().supports(Prism.ADC_CALIBRATION));
                TreadStatus status = session.poll();
                assertEquals("513", status.boardHardware());
                assertEquals(256, status.health);
                assertEquals(0, status.sleepLock());
                assertEquals(123, status.adcLow);
                assertEquals(1789, status.adcHigh);
                assertTrue(status.adcCalibrated);
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 0));
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.INCLINE, 35));
                assertEquals(2, port.writes.size());
            }
        }
        TreadStatus noLock = new TreadStatus(data, true, true, false, true);
        assertEquals(-1, noLock.sleepLock());
        assertEquals(123 << 8, noLock.adcLow);
    }

    private static byte[] originalTread() throws IOException {
        byte[] data = tread();
        data[110] = 50;
        Arrays.fill(data, 201, 206, (byte) 0);
        seal(data);
        return data;
    }

    @Test public void rawDualKnobFlagDoesNotBypassTheTabletCheck() {
        byte[] id = identity(74, 0xff);
        id[33] = 1;
        id[251]++;
        Prism platform = new Prism(id);
        assertTrue(platform.supports(Prism.DUAL_KNOB));
        assertFalse(platform.supportsLegacy(Prism.DUAL_KNOB, false, null));
        assertFalse(platform.supportsLegacy(Prism.DUAL_KNOB, false, "PLTN-OTHER"));
        assertTrue(platform.supportsLegacy(Prism.DUAL_KNOB, false, "PLTN-RTR01"));
        assertFalse(new Prism(identity(50, 0xff)).supportsLegacy(Prism.DUAL_KNOB, false, "PLTN-RTR01"));
    }

    @Test public void faultsAndUnconfirmedLayoutsInhibitMotionButAllowStop() throws Exception {
        for (int[] c : new int[][]{{50, 50, 0x88, 64}, {74, 74, 0x88, 128}, {74, 74, 0x88, 256},
                {74, 74, 0x88, 384}, {75, 75, 0x88, 0}, {50, 74, 0x88, 0}, {50, 50, 8, 0},
                {50, 50, 0x80, 0}, {30, 30, 0x88, 0}}) {
            byte[] data = originalTread();
            data[110] = (byte) c[1];
            ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).putInt(201, c[3]);
            seal(data);
            Port port = new Port(identity(c[0], c[2]), data, ack(0xf70915f4));
            try (TreadSession session = new TreadSession(port)) {
                session.connect();
                session.poll();
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 50));
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.INCLINE, 35));
                assertEquals(2, port.writes.size());
                session.adjust(Prism.Control.SPEED, 0);
                assertEquals(3, port.writes.size());
            }
        }
    }

    @Test public void treadWireVectorsAndSingleMotorWrite() throws Exception {
        String padding = "00".repeat(63);
        String poll = "edfedec0f402f6f7010000000200000000" + padding + "6f060000efbeadde";
        String speed = "edfedec0f41509f7400000000200000041" + padding + "15060000efbeadde";
        String incline = "edfedec0f4160af7400000000200000023" + padding + "f9050000efbeadde";
        assertArrayEquals(hex(poll), Prism.poll());
        Port port = new Port(identity(50, 0x88), originalTread(), ack(0xf70915f4), originalTread(), ack(0xf70a16f4));
        try (TreadSession session = new TreadSession(port)) {
            session.connect();
            assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 65));
            session.poll();
            session.adjust(Prism.Control.SPEED, 65);
            assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.INCLINE, 35));
            session.poll();
            session.adjust(Prism.Control.INCLINE, 35);
            assertEquals(List.of("f50026f6", poll, speed, poll, incline), port.writes);
        }
    }

    @Test public void noMotionOnLockedStaleOrInvalidData() throws Exception {
        for (int offset : new int[]{52, 92, 94, 96, 128, 134, 205}) {
            byte[] data = originalTread();
            data[offset] = (byte) (offset == 205 ? 1 : 0);
            seal(data);
            Port port = new Port(identity(50, 0x88), data, ack(0xf70915f4));
            try (TreadSession session = new TreadSession(port)) {
                session.connect();
                session.poll();
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 50));
                assertEquals(2, port.writes.size());
                session.adjust(Prism.Control.SPEED, 0);
                assertEquals(3, port.writes.size());
            }
        }
        AtomicLong time = new AtomicLong();
        Port port = new Port(identity(50, 0x88), originalTread());
        try (TreadSession session = new TreadSession(port, time::get)) {
            session.connect();
            session.poll();
            assertThrows(IllegalArgumentException.class, () -> session.adjust(Prism.Control.SPEED, 126));
            assertThrows(IllegalArgumentException.class, () -> session.adjust(Prism.Control.INCLINE, 34));
            time.addAndGet(501_000_000);
            assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.INCLINE, 35));
            assertEquals(2, port.writes.size());
        }
    }

    @Test public void stopRequiresStationaryReportThenLocalRestartBeforeNewSpeed() throws Exception {
        byte[] slowing = originalTread(), stopped = originalTread();
        slowing[94] = 0;
        stopped[92] = stopped[94] = 0;
        seal(slowing);
        seal(stopped);
        Port port = new Port(identity(50, 0x88), originalTread(), ack(0xf70915f4), originalTread(), slowing,
                originalTread(), stopped, originalTread(), ack(0xf70915f4));
        try (TreadSession session = new TreadSession(port)) {
            session.connect();
            session.poll();
            session.adjust(Prism.Control.SPEED, 0);
            for (int i = 0; i < 4; i++) {
                session.poll();
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 60));
                assertEquals(4 + i, port.writes.size());
            }
            session.poll();
            session.adjust(Prism.Control.SPEED, 60);
            assertEquals(9, port.writes.size());
        }
    }

    @Test public void anUnconfirmedStationaryReportCannotClearTheStopLatch() throws Exception {
        for (int offset : new int[]{110, 201, 202}) {
            byte[] stopped = originalTread();
            stopped[92] = stopped[94] = 0;
            stopped[offset]++;
            seal(stopped);
            Port port = new Port(identity(50, 0x88), ack(0xf70915f4), stopped, originalTread());
            try (TreadSession session = new TreadSession(port)) {
                session.connect();
                session.adjust(Prism.Control.SPEED, 0);
                session.poll();
                session.poll();
                assertThrows(IllegalStateException.class, () -> session.adjust(Prism.Control.SPEED, 55));
                assertEquals(4, port.writes.size());
            }
        }
    }

    @Test public void aCorruptReplyNeverRetriesOrReplaysAMotorRequest() throws Exception {
        for (byte[] response : List.of(ack(0xf70a16f4), new byte[0], new byte[84])) {
            Port port = new Port(identity(50, 0x88), originalTread(), response, identity(50, 0x88), originalTread());
            try (TreadSession session = new TreadSession(port)) {
                session.connect();
                session.poll();
                assertThrows(IOException.class, () -> session.adjust(Prism.Control.SPEED, 70));
                assertThrows(IOException.class, session::poll);
                session.connect();
                session.poll();
                assertEquals(5, port.writes.size());
                assertEquals("f50026f6", port.writes.get(3));
            }
        }
    }

    @Test public void treadCaptureRecoversFromCorruptionWithoutCrossingFrames() throws Exception {
        byte[] capture = Files.readAllBytes(Path.of("..", "examples", "tread.bin"));
        capture[256 + 92] ^= 1;
        StatusStream stream = StatusStream.tread(256, true);
        List<TreadStatus> samples = new ArrayList<>();
        for (byte b : capture) stream.accept(new byte[]{b}, 1, frame -> samples.add(new TreadStatus(frame, true)));
        assertEquals(3, samples.size());
        assertEquals(256, stream.skippedBytes());
        assertEquals(65, samples.get(1).speed);
        byte[] broken = tread();
        broken[254]++;
        assertThrows(IllegalArgumentException.class, () -> new TreadStatus(broken, true));
        assertThrows(IllegalArgumentException.class, () -> new TreadStatus(new byte[206], false));
    }
}
