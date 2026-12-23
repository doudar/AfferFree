package org.afferfree;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.Titan;
import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class BikeBinderTest {
    private static final String DESCRIPTOR = "com.onepeloton.affernetservice.IBikeInterface";
    private final BikeStatus status = new BikeStatus(ByteBuffer.allocate(256)
            .putInt(0xdeadbeef).putInt(32, 82).putInt(36, 40).putInt(40, 44)
            .putInt(44, -19).putInt(48, 3123).putInt(68, 21075).putInt(252, 0xccddeeff)
            .array(), false, false);
    private byte[] write;
    private boolean connected = true;
    private final BikeBinder binder = new BikeBinder(new BikeBinder.Controller() {
        @Override public BikeStatus snapshot() { return connected ? status : null; }
        @Override public Titan platform() { return null; }
        @Override public String message() { return ""; }
        @Override public void request(int code) {}
        @Override public void send(Control c, Integer value) { write = c.encode(value); }
    });

    @After public void close() { binder.close(); }

    private void call(int code, Consumer<Parcel> args, Consumer<Parcel> read) throws RemoteException {
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            args.accept(data);
            assertTrue(binder.transact(code, data, reply, 0));
            reply.readException();
            read.accept(reply);
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    private void checkSnapshot(Parcel reply) {
        assertEquals(1, reply.readInt());
        assertEquals(82L, reply.readLong());
        assertEquals(21075L, reply.readLong());
        assertEquals(3123L, reply.readLong());
        assertEquals(-19L, reply.readLong());
        assertEquals(40, reply.readInt());
        assertEquals(44, reply.readInt());
        assertEquals("0.0", reply.readString());
        assertArrayEquals(status.bytes(), reply.createByteArray());
        readBikeTail(reply, 0, 0);
    }

    /** Independent reader from field 9 through 65, including both fixed-size error maps. */
    static void readBikeTail(Parcel p, int expectedAdc, int brake) {
        for (int i = 9; i <= 65; i++) {
            assertTrue("Missing field " + i, p.dataAvail() >= 4);
            switch (i) {
                case 9, 17, 19, 21, 23, 25, 27, 29, 30, 31, 32, 35, 36, 44, 47 -> p.readString();
                case 26 -> p.readIntArray(new int[15]);
                case 33, 40, 43, 51 -> p.readFloat();
                case 41 -> assertEquals(brake, p.readInt());
                case 48 -> assertEquals(expectedAdc, p.readInt());
                case 57 -> assertNull(p.readString()); // null Parcelable
                case 62 -> p.readIntArray(new int[5]);
                case 63, 64 -> assertEquals("", p.readString());
                case 65 -> assertEquals(0, p.readInt());
                default -> p.readInt();
            }
        }
        assertEquals(0, p.dataAvail());
    }

    @Test public void snapshotAndDisconnect() throws Exception {
        call(14, p -> {}, this::checkSnapshot);
        connected = false;
        call(14, p -> {}, p -> assertEquals(0, p.readInt()));
    }

    @Test public void controlsReachWire() throws Exception {
        call(7, p -> p.writeInt(44), p -> {});
        assertArrayEquals(new byte[]{-11, 0x64, 0x59, -10, 44}, write);
        call(51, p -> p.writeInt(300), p -> {});
        assertArrayEquals(new byte[]{-11, 0x78, 0x73, -10, 44, 1}, write);
        call(52, p -> {}, p -> {});
        assertArrayEquals(new byte[]{-11, 0x77, 0x72, -10}, write);
        write = null;
        assertThrows(IllegalStateException.class, () -> call(19, p -> p.writeInt(1200), p -> {}));
        call(54, p -> p.writeInt(11), p -> assertEquals(0, p.readInt()));
        assertNull(write);
        call(53, p -> p.writeInt(4), p -> assertEquals(0, p.readInt()));
        assertNull(write);
        call(53, p -> p.writeInt(5), p -> assertEquals(1, p.readInt()));
        assertArrayEquals(new byte[]{-11, 0x79, 0x74, -10, 5}, write);
    }

    @Test public void oneWayResistanceHasNoReplyParcel() throws Exception {
        Parcel data = Parcel.obtain();
        try {
            data.writeInterfaceToken(DESCRIPTOR);
            data.writeInt(35);
            assertTrue(binder.transact(7, data, null, IBinder.FLAG_ONEWAY));
            assertArrayEquals(new byte[]{-11, 0x64, 0x59, -10, 35}, write);
        } finally {
            data.recycle();
        }
    }

    @Test public void callbackLifecycle() throws Exception {
        AtomicInteger received = new AtomicInteger();
        Binder client = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                data.enforceInterface("com.onepeloton.affernetservice.IBikeCallback");
                assertEquals(IBinder.FLAG_ONEWAY, flags);
                if (code == 1) checkSnapshot(data);
                else {
                    assertEquals(2, code);
                    assertEquals(15L, data.readLong());
                }
                received.incrementAndGet();
                return true;
            }
        };
        Consumer<Parcel> registration = p -> {
            p.writeStrongBinder(client);
            p.writeString("test");
        };
        call(15, registration, p -> {});
        binder.publish(status);
        binder.offline();
        call(16, registration, p -> {});
        binder.publish(status);
        assertEquals(2, received.get());
    }
}
