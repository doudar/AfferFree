package org.afferfree;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.afferfree.client.IMetricsListener;
import org.afferfree.protocol.AuroraStream;
import org.junit.Test;

import static org.junit.Assert.*;

public class AuroraTest {
    @Test public void usbPublishesObservedFlagsAndTargetsButCannotBecomeStockOrControlPrism() throws Exception {
        BikeService service = new BikeService();
        try {
            service.selectDiagnostics(Machine.AURORA);
            IAfferFree equipment = IAfferFree.Stub.asInterface(service.onBind(AfferFree.intent()));
            IAfferFree legacy = IAfferFree.Stub.asInterface(service.onBind(AfferFree.usbIntent()));
            for (int n = 1; n <= 12; n++) {
                AuroraStream.Status raw = new AuroraStream.Status(107, 86, 5, n, 80, 255, 0, 255, 1, 0, 0);
                AuroraReader.Sample sample = AuroraReader.Sample.fromUsb(new AuroraStream.Reading(raw, 61 + n / 5,
                        SystemClock.elapsedRealtime(), 125, 150, 20 + n, 15, 40, 25));
                service.publishAurora(sample);
                Bundle b = equipment.getLatest();
                assertEquals(AfferFree.AURORA_USB, service.bikeSource());
                assertEquals(AfferFree.AURORA_USB, b.getString(AfferFree.SOURCE));
                assertEquals(n, b.getInt(AfferFree.AURORA_COUNT));
                assertEquals(255, b.getInt(AfferFree.AURORA_KEY_RAW));
                assertEquals(20 + n, b.getInt(AfferFree.SPEED_RAW));
                assertEquals(40, b.getInt(AfferFree.TARGET_SPEED_RAW));
                assertEquals(sample, AuroraReader.Sample.fromBundle(b));
                for (String key : new String[]{AfferFree.TREAD_LOCKED, AfferFree.SAFETY_KEY,
                        AfferFree.STOCK_VERSION, AfferFree.SPEED_UNIT_RAW}) assertFalse(b.containsKey(key));
                assertNull(legacy.getLatest());
                assertNull(service.tread());
                b.putLong(AfferFree.RECEIVED_MS, SystemClock.elapsedRealtime() - 800);
                assertNull(AuroraReader.Sample.fromBundle(b));
                b = equipment.getLatest();
                b.putInt(AfferFree.STOCK_VERSION, 3006002);
                assertNull(AuroraReader.Sample.fromBundle(b));
                b.putString(AfferFree.SOURCE, AfferFree.AURORA_STOCK);
                assertNull(AuroraReader.Sample.fromBundle(b));
                b = equipment.getLatest();
                b.putInt(AfferFree.AURORA_COUNT, 65536);
                assertNull(AuroraReader.Sample.fromBundle(b));
            }
            assertThrows(IllegalStateException.class, () -> equipment.setSpeed(10));
            assertThrows(IllegalStateException.class, () -> equipment.setIncline(20));
            assertThrows(IllegalStateException.class, equipment::stopBelt);
            assertThrows(IllegalStateException.class, legacy::stopBelt);
            service.selectDiagnostics(Machine.CAESAR);
            assertNull(equipment.getLatest());
            assertNull(service.aurora());
        } finally {
            service.onDestroy();
        }
    }

    @Test public void onlyAnExplicitAuroraPlatformSelectsTreadPlus() {
        for (String value : new String[]{"aurora", " AURORA ", "Aurora-refresh"}) {
            assertEquals(value, Machine.AURORA, Machine.platform(value));
        }
        for (String value : new String[]{null, "", "v1", "titan", "prism", "prism-l", "auroral", "xaurora"}) {
            assertNotEquals(value, Machine.AURORA, Machine.platform(value));
        }
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6001));
        assertEquals(Machine.TREAD, Machine.usb(0x317e, 0xa004));
        assertEquals(Machine.AURORA, Machine.usb(0x317e, 0xa008));
    }

    @Test public void bothBindingsStayOfflineAndRejectCommandsOnRepeatedDetection() throws Exception {
        BikeService service = new BikeService();
        try {
            assertTrue(service.selectDiagnostics(Machine.platform("aurora")));
            assertTrue(service.selectDiagnostics(Machine.platform(" AURORA-refresh ")));
            assertEquals(Machine.AURORA, service.machine());
            for (Intent intent : new Intent[]{AfferFree.intent(), AfferFree.usbIntent()}) {
                IAfferFree api = IAfferFree.Stub.asInterface(service.onBind(intent));
                assertNull(api.getLatest());
                assertEquals("Tread+ detected · Waiting for verified readings", api.getConnectionError());
                assertThrows(IllegalStateException.class, () -> api.setSpeed(10));
                assertThrows(IllegalStateException.class, () -> api.setIncline(10));
                assertThrows(IllegalStateException.class, api::stopBelt);
                assertThrows(IllegalStateException.class, () -> api.setResistance(10));
            }
            assertNull(service.onBind(new Intent(ControllerProbe.action(Machine.AURORA))));
        } finally {
            service.onDestroy();
        }
    }

    @Test public void metricsFallbackPublishesWithoutTargetsKeysOrCommandAuthority() throws Exception {
        BikeService service = new BikeService();
        try {
            service.selectDiagnostics(Machine.AURORA);
            IAfferFree equipment = IAfferFree.Stub.asInterface(service.onBind(AfferFree.intent()));
            IAfferFree usb = IAfferFree.Stub.asInterface(service.onBind(AfferFree.usbIntent()));
            for (int n = 2; n <= 9; n++) {
                TreadMetrics sample = new TreadMetrics(n / 2.0, 1.5, "mph", "%", SystemClock.elapsedRealtime(), n);
                service.publishTreadMetrics(sample);
                assertEquals(sample, service.treadMetrics());
                assertEquals(sample, TreadMetrics.fromBundle(equipment.getLatest()));
                assertNull(usb.getLatest());
                assertNull(service.tread());
                assertNull(service.aurora());
                assertNull(service.bike());
                assertEquals(AfferFree.METRICS_SERVICE, service.bikeSource());
                assertFalse(equipment.getLatest().containsKey(AfferFree.TREAD_LOCKED));
                assertFalse(equipment.getLatest().containsKey(AfferFree.SAFETY_KEY));
            }
            assertThrows(IllegalStateException.class, () -> equipment.setIncline(20));
            assertThrows(IllegalStateException.class, () -> equipment.setSpeed(10));
            assertThrows(IllegalStateException.class, equipment::stopBelt);
            assertThrows(IllegalStateException.class, () -> usb.setSpeed(10));
            service.selectDiagnostics(Machine.PHOENIX);
            assertNull(service.treadMetrics());
            assertNull(equipment.getLatest());
            service.publishTreadMetrics(new TreadMetrics(1, 0, "", "", SystemClock.elapsedRealtime(), 10));
            assertNull(equipment.getLatest());
        } finally {
            service.onDestroy();
        }
    }

    @Test public void liveTreadPlusOnlyPublishesToEquipmentAndClearsOnControllerChange() throws Exception {
        BikeService service = new BikeService();
        try {
            assertTrue(service.selectDiagnostics(Machine.AURORA));
            IAfferFree equipment = IAfferFree.Stub.asInterface(service.onBind(AfferFree.intent()));
            IAfferFree usb = IAfferFree.Stub.asInterface(service.onBind(AfferFree.usbIntent()));
            int[] counts = new int[2];
            IMetricsListener listener = new IMetricsListener.Stub() {
                @Override public void onMetrics(Bundle sample) {
                    assertEquals(++counts[0], sample.getLong(AfferFree.SEQUENCE));
                    assertNotNull(AuroraReader.Sample.fromBundle(sample));
                }
                @Override public void onDisconnected() { counts[1]++; }
            };
            equipment.subscribe(listener);
            for (int n = 1; n <= 10; n++) {
                var frame = new ControllerCallback.Aurora(3004001, 79, n, 0, 125, 150, 60 + n, 35, 70, 50);
                var sample = new AuroraReader.Sample(frame, SystemClock.elapsedRealtime());
                service.publishAurora(sample);
                assertEquals(sample, service.aurora());
                assertEquals(sample, AuroraReader.Sample.fromBundle(equipment.getLatest()));
                assertNull(service.tread());
                assertNull(usb.getLatest());
                assertNotNull(usb.getConnectionError());
            }
            assertThrows(IllegalStateException.class, () -> equipment.setSpeed(10));
            assertThrows(IllegalStateException.class, () -> equipment.setIncline(10));
            assertThrows(IllegalStateException.class, equipment::stopBelt);
            assertThrows(IllegalStateException.class, () -> equipment.setResistance(20));
            assertThrows(IllegalStateException.class, () -> equipment.setTargetPower(200));
            assertThrows(IllegalStateException.class, () -> equipment.setMotorPosition(10));
            assertTrue(service.selectDiagnostics(Machine.CAESAR));
            assertNull(equipment.getLatest());
            assertNull(service.aurora());
            assertArrayEquals(new int[]{10, 1}, counts);
            equipment.unsubscribe(listener);
        } finally {
            service.onDestroy();
        }
    }

    @Test public void rowPhoenixAndV3StayOfflineOnEitherBinding() throws Exception {
        BikeService service = new BikeService();
        try {
            for (Machine selected : new Machine[]{Machine.CAESAR, Machine.PHOENIX, Machine.V3, Machine.UNSUPPORTED}) {
                assertTrue(service.selectDiagnostics(selected));
                for (Intent intent : new Intent[]{AfferFree.intent(), AfferFree.usbIntent()}) {
                    IAfferFree api = IAfferFree.Stub.asInterface(service.onBind(intent));
                    assertNull(api.getLatest());
                    assertTrue(api.getConnectionError().contains(selected.label));
                    assertThrows(IllegalStateException.class, () -> api.setResistance(10));
                    assertThrows(IllegalStateException.class, api::stopBelt);
                }
                String action = ControllerProbe.action(selected);
                if (action != null) assertNull(service.onBind(new Intent(action)));
            }
        } finally {
            service.onDestroy();
        }
    }

    @Test public void reportUsesOnlyStockActionsAndLocalUsbGrants() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String report = ControllerDiagnostics.snapshot(context, Machine.AURORA);
        assertTrue(report.contains("IAuroraInterface"));
        assertTrue(report.contains("ITreadInterface"));
        assertTrue(report.contains("MetricsService"));
        assertTrue(report.contains("USB access for AfferFree"));
        // The test app's own Prism compatibility action is no evidence of a stock service.
        Intent stock = new Intent(TreadBinder.API).setPackage(PassiveBikeBinding.PACKAGE);
        if (context.getPackageManager().resolveService(stock, 0) == null) {
            assertTrue(report.contains("ITreadInterface · not visible"));
        }
    }
}
