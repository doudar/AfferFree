package org.afferfree;

import android.os.Bundle;
import android.os.SystemClock;

import org.afferfree.SensorDataLink.Support;
import org.afferfree.SensorDataTest.Mode;
import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.afferfree.client.IMetricsListener;
import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Exercise the service polling loop and its client callbacks without opening any hardware. */
public class SensorDataRecoveryTest {
    private static final class Ride extends IMetricsListener.Stub implements AutoCloseable {
        final BikeService service = new BikeService();
        final IAfferFree api = IAfferFree.Stub.asInterface(service.onBind(AfferFree.intent()));
        final PassiveBikeBindingTest.Fake stock;
        final SensorDataTest.Fake sensor;
        final ArrayBlockingQueue<Bundle> events = new ArrayBlockingQueue<>(4);

        Ride(Mode mode, boolean passive) throws Exception {
            this(mode, passive, Support.ORIGINAL);
        }

        Ride(Mode mode, boolean passive, Support support) throws Exception {
            sensor = new SensorDataTest.Fake(mode);
            stock = new PassiveBikeBindingTest.Fake(passive ? PassiveBikeBindingTest.Mode.CONNECTED
                    : PassiveBikeBindingTest.Mode.DENIED);
            SensorDataLink link = new SensorDataLink(sensor);
            link.connect();
            if (support == Support.ORIGINAL) {
                PassiveBikeBinding binding = new PassiveBikeBinding(stock);
                assertEquals(passive, binding.bind());
                set("stock", binding);
            }
            // Start at the first poll after discovery. The test tablet has no physical Bike.
            set("sensorData", link);
            set("sensorMode", support);
            api.subscribe(this);
            Method tick = BikeService.class.getDeclaredMethod("tick");
            tick.setAccessible(true);
            tick.invoke(service);
        }

        private void set(String name, Object value) throws Exception {
            Field field = BikeService.class.getDeclaredField(name);
            field.setAccessible(true);
            field.set(service, value);
        }

        boolean metricsNext() throws Exception {
            Field field = BikeService.class.getDeclaredField("tryMetrics");
            field.setAccessible(true);
            return field.getBoolean(service);
        }

        @Override public void onMetrics(Bundle sample) { events.offer(sample); }
        @Override public void onDisconnected() { events.offer(Bundle.EMPTY); }

        Bundle next() throws InterruptedException {
            Bundle event = events.poll(4, TimeUnit.SECONDS);
            assertNotNull("No callback from the service", event);
            return event;
        }

        @Override public void close() throws Exception {
            api.unsubscribe(this);
            service.onDestroy();
        }
    }

    @Test public void sharedTabletProbeRequiresACompleteRoundAndStaysReadOnly() throws Exception {
        try (Ride ride = new Ride(Mode.WRONG_CHECKSUM, false, Support.PROBE)) {
            assertEquals(Machine.NONE, ride.service.machine());
            assertNull(ride.api.getLatest());
            assertTrue(ride.events.isEmpty());
            assertEquals(1, ride.sensor.releases);
        }
        try (Ride ride = new Ride(Mode.GOOD, false, Support.PROBE)) {
            assertEquals(AfferFree.SENSOR_DATA, ride.next().getString(AfferFree.SOURCE));
            assertEquals(86, ride.next().getInt(AfferFree.RPM));
            assertEquals(Machine.BIKE, ride.service.machine());
            assertEquals(1, ride.sensor.bindings);
            assertNull(IAfferFree.Stub.asInterface(ride.service.onBind(AfferFree.usbIntent())).getLatest());
            assertThrows(IllegalStateException.class, () -> ride.api.setResistance(25));
        }
    }

    @Test public void failedProbeCanHandOffToReadOnlyMetricsAndReturnToSensorData() throws Exception {
        MetricsLinkTest.Fake app = new MetricsLinkTest.Fake();
        try (Ride ride = new Ride(Mode.WRONG_CHECKSUM, false, Support.PROBE)) {
            assertEquals(1, ride.sensor.releases);
            assertTrue(ride.metricsNext());
            assertEquals(Machine.NONE, ride.service.machine());
            assertTrue(ride.service.openBikeReader(new MetricsLink(app)));
            long start = SystemClock.elapsedRealtime();
            app.publish(MetricsLinkTest.event(187.25, 78, 39.0));
            long end = SystemClock.elapsedRealtime();
            Bundle frame = ride.next();
            long received = frame.getLong(AfferFree.RECEIVED_MS);
            assertTrue(received >= start && received <= end);
            assertEquals(AfferFree.METRICS_SERVICE, frame.getString(AfferFree.SOURCE));
            assertEquals(Machine.BIKE, ride.service.machine());
            assertEquals(187.25, ride.service.bike().watts(), 0);
            assertEquals(78, frame.getInt(AfferFree.RPM));
            assertEquals(39, frame.getInt(AfferFree.RESISTANCE));
            assertFalse(frame.containsKey(AfferFree.ADC));
            assertNull(IAfferFree.Stub.asInterface(ride.service.onBind(AfferFree.usbIntent())).getLatest());
            assertThrows(IllegalStateException.class, () -> ride.api.setResistance(25));
            app.connection.onServiceDisconnected(app.component);
            assertSame(Bundle.EMPTY, ride.next());
            assertTrue(app.removed.await(2, TimeUnit.SECONDS));
            assertNull(ride.api.getLatest());
            assertFalse(ride.metricsNext());
            assertEquals(Machine.NONE, ride.service.machine());
            assertTrue(ride.stock.events.isEmpty());
        }
        assertEquals(Arrays.asList(3, 4), app.requests);
    }

    @Test public void missingAdcDoesNotDisconnectOrMixSamples() throws Exception {
        try (Ride ride = new Ride(Mode.LOST_ADC, true)) {
            Bundle first = ride.next();
            assertEquals(86, first.getInt(AfferFree.RPM));
            Bundle next = ride.next();
            assertEquals(87, next.getInt(AfferFree.RPM));
            assertEquals(556, next.getInt(AfferFree.ADC));
            assertEquals(first.getLong(AfferFree.SEQUENCE) + 1, next.getLong(AfferFree.SEQUENCE));
            assertTrue(next.getLong(AfferFree.RECEIVED_MS) > first.getLong(AfferFree.RECEIVED_MS));
            assertEquals(1, ride.sensor.bindings);
            assertEquals(0, ride.sensor.releases);
            assertEquals(Arrays.asList("bind"), ride.stock.events);
        }
    }

    @Test public void rejectsMalformedAndOutOfRangeRepliesWithoutPublishingAnError() throws Exception {
        for (Mode mode : new Mode[]{Mode.BAD_HEX, Mode.OUT_OF_RANGE}) {
            try (Ride ride = new Ride(mode, true)) {
                assertEquals(1L, ride.next().getLong(AfferFree.SEQUENCE));
                Bundle recovered = ride.next();
                assertEquals(2L, recovered.getLong(AfferFree.SEQUENCE));
                assertEquals(31, recovered.getInt(AfferFree.RESISTANCE));
                assertEquals(0, ride.sensor.releases);
            }
        }
    }

    @Test public void genuineZeroResetsTheMissCountOnACombinedSensor() throws Exception {
        for (boolean passive : new boolean[]{true, false}) {
            try (Ride ride = new Ride(Mode.COMBINED_STOP, passive)) {
                assertEquals(220.0, ride.next().getDouble(AfferFree.WATTS), 0);
                Bundle stopped = ride.next();
                assertEquals(AfferFree.SENSOR_DATA, stopped.getString(AfferFree.SOURCE));
                assertEquals(0.0, stopped.getDouble(AfferFree.WATTS), 0);
                assertEquals(0, stopped.getInt(AfferFree.RPM));
                assertEquals(31, stopped.getInt(AfferFree.RESISTANCE));
                assertFalse(stopped.containsKey(AfferFree.ADC));
                // Another isolated timeout after the zero gets its own retry.
                assertEquals(220.0, ride.next().getDouble(AfferFree.WATTS), 0);
                assertFalse(ride.stock.events.contains("stop"));
            }
        }
    }

    @Test public void initialFailureClosesTheUnprovenLink() throws Exception {
        try (Ride ride = new Ride(Mode.TIME_OUT, true)) {
            assertEquals(1, ride.sensor.commands.size());
            assertEquals(1, ride.sensor.releases);
            assertFalse(ride.metricsNext()); // One SensorData reconnect before the handoff.
            assertNull(ride.api.getLatest());
            assertTrue(ride.events.isEmpty());
        }
    }

    @Test public void bindingDeathImmediatelyReportsLossWithoutASecondMiss() throws Exception {
        try (Ride ride = new Ride(Mode.LOST_BINDING, true)) {
            assertEquals(86, ride.next().getInt(AfferFree.RPM));
            assertSame(Bundle.EMPTY, ride.next());
            assertNull(ride.api.getLatest());
            assertEquals(Arrays.asList("bind"), ride.stock.events);
        }
    }

    @Test public void secondMissTriesMetricsAndACompleteSampleCancelsTheStop() throws Exception {
        for (boolean passive : new boolean[]{true, false}) {
            try (Ride ride = new Ride(Mode.DOUBLE_TIMEOUT, passive)) {
                assertEquals(86, ride.next().getInt(AfferFree.RPM));
                assertSame(Bundle.EMPTY, ride.next());
                assertNull(ride.api.getLatest());
                // Four good replies, four queued requests, then just cadence on the retry.
                assertEquals(9, ride.sensor.commands.size());
                assertTrue(ride.metricsNext());
                MetricsLinkTest.Fake app = new MetricsLinkTest.Fake();
                assertTrue(ride.service.openBikeReader(new MetricsLink(app)));
                assertEquals(passive ? Arrays.asList("bind") : Arrays.asList("bind", "unbind"), ride.stock.events);
                app.publish(MetricsLinkTest.event(187.25, 78, 39.0));
                assertEquals(AfferFree.METRICS_SERVICE, ride.next().getString(AfferFree.SOURCE));
                assertEquals(Arrays.asList("bind", "unbind"), ride.stock.events);
                app.connection.onServiceDisconnected(app.component);
                assertSame(Bundle.EMPTY, ride.next());
                assertTrue(app.removed.await(2, TimeUnit.SECONDS));
                assertFalse(ride.metricsNext());
                assertEquals(Arrays.asList("bind", "unbind"), ride.stock.events);
            }
        }
    }

    @Test public void unavailableOrFailedMetricsStillAllowsOneStopBeforeSensorDataRetry() throws Exception {
        for (boolean available : new boolean[]{true, false}) {
            try (Ride ride = new Ride(Mode.DOUBLE_TIMEOUT, true)) {
                assertEquals(86, ride.next().getInt(AfferFree.RPM));
                assertSame(Bundle.EMPTY, ride.next());
                assertTrue(ride.metricsNext());
                if (available) {
                    MetricsLinkTest.Fake app = new MetricsLinkTest.Fake();
                    assertTrue(ride.service.openBikeReader(new MetricsLink(app)));
                    app.publish(MetricsLinkTest.event(187.25, 78, null));
                    // An incomplete update cannot cancel the stop. Wait for the first-reading timeout.
                    assertTrue(app.removed.await(8, TimeUnit.SECONDS));
                    assertFalse(ride.metricsNext());
                }
                assertEquals(Arrays.asList("bind"), ride.stock.events);
                assertFalse(ride.service.openBikeReader(null));
                assertEquals(Arrays.asList("bind", "unbind", "stop"), ride.stock.events);
                assertNull(ride.api.getLatest());
            }
        }
    }
}
