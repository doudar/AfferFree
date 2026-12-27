package org.afferfree;

import android.os.SystemClock;

import org.afferfree.protocol.BikeSession;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.junit.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

/** Replay transfers below the real CDC setup, USB read loop and Titan frame parser. */
public class UsbPortTest {
    private static final UsbPort.Layout TITAN = new UsbPort.Layout(0, 1, 0x81, 0x01, 64);
    private final FakeIo io = new FakeIo();
    private final List<String> lines = new ArrayList<>();
    private final UsbTrace trace = new UsbTrace(lines::add);

    private static class FakeIo implements UsbPort.Io {
        final List<Integer> claimed = new ArrayList<>(), released = new ArrayList<>();
        final List<Integer> controls = new ArrayList<>(), timeouts = new ArrayList<>();
        final List<byte[]> writes = new ArrayList<>();
        final ArrayDeque<byte[]> packets = new ArrayDeque<>();
        int busy = -1, codingResult = 7, stateResult, shortWrite = -1, closes;
        boolean ftdi, emptyAtDeadline, aurora;
        int divisor;

        void enqueue(byte[] frame) {
            for (int i = 0; i < frame.length; i += 64) {
                packets.add(Arrays.copyOfRange(frame, i, Math.min(i + 64, frame.length)));
            }
        }

        @Override public boolean claim(int id, boolean force) {
            assertEquals(!aurora, force);
            claimed.add(id);
            return id != busy;
        }

        @Override public int control(int type, int request, int value, int index, byte[] bytes, int timeoutMs) {
            controls.add(request);
            assertTrue(timeoutMs > 0);
            assertEquals(0, index);
            if (ftdi) {
                assertEquals(0x40, type);
                if (request == 3) divisor = value;
                return 0;
            }
            assertEquals(0x21, type);
            if (request == 0x20) {
                assertEquals(0, value);
                assertArrayEquals(new byte[]{0, (byte) 0xc2, 1, 0, 0, 0, 8}, bytes);
                return codingResult;
            }
            assertEquals(0x22, request);
            assertEquals(3, value);
            assertNull(bytes);
            return stateResult;
        }

        @Override public int bulk(int address, byte[] bytes, int length, int timeoutMs) {
            assertTrue(timeoutMs > 0);
            if (address == 1) {
                writes.add(Arrays.copyOf(bytes, length));
                return shortWrite < 0 ? length : shortWrite;
            }
            assertEquals(0x81, address);
            assertEquals(64, length);
            timeouts.add(timeoutMs);
            if (emptyAtDeadline) {
                emptyAtDeadline = false;
                SystemClock.sleep(timeoutMs);
                return 0;
            }
            if (packets.isEmpty()) return -1;
            byte[] next = packets.remove();
            System.arraycopy(next, 0, bytes, 0, next.length);
            return next.length;
        }

        @Override public void release(int id) { released.add(id); }
        @Override public void close() { closes++; }
    }

    private UsbPort aurora() throws IOException {
        io.aurora = io.ftdi = true;
        return new UsbPort(Machine.AURORA, new UsbPort.Layout(-1, 0, 0x81, 1, 64), io, trace);
    }

    @Test public void auroraBridgeIsSpecificAndDoesNotReclassifyBikeAdapters() {
        assertTrue(AuroraUsb.g700("G700", "board"));
        assertTrue(AuroraUsb.g700("unknown", "g700"));
        assertFalse(AuroraUsb.g700("development-g700", null));
        assertTrue(AuroraUsb.bridge(0x0403, 0x6015));
        assertFalse(AuroraUsb.bridge(0x0403, 0x6001));
        assertFalse(AuroraUsb.bridge(0x317e, 0xa00c));
        assertFalse(AuroraUsb.bridge(0x0e8d, 0x7961));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
    }

    @Test public void deniedAuroraUsbPermissionRetriesOnceOnTheNextForegroundVisit() {
        AuroraUsb.Ownership owner = new AuroraUsb.Ownership();
        assertFalse(owner.prompt(false, 8));
        owner.opened();
        assertTrue(owner.prompt(true, 8));
        assertTrue(owner.permissionMissing());
        for (int i = 0; i < 10; i++) assertFalse(owner.prompt(true, 8));
        assertFalse(owner.prompt(false, 8));
        owner.opened();
        assertFalse(owner.permissionMissing());
        assertTrue(owner.prompt(true, 8));
        assertFalse(owner.prompt(true, 8));
        owner.granted();
        assertFalse(owner.permissionMissing());
        assertFalse(owner.prompt(true, 8));
        assertTrue(owner.prompt(true, 9));
        owner.live();
        owner.opened();
        assertTrue(owner.active);
        assertFalse(owner.prompt(false, 9));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, true, owner.active, 2, 1));
    }

    @Test public void auroraOnlyRequestsStockReleaseOnLaunchOrRecoveryAndBoundsRetries() {
        AuroraUsb.Ownership owner = new AuroraUsb.Ownership();
        assertFalse(owner.request(false, 3006002, 0));
        for (int version : new int[]{0, 3000001, 3004001, 3006003}) {
            assertFalse(owner.request(true, version, 0));
        }
        assertTrue(owner.request(true, 3006002, 100));
        assertFalse(owner.request(true, 3006002, 100000)); // No service stop loop while USB remains busy.
        owner.live();
        assertFalse(owner.request(false, 3006002, 200));
        assertTrue(owner.request(false, 3006002, 30100));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, true, owner.active, 2, 1));
        owner.live();
        assertTrue(owner.request(false, 3006002, 60100));
        assertFalse(org.afferfree.protocol.AuroraHandoff.first(true, false, owner.active, 2, 1));
    }

    @Test public void auroraUsesNonForcedFtdiClaimAndOnlyOneFixedStartupStop() throws Exception {
        try (UsbPort port = aurora()) {
            assertEquals(Arrays.asList(0), io.claimed);
            assertEquals(Arrays.asList(2, 3, 4), io.controls);
            assertEquals(0xc034, io.divisor);
            io.packets.add(new byte[]{1, 0});
            io.packets.add(new byte[]{1, 0, (byte) 0xaa, 7, 6});
            byte[] buffer = new byte[64];
            assertEquals(3, port.read(buffer, 100));
            assertArrayEquals(new byte[]{(byte) 0xaa, 7, 6}, Arrays.copyOf(buffer, 3));
            assertThrows(IOException.class, () -> port.write(new byte[]{0}));
            assertTrue(io.writes.isEmpty());
            port.stopAuroraOnce();
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertEquals(1, io.writes.size());
            assertArrayEquals(new byte[]{(byte) 0xaa, 0, (byte) 0xac, 0, 2, 0, 0}, io.writes.get(0));
            io.packets.add(new byte[]{1, 8, 0});
            assertThrows(IOException.class, () -> port.read(buffer, 100));
        }
        assertEquals(Arrays.asList(0), io.released);
        assertEquals(1, io.closes);
    }

    @Test public void consoleWritesAreTypedBoundedAndNeverRetried() throws Exception {
        UsbPort port = aurora();
        AuroraConsole.Command lock = new AuroraConsole.Command(AuroraConsole.Kind.LOCK, 255);
        try (port) {
            port.applyAurora(lock);
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.UNLOCK, 1));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.KEEP_ALIVE, 1));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 31));
            port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.GRADE, 25));
            assertArrayEquals(new byte[]{-86, 0, -42, 0, 1, -1}, io.writes.get(0));
            assertArrayEquals(new byte[]{-86, 0, -42, 0, 1, 1}, io.writes.get(1));
            assertArrayEquals(io.writes.get(1), io.writes.get(2));
            assertArrayEquals(new byte[]{-86, 0, -84, 0, 2, 0, 31}, io.writes.get(3));
            assertArrayEquals(new byte[]{-86, 0, -62, 0, 2, 0, 25}, io.writes.get(4));
            for (AuroraConsole.Kind kind : AuroraConsole.Kind.values()) {
                assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(kind, -1)));
                assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(kind, 256)));
            }
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 0)));
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.SPEED, 126)));
            assertThrows(IOException.class, () -> port.applyAurora(new AuroraConsole.Command(AuroraConsole.Kind.GRADE, 151)));
            assertThrows(IOException.class, () -> port.write(io.writes.get(1)));
            io.shortWrite = 2;
            assertThrows(IOException.class, () -> port.applyAurora(lock));
        }
        assertThrows(IOException.class, () -> port.applyAurora(lock));
        assertEquals(6, io.writes.size());
    }

    @Test public void busyBridgeAndShortStartupWriteCannotQueueOrForceAnything() throws Exception {
        io.busy = 0;
        assertThrows(UsbPort.Busy.class, this::aurora);
        assertTrue(io.controls.isEmpty());
        assertTrue(io.writes.isEmpty());
        assertTrue(io.released.isEmpty());
        assertEquals(1, io.closes);
        io.busy = -1;
        io.shortWrite = 3;
        try (UsbPort port = aurora()) {
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertThrows(IOException.class, port::stopAuroraOnce);
            assertEquals(1, io.writes.size());
        }
    }

    private UsbPort open() throws IOException {
        Machine machine = Machine.usb(0x317e, 0xa005);
        assertEquals(Machine.PLUS, machine);
        trace.opening(machine, Titan.VENDOR, Titan.PRODUCT);
        return new UsbPort(machine, TITAN, io, trace);
    }

    private void logged(String part) {
        for (String line : lines) if (line.contains(part)) return;
        fail("Missing " + part + " in " + lines);
    }

    private static byte[] identity() {
        return ByteBuffer.allocate(256).putInt(0xdeadfeed).putInt(0xdeadbeef)
                .put("private-serial".getBytes(StandardCharsets.US_ASCII)).array();
    }

    @Test public void titanCdcHandlesEmptyPacketsAndFragmentedRepliesAndLimitsLogging() throws Exception {
        byte[] status = ByteBuffer.allocate(256).putInt(0xdeadbeef)
                .putInt(32, 88).putInt(68, 23971).putInt(252, 0xccddeeff).array();
        io.enqueue(identity());
        io.packets.add(new byte[0]); // ZLP after the full-size identification reply
        io.enqueue(status);
        io.enqueue(status);
        try (BikeSession session = new BikeSession(open())) {
            assertEquals(Arrays.asList(0, 1), io.claimed);
            assertEquals(Arrays.asList(0x20, 0x22), io.controls);
            trace.stage("identify");
            assertEquals("private-serial", session.connect().serial);
            trace.stage("sync-time");
            session.send(Control.SYNC_TIME, null);
            trace.stage("poll");
            assertEquals(88, session.poll().rpm);
            trace.sample();
            int first = lines.size();
            assertEquals(23971, session.poll().powerRaw);
            trace.sample();
            assertEquals(first, lines.size());
            trace.summary();
            logged("permission=true transport=CDC-ACM");
            logged("claimInterface id=0 force=true ok=true");
            logged("claimInterface id=1 force=true ok=true");
            logged("SET_LINE_CODING 115200 8N1 request=0x20 value=0 index=0 expected=7 rc=7");
            logged("SET_CONTROL_LINE_STATE DTR+RTS request=0x22 value=3 index=0 expected=0 rc=0");
            logged("phase=identify bulk-IN requested=64 rc=64");
            logged("phase=poll bulk-IN requested=64 rc=0");
            logged("reads=13 rxBytes=768 emptyReads=1 writes=4 txBytes=24 bulkErrors=0 samples=2");
            assertFalse(lines.toString().contains("private-serial"));
            assertFalse(lines.toString().contains("23971"));
            trace.summary();
            logged("reads=0 rxBytes=0 emptyReads=0 writes=0 txBytes=0 bulkErrors=0 samples=0");
            assertTrue(io.timeouts.get(0) > Titan.TIMEOUT_MS);
            assertTrue(io.timeouts.get(4) <= Titan.TIMEOUT_MS);
            assertTrue(io.timeouts.get(5) <= io.timeouts.get(4));
            assertArrayEquals(Titan.identify(), io.writes.get(0));
            assertArrayEquals(Titan.poll(), io.writes.get(2));
            assertEquals(4, io.writes.size());
        }
        assertEquals(Arrays.asList(1, 0), io.released);
        assertEquals(1, io.closes);
    }

    @Test public void failedClaimReleasesOnlyClaimedInterfacesAndNeverWrites() {
        io.busy = 0;
        assertThrows(IOException.class, this::open);
        logged("claimInterface id=0 force=true ok=false");
        assertTrue(io.released.isEmpty());
        io.busy = 1;
        assertThrows(IOException.class, this::open);
        logged("claimInterface id=1 force=true ok=false");
        assertEquals(Arrays.asList(0), io.released);
        assertEquals(2, io.closes);
        assertTrue(io.controls.isEmpty());
        assertTrue(io.writes.isEmpty());
    }

    @Test public void shortLineCodingAndFailedDtrExposeActualResults() {
        io.codingResult = 6;
        assertThrows(IOException.class, this::open);
        logged("expected=7 rc=6");
        assertEquals(Arrays.asList(0x20), io.controls);
        io.codingResult = 7;
        io.stateResult = -1;
        assertThrows(IOException.class, this::open);
        logged("expected=0 rc=-1");
        assertEquals(2, io.closes);
        assertTrue(io.writes.isEmpty());
    }

    @Test public void partialFrameThenNegativeReadReportsProgressAndNoSample() throws Exception {
        io.enqueue(new byte[128]);
        try (BikeSession session = new BikeSession(open())) {
            trace.stage("identify");
            trace.failure(assertThrows(IOException.class, session::connect), 1000);
            trace.summary();
            logged("phase=identify bulk-IN requested=64 rc=-1");
            logged("phase=identify failed=IOException retryMs=1000");
            logged("reads=3 rxBytes=128 emptyReads=0 writes=1 txBytes=4 bulkErrors=1 samples=0");
            assertThrows(IOException.class, session::poll);
            assertNull(session.snapshot());
            assertEquals(1, io.writes.size());
        }
    }

    @Test public void emptyPacketsCannotExtendTheDeadlineOrFloodTheLog() throws Exception {
        try (UsbPort port = open()) {
            byte[] buffer = new byte[256];
            assertEquals(0, port.read(buffer, 0));
            assertTrue(io.timeouts.isEmpty());
            int setup = lines.size();
            for (int i = 0; i < 40; i++) io.packets.add(new byte[0]);
            io.packets.add(new byte[]{11});
            assertEquals(1, port.read(buffer, 500));
            assertEquals(11, buffer[0]);
            assertTrue(lines.size() - setup <= 16);
            io.emptyAtDeadline = true;
            assertEquals(0, port.read(buffer, 10));
            assertEquals(42, io.timeouts.size());
            trace.summary();
            logged("reads=42 rxBytes=1 emptyReads=41");
        }
    }

    @Test public void alternatePlatformReportsTheFailedMarkerWithoutTryingStatus() throws Exception {
        io.enqueue(ByteBuffer.wrap(identity()).putInt(50, 0xf1fff0f3).array());
        try (BikeSession session = new BikeSession(open())) {
            trace.stage("identify");
            trace.failure(assertThrows(IOException.class, session::connect), 1000);
            trace.summary();
            logged("phase=identify failed=invalid-reply field=alternate-platform");
            logged("lastFailure=identify/invalid-reply field=alternate-platform");
            assertThrows(IOException.class, session::poll);
            assertEquals(1, io.writes.size());
            assertFalse(lines.toString().contains("private-serial"));
        }
    }

    @Test public void invalidStatusCannotBecomeTelemetryOrLeakFailureText() throws Exception {
        io.enqueue(identity());
        io.enqueue(ByteBuffer.allocate(256).putInt(0xdeadbeef).array());
        try (BikeSession session = new BikeSession(open())) {
            session.connect();
            trace.stage("poll");
            trace.failure(assertThrows(IOException.class, session::poll), 2000);
            logged("phase=poll failed=invalid-reply field=status-trailer retryMs=2000");
            assertNull(session.snapshot());
            trace.failure(new IOException("private-serial"), 4000);
            assertFalse(lines.toString().contains("private-serial"));
        }
    }

    @Test public void shortWriteFailsOnceWithoutReadingOrRetrying() throws Exception {
        io.shortWrite = 2;
        try (BikeSession session = new BikeSession(open())) {
            trace.stage("identify");
            assertThrows(IOException.class, session::connect);
            logged("phase=identify bulk-OUT requested=4 rc=2");
            assertEquals(1, io.writes.size());
            assertTrue(io.timeouts.isEmpty());
        }
    }

    @Test public void diagnosticProductsNeverClaimUsb() {
        for (Machine type : Machine.values()) {
            if (!type.diagnosticsOnly()) continue;
            assertThrows(IOException.class, () -> new UsbPort(type, TITAN, io, trace));
        }
        assertTrue(io.claimed.isEmpty());
        assertTrue(io.controls.isEmpty());
        assertTrue(io.writes.isEmpty());
    }

    @Test public void flatironUsesItsOwnBaudAndPublishesAReadOnlyBikeSnapshot() throws Exception {
        io.ftdi = true;
        var layout = new UsbPort.Layout(-1, 0, 0x81, 1, 64);
        try (var session = new org.afferfree.protocol.FlatironSession(new UsbPort(Machine.FLATIRON, layout, io, trace))) {
            assertEquals(26, io.divisor);
            io.packets.add(new byte[]{1, 0, 1, 3, 4, 2, 10, 6, 80, 1, 74, 1, 19, 1, 6, 59, 0});
            var sample = session.poll();
            assertEquals(1, io.writes.size());
            assertEquals(64, io.writes.get(0).length);
            var out = android.os.Parcel.obtain();
            try {
                V1Parcel.writeFlatiron(out, sample);
                out.setDataPosition(0);
                assertEquals(1, out.readInt());
                assertEquals(80, out.readLong());
                assertEquals(27500, out.readLong());
                assertEquals(0, out.readLong());
                assertEquals(0, out.readLong());
                assertEquals(52, out.readInt());
                assertEquals(52, out.readInt());
                assertEquals("", out.readString());
                assertArrayEquals(sample.bytes(), out.createByteArray());
                BikeBinderTest.readBikeTail(out, 0, 330);
            } finally {
                out.recycle();
            }
        }
    }

    @Test public void prismUsbStillReadsWithoutPlatformButRequiresAnExplicitOriginalForControl() {
        String denied = Machine.readPlatform(key -> { throw new SecurityException(key); });
        for (int product : new int[]{Prism.PRODUCT, Prism.PRODUCT_L, Prism.PRODUCT_B}) {
            Machine usb = Machine.usb(Prism.VENDOR, product);
            for (String name : new String[]{denied, "", "unknown", "prism-l", "prism-b"}) {
                assertEquals(Machine.TREAD, Machine.controller(name, usb));
                assertTrue(BikeService.readOnlyPrism(product, name));
            }
            assertEquals(product != Prism.PRODUCT, BikeService.readOnlyPrism(product, " PRISM "));
        }
    }

    @Test public void ftdiStillStripsEachModemHeaderAndSkipsStatusOnlyPackets() throws Exception {
        assertEquals(Machine.TREAD, Machine.usb(Prism.VENDOR, Prism.PRODUCT));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6001));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
        io.ftdi = true;
        try (UsbPort port = new UsbPort(Machine.BIKE, new UsbPort.Layout(-1, 0, 0x81, 1, 64), io, trace)) {
            assertEquals(Arrays.asList(0), io.claimed);
            assertEquals(Arrays.asList(0, 2, 3, 4, 9), io.controls);
            io.packets.add(new byte[]{1, 0});
            io.packets.add(new byte[]{1, 0, 11, 22});
            byte[] result = new byte[256];
            assertEquals(2, port.read(result, 100));
            assertArrayEquals(new byte[]{11, 22}, Arrays.copyOf(result, 2));
        }
    }
}
