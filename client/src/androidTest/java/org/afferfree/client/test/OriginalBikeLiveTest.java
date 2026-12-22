package org.afferfree.client.test;

import android.content.ComponentName;
import android.content.Context;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.afferfree.client.IMetricsListener;
import org.junit.Assume;
import org.junit.Test;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

/** Explicit, bounded hardware check from another UID. Does not issue control commands. */
public class OriginalBikeLiveTest {
    private static final class Connection implements ServiceConnection {
        final BlockingQueue<IAfferFree> ready = new ArrayBlockingQueue<>(1);

        @Override public void onServiceConnected(ComponentName name, IBinder binder) {
            if ("org.afferfree".equals(name.getPackageName())
                    && binder.queryLocalInterface(IAfferFree.DESCRIPTOR) == null) {
                ready.offer(IAfferFree.Stub.asInterface(binder));
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) { ready.clear(); }

        IAfferFree await() throws InterruptedException {
            IAfferFree api = ready.poll(5, TimeUnit.SECONDS);
            assertNotNull("Could not bind to AfferFree", api);
            return api;
        }
    }

    private static final class Readings extends IMetricsListener.Stub {
        final BlockingQueue<Bundle> values = new ArrayBlockingQueue<>(64);
        final AtomicInteger disconnects = new AtomicInteger();

        @Override public void onMetrics(Bundle sample) { values.offer(sample); }
        @Override public void onDisconnected() { disconnects.incrementAndGet(); }
    }

    @Test public void observeOriginalBike() throws Exception {
        Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("liveOriginalBike")));
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Connection all = new Connection(), direct = new Connection();
        assertTrue(context.bindService(AfferFree.intent(), all, Context.BIND_AUTO_CREATE));
        try {
            IAfferFree service = all.await();
            assertTrue(context.bindService(AfferFree.usbIntent(), direct, Context.BIND_AUTO_CREATE));
            try {
                checkReadings(service, direct.await());
            } finally {
                context.unbindService(direct);
            }
        } finally {
            context.unbindService(all);
        }
    }

    private static void checkReadings(IAfferFree service, IAfferFree usb) throws Exception {
        String source = InstrumentationRegistry.getArguments().getString("expectedSource", AfferFree.SENSOR_DATA);
        boolean metrics = AfferFree.METRICS_SERVICE.equals(source);
        assertTrue(metrics || AfferFree.SENSOR_DATA.equals(source));
        Readings all = new Readings(), strict = new Readings();
        service.subscribe(all);
        usb.subscribe(strict);
        try {
            long first = 0, last = 0, sequence = -1, maxGap = 0;
            int count = 0, snapshots = 0;
            while (count < 12 || last - first < 7000) {
                Bundle sample = all.values.poll(count == 0 ? (metrics ? 15000 : 6000) : 100, TimeUnit.MILLISECONDS);
                if (sample == null) {
                    if (count == 0) fail("No " + source + " sample. " + service.getConnectionError());
                    assertTrue("Gap between callbacks. " + service.getConnectionError(),
                            AfferFree.isFresh(service.getLatest()));
                    assertTrue("No new callback", SystemClock.elapsedRealtime() - last < (metrics ? 3000 : 2000));
                    snapshots++;
                    continue;
                }
                assertEquals(AfferFree.BIKE, sample.getString(AfferFree.MACHINE));
                assertEquals(source, sample.getString(AfferFree.SOURCE));
                assertTrue(AfferFree.isFresh(sample));
                assertTrue(sample.getLong(AfferFree.SEQUENCE) > sequence);
                sequence = sample.getLong(AfferFree.SEQUENCE);
                long previous = last;
                last = sample.getLong(AfferFree.RECEIVED_MS);
                if (count == 0) first = last;
                else maxGap = Math.max(maxGap, last - previous);
                assertTrue(sample.getInt(AfferFree.RPM, -1) >= 0);
                assertTrue(sample.getDouble(AfferFree.WATTS, -1) >= 0);
                int level = sample.getInt(AfferFree.RESISTANCE, -1);
                assertTrue(level >= 0 && level <= 100);
                if (metrics) assertFalse(sample.containsKey(AfferFree.ADC));
                else assertTrue(sample.getInt(AfferFree.ADC, -1) >= 0);
                count++;
                assertTrue("Capture exceeded bound", SystemClock.elapsedRealtime() - first < (metrics ? 30000 : 13000));
            }
            assertTrue("Readings expired between callbacks", maxGap <= AfferFree.maxAgeMs(source));
            Bundle latest = service.getLatest();
            assertTrue(AfferFree.isFresh(latest));
            assertEquals(source, latest.getString(AfferFree.SOURCE));
            assertNull(service.getConnectionError());
            assertTrue(strict.values.isEmpty());
            assertNull(usb.getLatest());
            assertTrue(usb.getConnectionError().contains("USB"));
            assertEquals(0, all.disconnects.get());
            Bundle report = new Bundle();
            report.putString("telemetry", (metrics ? "MetricsService" : "SensorData") + " samples=" + count + " spanMs=" + (last - first)
                    + " maxGapMs=" + maxGap + " freshSnapshots=" + snapshots
                    + " rpm=" + latest.getInt(AfferFree.RPM) + " watts=" + latest.getDouble(AfferFree.WATTS)
                    + " resistance=" + latest.getInt(AfferFree.RESISTANCE)
                    + (metrics ? "" : " ADC=" + latest.getInt(AfferFree.ADC))
                    + " USB-only samples=0");
            InstrumentationRegistry.getInstrumentation().sendStatus(0, report);
        } finally {
            service.unsubscribe(all);
            usb.unsubscribe(strict);
        }
    }
}
