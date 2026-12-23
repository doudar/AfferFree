package org.afferfree;

import android.content.Context;
import android.content.Intent;

import androidx.test.platform.app.InstrumentationRegistry;

import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.junit.Test;

import static org.junit.Assert.*;

public class AuroraTest {
    @Test public void onlyAnExplicitAuroraPlatformSelectsTreadPlus() {
        for (String value : new String[]{"aurora", " AURORA ", "Aurora-refresh"}) {
            assertTrue(value, Machine.isAurora(value));
        }
        for (String value : new String[]{null, "", "v1", "titan", "prism", "prism-l", "auroral", "xaurora"}) {
            assertFalse(value, Machine.isAurora(value));
        }
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6015));
        assertEquals(Machine.BIKE, Machine.usb(0x0403, 0x6001));
        assertEquals(Machine.TREAD, Machine.usb(0x317e, 0xa004));
        assertEquals(Machine.NONE, Machine.usb(0x317e, 0xa008));
    }

    @Test public void bothBindingsStayOfflineAndRejectCommandsOnRepeatedDetection() throws Exception {
        BikeService service = new BikeService();
        try {
            assertTrue(service.selectAurora("aurora"));
            assertTrue(service.selectAurora(" AURORA-refresh "));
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
            assertNull(service.onBind(new Intent(AuroraDiagnostics.ACTION)));
        } finally {
            service.onDestroy();
        }
    }

    @Test public void reportUsesOnlyStockActionsAndLocalUsbGrants() {
        Context context = InstrumentationRegistry.getInstrumentation().getTargetContext();
        String report = AuroraDiagnostics.snapshot(context);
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
