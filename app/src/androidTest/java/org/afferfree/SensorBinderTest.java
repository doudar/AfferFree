package org.afferfree;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import org.afferfree.client.AfferFree;
import org.afferfree.client.IMetricsListener;
import org.afferfree.protocol.Prism;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.Assert.*;

public class SensorBinderTest {
    private static void transact(IBinder service, int code, Consumer<Parcel> input, Consumer<Parcel> output)
            throws RemoteException {
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(service.getInterfaceDescriptor());
            input.accept(data);
            assertTrue(service.transact(code, data, reply, 0));
            reply.readException();
            output.accept(reply);
            assertEquals(0, reply.dataAvail());
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    @Test public void onlySelectSupportedUsbControllers() {
        assertEquals(Machine.NONE, Machine.usb(0, 0));
        assertEquals(Machine.NONE, Machine.usb(0x0403, 0xa005));
        assertEquals(Machine.NONE, Machine.usb(0x317e, 0x6001));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
        assertEquals(Machine.PLUS, Machine.usb(0x317e, 0xa005));
        assertEquals(Machine.TREAD, Machine.usb(0x317e, 0xa004));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6001));
        assertEquals(Machine.NONE, Machine.usb(0x317e, 0xa009));
    }

    @Test public void originalBikeCallbackRegistrationRateAndTable() throws Exception {
        int[] points = new int[31];
        points[30] = 995;
        V1Binder binder = new V1Binder(() -> points);
        AtomicInteger count = new AtomicInteger();
        Binder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel in, Parcel out, int flags) {
                in.enforceInterface("com.onepeloton.affernetservice.IV1Callback");
                assertEquals(1, code);
                assertEquals(1, in.readInt());
                assertEquals(83, in.readLong());
                assertEquals(21850, in.readLong());
                assertEquals(0, in.readLong());
                assertEquals(0, in.readLong());
                assertEquals(42, in.readInt());
                assertEquals(42, in.readInt());
                assertEquals("3.1", in.readString());
                assertArrayEquals(new byte[12], in.createByteArray());
                BikeBinderTest.readBikeTail(in, 654, 0);
                count.incrementAndGet();
                return true;
            }
        };
        Consumer<Parcel> client = p -> {
            p.writeStrongBinder(callback);
            p.writeString("test");
        };
        V1Parcel sample = new V1Parcel(Samples.original());
        try {
            // Factory 2.4.444 registration has no trailing client string.
            transact(binder, 1, p -> p.writeStrongBinder(callback), p -> {});
            transact(binder, 4, p -> p.writeInt(10000), p -> assertEquals(0, p.readInt()));
            binder.publish(sample::write);
            binder.publish(sample::write);
            assertEquals(1, count.get());
            transact(binder, 11, p -> p.writeInt(31), p -> assertArrayEquals(points, p.createIntArray()));
            transact(binder, 2, client, p -> {});
            transact(binder, 4, p -> p.writeInt(0), p -> assertEquals(0, p.readInt()));
            binder.publish(sample::write);
            assertEquals(1, count.get());
        } finally {
            binder.close();
        }
    }

    @Test public void directTreadGettersCallbacksAndMotorRequests() throws Exception {
        TreadParcel sample = TreadParcel.direct(Samples.treadmill(1, 0), 10000);
        List<byte[]> writes = new ArrayList<>();
        TreadBinder service = new TreadBinder(new TreadBinder.Controller() {
            @Override public TreadParcel tread() { return sample; }
            @Override public boolean supports(int bit) { return bit == Prism.SLEEP_LOCK; }
            @Override public void adjust(Prism.Control command, int target) {
                writes.add(command.encode(target));
            }
        });
        AtomicInteger events = new AtomicInteger();
        Binder callback = new Binder() {
            @Override protected boolean onTransact(int code, Parcel in, Parcel out, int flags) {
                in.enforceInterface("com.onepeloton.affernetservice.ITreadCallback");
                assertEquals(1, code);
                assertEquals(1, in.readInt());
                assertEquals(10000L, in.readLong());
                // Read the client's wire format independently of TreadParcel.
                for (int field = 2; field <= 79; field++) {
                    switch (field) {
                        case 11, 23, 24, 30 -> in.readLong();
                        case 2, 3, 4, 5, 8, 10, 25, 26, 27, 45, 46, 53, 54, 73 -> in.readString();
                        case 7, 29 -> in.createIntArray();
                        case 41 -> assertEquals(256, in.createByteArray().length);
                        case 17 -> assertEquals(61, in.readInt());
                        case 18 -> assertEquals(35, in.readInt());
                        case 31 -> assertEquals(1, in.readInt());
                        case 69 -> assertEquals(256, in.readInt());
                        case 65, 74 -> assertEquals(0, in.readInt());
                        default -> in.readInt();
                    }
                }
                assertEquals(0, in.dataAvail());
                events.incrementAndGet();
                return true;
            }
        };
        try {
            transact(service, 48, p -> {
                p.writeStrongBinder(callback);
                p.writeString(null);
                p.writeString("client");
            }, p -> {});
            service.publish(sample::write);
            assertEquals(1, events.get());
            transact(service, 17, p -> {}, p -> assertEquals(61, p.readInt()));
            transact(service, 18, p -> {}, p -> assertEquals(35, p.readInt()));
            transact(service, 31, p -> {}, p -> assertEquals(1, p.readInt()));
            transact(service, 61, p -> {}, p -> assertEquals(143, p.readInt()));
            transact(service, 82, p -> {}, p -> assertEquals(3, p.readByte()));
            transact(service, 88, p -> p.writeInt(Prism.SLEEP_LOCK), p -> assertEquals(1, p.readInt()));
            transact(service, 45, p -> p.writeInt(65), p -> {});
            transact(service, 46, p -> p.writeInt(35), p -> {});
            transact(service, 45, p -> p.writeInt(0), p -> {});
            assertEquals(3, writes.size());
            assertArrayEquals(Prism.Control.SPEED.encode(65), writes.get(0));
            assertArrayEquals(Prism.Control.INCLINE.encode(35), writes.get(1));
            assertArrayEquals(Prism.Control.SPEED.encode(0), writes.get(2));
            transact(service, 49, p -> {
                p.writeStrongBinder(callback);
                p.writeString("client");
            }, p -> {});
            service.publish(sample::write);
            assertEquals(1, events.get());
        } finally {
            service.close();
        }
    }

    @Test public void checkedTitanReportsActualTargetAndPowerFollowIndependently() {
        ServiceApi api = new ServiceApi(null, null);
        try {
            api.plus(Samples.titan(1), SystemClock.elapsedRealtime());
            android.os.Bundle b = api.getLatest();
            assertEquals(43, b.getInt(AfferFree.RESISTANCE));
            assertEquals(46, b.getInt(AfferFree.TARGET_RESISTANCE));
            assertEquals(2301, b.getInt(AfferFree.MOTOR_POSITION));
            assertEquals(1, b.getInt(AfferFree.POWER_MODE));
            assertEquals(325, b.getInt(AfferFree.TARGET_WATTS));
            assertEquals(44.25f, b.getFloat(AfferFree.POWER_TARGET_RESISTANCE), 0f);
            assertEquals(0, b.getInt(AfferFree.MOTOR_DRIVER_ID, -1));
            assertEquals(255, b.getInt(AfferFree.LOAD_CELL_ID));
            api.plus(Samples.titan(0), SystemClock.elapsedRealtime());
            assertFalse(api.getLatest().containsKey(AfferFree.TARGET_WATTS));
            assertFalse(api.getLatest().containsKey(AfferFree.POWER_TARGET_RESISTANCE));
            api.plus(Samples.plus(), SystemClock.elapsedRealtime());
            assertFalse(api.getLatest().containsKey(AfferFree.MOTOR_DRIVER_ID));
            assertFalse(api.getLatest().containsKey(AfferFree.LOAD_CELL_ID));
        } finally {
            api.close();
        }
    }

    @Test public void unifiedMetricsAreDefensiveFreshAndScoped() {
        ServiceApi api = new ServiceApi(null, null);
        AtomicInteger deliveries = new AtomicInteger();
        IMetricsListener listener = new IMetricsListener.Stub() {
            @Override public void onMetrics(android.os.Bundle sample) {
                deliveries.incrementAndGet();
                sample.clear();
            }
            @Override public void onDisconnected() { deliveries.incrementAndGet(); }
        };
        try {
            api.subscribe(listener);
            api.original(Samples.original(), SystemClock.elapsedRealtime());
            assertEquals(AfferFree.USB, api.getLatest().getString(AfferFree.SOURCE));
            assertNull(api.getConnectionError());
            assertEquals(83, api.getLatest().getInt(AfferFree.RPM));
            api.getLatest().clear();
            assertEquals(218.5, api.getLatest().getDouble(AfferFree.WATTS), 0);
            api.offline();
            api.offline();
            assertEquals(2, deliveries.get());
            api.unsubscribe(listener);
            api.plus(Samples.plus(), SystemClock.elapsedRealtime() - 501);
            assertNull(api.getLatest());
            assertEquals("USB readings timed out", api.getConnectionError());
            api.treadmill(Samples.treadmill(1, -1), SystemClock.elapsedRealtime());
            assertEquals(256, api.getLatest().getInt(AfferFree.TREAD_HEALTH));
            assertEquals(7, api.getLatest().getInt(AfferFree.TREAD_EVENT_COUNT));
            assertEquals(1, api.getLatest().getInt(AfferFree.TREAD_LOG_FLAGS));
            assertTrue(api.getLatest().getBoolean(AfferFree.TREAD_LOG_AVAILABLE));
            assertFalse(api.getLatest().getBoolean(AfferFree.TREAD_STOP_EVENT, true));
            assertEquals(AfferFree.USB, api.getLatest().getString(AfferFree.SOURCE));
            assertFalse(api.getLatest().containsKey(AfferFree.TREAD_LOCKED));
            assertFalse(api.getLatest().containsKey(AfferFree.RPM));
            assertEquals(2, deliveries.get());
        } finally {
            api.close();
        }
    }
}
