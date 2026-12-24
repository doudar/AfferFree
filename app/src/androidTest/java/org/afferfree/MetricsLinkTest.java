package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.SystemClock;

import com.onepeloton.workoutservices.library.core.dto.metrics.MetricsUpdateSource;

import org.junit.Test;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

public class MetricsLinkTest {
    private static final String SERVICE = "com.onepeloton.workoutservices.metrics.IMetricsServiceInterface";
    private static final String CALLBACK = "com.onepeloton.workoutservices.metrics.IMetricsServiceCallback";
    private static final String PACKAGE = "com.onepeloton.workoutservices.app";

    /** Exercise the wire format without starting a workout or binding to installed services. */
    static final class Fake extends ContextWrapper {
        final List<Integer> requests = new CopyOnWriteArrayList<>();
        final CountDownLatch registering = new CountDownLatch(1), removed = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(0);
        ComponentName component = new ComponentName(PACKAGE, "com.onepeloton.workoutservices.metrics.MetricsService");
        String descriptor = SERVICE;
        ServiceConnection connection;
        volatile IBinder callback;
        volatile int releases;

        Fake() { super(null); }

        @Override public boolean bindService(Intent intent, ServiceConnection client, int flags) {
            assertEquals(SERVICE, intent.getAction());
            assertEquals(PACKAGE, intent.getPackage());
            assertEquals(Context.BIND_AUTO_CREATE, flags);
            connection = client;
            client.onServiceConnected(component, new Binder() {
                { attachInterface(null, descriptor); }
                @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    requests.add(code);
                    data.enforceInterface(SERVICE);
                    IBinder listener = data.readStrongBinder();
                    assertEquals(0, data.dataAvail());
                    if (code == 3) {
                        callback = listener;
                        registering.countDown();
                        try {
                            assertTrue(proceed.await(4, TimeUnit.SECONDS));
                        } catch (InterruptedException e) {
                            throw new AssertionError(e);
                        }
                    } else if (code == 4) {
                        assertSame(callback, listener);
                        removed.countDown();
                    } else fail("Unexpected transaction " + code);
                    reply.writeNoException();
                    return true;
                }
            });
            return true;
        }

        @Override public void unbindService(ServiceConnection client) {
            assertSame(connection, client);
            releases++;
        }

        void publish(Bundle update) throws Exception {
            Parcel event = Parcel.obtain(), reply = Parcel.obtain();
            try {
                event.writeInterfaceToken(CALLBACK);
                event.writeInt(1);
                update.writeToParcel(event, 0);
                assertTrue(callback.transact(1, event, reply, 0));
                reply.readException();
            } finally {
                reply.recycle();
                event.recycle();
            }
        }
    }

    static Bundle event(double watts, double rpm, Double resistance) {
        Bundle update = new Bundle();
        update.putString("metrics_callback_type_name", "METRICS");
        update.putParcelable("metrics_update_source", new MetricsUpdateSource.Hardware());
        HashMap<String, HashMap<String, Double>> values = new HashMap<>();
        values.put("power", reading(watts));
        values.put("cadence", reading(rpm));
        if (resistance != null) values.put("resistance", reading(resistance));
        update.putSerializable("metrics_bike_map", values);
        return update;
    }

    private static HashMap<String, Double> reading(double value) {
        HashMap<String, Double> field = new HashMap<>();
        field.put("current", value);
        return field;
    }

    private static Bundle treadmill(double speed, Double incline) {
        Bundle event = new Bundle();
        event.putString("metrics_callback_type_name", "METRICS");
        Bundle pair = new Bundle();
        Bundle speedMap = new Bundle();
        speedMap.putDouble("current", speed);
        pair.putBundle("speed", speedMap);
        if (incline != null) {
            Bundle gradeMap = new Bundle();
            gradeMap.putDouble("current", incline);
            pair.putBundle("incline", gradeMap);
        }
        // Unknown fields in the event are never authoritative safety information.
        pair.putBoolean("unlocked", true);
        pair.putBoolean("safety_key", true);
        event.putBundle("metrics_tread_map", pair);
        return event;
    }

    @Test public void treadPlusHasOneSubscriptionAndRejectsPartialAndLateData() throws Exception {
        Fake app = new Fake();
        MetricsLink link = MetricsLink.treadPlus(app);
        try (link) {
            link.connect();
            app.publish(event(195, 80, 12.0));
            app.publish(treadmill(1.3, 0.0));
            SystemClock.sleep(110);
            app.publish(treadmill(2.0, null));
            app.publish(treadmill(1.3, 0.0));
            MetricsLink.Sample first = link.next();
            assertNull(first.status);
            assertEquals(1.3, first.tread.speed(), 0);
            assertEquals(2, first.tread.updates());
            SystemClock.sleep(2);
            app.publish(treadmill(1.6, 1.5));
            app.publish(treadmill(8.7, null));
            app.publish(event(100, 60, 15.0));
            MetricsLink.Sample next = link.next();
            assertEquals(1.6, next.tread.speed(), 0);
            assertEquals(1.5, next.tread.incline(), 0);
            assertEquals(3, next.tread.updates());
            app.connection.onServiceDisconnected(app.component);
            app.publish(treadmill(9, 11.0));
            assertThrows(IOException.class, link::next);
        }
        app.publish(treadmill(9, 11.0));
        assertThrows(IOException.class, link::next);
        assertEquals(Arrays.asList(3, 4), app.requests);
        assertEquals(1, app.releases);
    }

    @Test public void singleReadOnlySubscriptionDeliversOnlyCompleteFreshSamples() throws Exception {
        Fake app = new Fake();
        MetricsLink link = new MetricsLink(app);
        try (link) {
            link.connect();
            long start = SystemClock.elapsedRealtime();
            app.publish(event(201.57, 81.9, 43.0));
            long end = SystemClock.elapsedRealtime();
            MetricsLink.Sample sample = link.next();
            assertTrue(sample.received >= start && sample.received <= end);
            assertEquals(20157, sample.status.powerRaw);
            assertEquals(82, sample.status.rpm);
            assertEquals(43, sample.status.resistance);
            assertEquals(-1, sample.status.adc);
            Bundle other = event(200, 75, 10.0);
            other.putString("metrics_callback_type_name", "OTHER");
            app.publish(other);
            app.publish(event(200, 75, null));
            app.publish(event(Double.NaN, 75, 11.0));
            app.publish(event(200, 75, 100.1));
            app.publish(event(200, 200, 11.0));
            assertNull(link.next());

            // A burst replaces the unconsumed sample. Identical updates are still independent.
            app.publish(event(250, 80, 45.0));
            for (int i = 0; i < 2; i++) {
                app.publish(event(0, 0, 35.0));
                assertEquals(0, link.next().status.powerRaw);
            }
            assertEquals(Arrays.asList(3), app.requests);
        }
        app.publish(event(500, 120, 80.0));
        assertThrows(IOException.class, link::next);
        assertEquals(Arrays.asList(3, 4), app.requests);
        assertEquals(1, app.releases);
    }

    @Test public void wrongPackageAndWrongDescriptorReceiveNoTransactions() {
        for (boolean wrongPackage : new boolean[]{true, false}) {
            Fake app = new Fake();
            if (wrongPackage) app.component = new ComponentName("other.app", "OtherService");
            else app.descriptor = "other.interface";
            try (MetricsLink link = new MetricsLink(app)) {
                assertThrows(IOException.class, link::connect);
            }
            assertTrue(app.requests.isEmpty());
            assertEquals(1, app.releases);
        }
    }

    @Test public void disconnectInvalidatesPendingReadingsAndRejectsLateCallbacks() throws Exception {
        Fake app = new Fake();
        try (MetricsLink link = new MetricsLink(app)) {
            link.connect();
            app.publish(event(180, 80, 44.0));
            app.connection.onBindingDied(app.component);
            app.publish(event(250, 90, 46.0));
            assertThrows(IOException.class, link::next);
        }
        assertEquals(Arrays.asList(3, 4), app.requests);
    }

    @Test public void cancellationReleasesWaiterAndCleansUpALateRegistration() throws Exception {
        Fake app = new Fake();
        app.proceed = new CountDownLatch(1);
        MetricsLink link = new MetricsLink(app);
        FutureTask<Void> opening = new FutureTask<>(() -> {
            try (link) { link.connect(); }
            return null;
        });
        new Thread(opening).start();
        try {
            assertTrue(app.registering.await(2, TimeUnit.SECONDS));
            link.cancel();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> opening.get(1, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IOException);
        } finally {
            app.proceed.countDown();
        }
        assertTrue(app.removed.await(2, TimeUnit.SECONDS));
        assertEquals(Arrays.asList(3, 4), app.requests);
        assertEquals(1, app.releases);
    }

    @Test(timeout = 10000) public void silentAndStalledStreamsExpireWithoutPolling() throws Exception {
        Fake silent = new Fake(), stalled = new Fake();
        try (MetricsLink first = new MetricsLink(silent); MetricsLink live = new MetricsLink(stalled)) {
            first.connect();
            live.connect();
            stalled.publish(event(150, 72, 39.0));
            assertNotNull(live.next());
            assertNull(first.next());
            assertThrows(SocketTimeoutException.class, () -> { while (true) first.next(); });
            assertThrows(SocketTimeoutException.class, () -> { while (true) live.next(); });
        }
        assertEquals(Arrays.asList(3, 4), silent.requests);
        assertEquals(Arrays.asList(3, 4), stalled.requests);
    }
}
