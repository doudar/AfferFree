package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Parcel;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.Assert.*;

public class PassiveBikeBindingTest {
    enum Mode { CONNECTED, REJECTED, DENIED, NULL, SILENT, STOP_DENIED }

    static final class Fake extends ContextWrapper {
        private static final ComponentName STOCK = new ComponentName("com.onepeloton.affernetservice",
                "com.onepeloton.affernetservice.AffernetService");
        final Mode mode;
        final List<String> events = new ArrayList<>();
        final CountDownLatch requested = new CountDownLatch(1);
        ServiceConnection connection;

        Fake(Mode mode) { super(null); this.mode = mode; }

        private void checkTarget(Intent intent) {
            assertEquals(STOCK, intent.getComponent());
            assertEquals("com.onepeloton.affernetservice.IV1Interface", intent.getAction());
        }

        @Override public boolean bindService(Intent intent, ServiceConnection client, int flags) {
            checkTarget(intent);
            assertEquals(Context.BIND_AUTO_CREATE, flags);
            events.add("bind");
            connection = client;
            requested.countDown();
            if (mode == Mode.DENIED) throw new SecurityException();
            if (mode == Mode.REJECTED) return false;
            if (mode == Mode.NULL) client.onNullBinding(STOCK);
            else if (mode != Mode.SILENT) client.onServiceConnected(STOCK, new Binder() {
                @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                    throw new AssertionError("Passive binding sent transaction " + code);
                }
            });
            return true;
        }

        @Override public void unbindService(ServiceConnection client) {
            assertSame(connection, client);
            events.add("unbind");
        }

        @Override public boolean stopService(Intent intent) {
            checkTarget(intent);
            events.add("stop");
            if (mode == Mode.STOP_DENIED) throw new SecurityException();
            return true;
        }
    }

    @Test public void isolatedMissesKeepOnePassiveBindingUntilTeardown() {
        Fake context = new Fake(Mode.CONNECTED);
        try (PassiveBikeBinding stock = new PassiveBikeBinding(context)) {
            assertTrue(stock.bind());
            for (int i = 0; i < 5; i++) {
                stock.missedReading();
                assertTrue(stock.awaitingRetry());
                assertFalse(stock.stopPending());
                assertFalse(stock.stopAfterMetricsFailure());
                stock.receivedReading();
            }
            assertEquals(Arrays.asList("bind"), context.events);
        }
        assertEquals(Arrays.asList("bind", "unbind"), context.events);
    }

    @Test public void successiveMissesDeferOneStopUntilMetricsFailureEvenIfDenied() {
        for (Mode mode : new Mode[]{Mode.CONNECTED, Mode.STOP_DENIED}) {
            Fake context = new Fake(mode);
            try (PassiveBikeBinding stock = new PassiveBikeBinding(context)) {
                assertTrue(stock.bind());
                stock.missedReading();
                stock.missedReading();
                assertFalse(stock.awaitingRetry());
                assertTrue(stock.stopPending());
                assertEquals(Arrays.asList("bind"), context.events);
                assertTrue(stock.stopAfterMetricsFailure());
                assertFalse(stock.stopPending());
                for (int i = 0; i < 5; i++) assertFalse(stock.stopAfterMetricsFailure());
            }
            assertEquals(Arrays.asList("bind", "unbind", "stop"), context.events);
        }
    }

    @Test public void unavailableOrDeadStockServiceNeverTriggersStop() {
        for (Mode mode : new Mode[]{Mode.REJECTED, Mode.DENIED, Mode.NULL, Mode.SILENT, Mode.CONNECTED}) {
            Fake context = new Fake(mode);
            try (PassiveBikeBinding stock = new PassiveBikeBinding(context)) {
                assertEquals(mode == Mode.CONNECTED, stock.bind());
                stock.missedReading();
                stock.missedReading();
                if (mode == Mode.CONNECTED) context.connection.onBindingDied(Fake.STOCK);
                assertFalse(stock.stopAfterMetricsFailure());
                assertEquals(Arrays.asList("bind", "unbind"), context.events);
            }
        }
    }

    @Test public void startupWaitsForConnectionAndShutdownCanCancelTheWait() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            Fake context = new Fake(Mode.SILENT);
            try (PassiveBikeBinding stock = new PassiveBikeBinding(context)) {
                FutureTask<Boolean> opening = new FutureTask<>(stock::bind);
                new Thread(opening).start();
                assertTrue(context.requested.await(1, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> opening.get(50, TimeUnit.MILLISECONDS));
                if (cancel) stock.cancel();
                else context.connection.onServiceConnected(Fake.STOCK, new Binder());
                assertEquals(!cancel, opening.get(1, TimeUnit.SECONDS));
            }
            assertEquals(Arrays.asList("bind", "unbind"), context.events);
        }
    }
}
