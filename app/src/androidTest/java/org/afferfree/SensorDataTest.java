package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import android.os.SystemClock;

import org.afferfree.SensorDataLink.Support;
import org.afferfree.client.AfferFree;
import org.afferfree.protocol.V1Status;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import static org.junit.Assert.*;

public class SensorDataTest {
    private static final String CADENCE = "F5,41,36,F6";
    private static final String POWER = "F5,44,39,F6";
    private static final String ADC = "F5,4A,3F,F6";
    private static final String LEVEL = "F5,49,3E,F6";

    enum Mode {
        GOOD, COMBINED, REORDERED, LOST_FIELD, LOST_ADC, BAD_HEX, OUT_OF_RANGE, DOUBLE_TIMEOUT, COMBINED_STOP,
        TIME_OUT, SILENT, WRONG_CHECKSUM, MISMATCH, REJECT, DENIED, WRONG_BINDER, DIED, LOST_BINDING
    }

    /** Simulate Android's binding lifecycle and the real asynchronous Messenger reply contract. */
    static final class Fake extends ContextWrapper {
        final Mode mode;
        final List<String> commands = new ArrayList<>(), ids = new ArrayList<>();
        ServiceConnection connection;
        ComponentName name;
        int bindings, releases;

        Fake(Mode mode) { super(null); this.mode = mode; }

        @Override public boolean bindService(Intent intent, ServiceConnection client, int flags) {
            assertEquals(Context.BIND_AUTO_CREATE, flags);
            assertEquals("android.intent.action.peloton.SensorData", intent.getAction());
            assertTrue(intent.hasCategory("com.peloton.sensor.category.BIKE"));
            assertEquals(1, intent.getCategories().size());
            name = intent.getComponent();
            assertEquals("com.peloton.service.SensorData", name.getPackageName());
            assertEquals("com.peloton.sensor.SensorService", name.getClassName());
            bindings++;
            connection = client;
            if (mode == Mode.DENIED) throw new SecurityException();
            if (mode == Mode.REJECT) return false;
            if (mode == Mode.WRONG_BINDER) {
                client.onServiceConnected(name, new Binder());
                return true;
            }
            Messenger messenger = new Messenger(new Handler(Looper.getMainLooper(), this::handle));
            client.onServiceConnected(name, messenger.getBinder());
            return true;
        }

        @Override public void unbindService(ServiceConnection client) {
            assertSame(connection, client);
            releases++;
        }

        private boolean handle(Message message) {
            String command = message.getData().getString("command");
            String id = message.getData().getString("requestId");
            if (message.what != 12 || message.replyTo == null || id == null || command == null) return true;
            commands.add(command);
            ids.add(id);
            if (mode == Mode.DIED || (mode == Mode.LOST_BINDING && commands.size() == 8)) {
                connection.onBindingDied(name);
                return true;
            }
            String hex = switch (command) {
                case CADENCE -> "F1 41 03 36 38 30 D3 F6";
                case POWER -> "f1,44,05,35,39,31,32,30,3b,f6";
                case ADC -> "F1 4A 04 36 35 35 30 0F F6";
                case LEVEL -> "F1 49 03 31 33 30 D1 F6";
                default -> "TIME_OUT";
            };
            reply(message.replyTo, 14, "previous-" + id, "TIME_OUT");
            reply(message.replyTo, 12, id, "TIME_OUT");
            if (mode == Mode.SILENT) return true;
            if (mode == Mode.COMBINED) hex = "E1 41 06 56 1F 00 DC 00 00 33 F6";
            if (mode == Mode.COMBINED_STOP) {
                hex = switch (commands.size()) {
                    case 2, 4 -> "TIME_OUT";
                    case 3 -> "E1 41 06 00 1F 00 00 00 00 B9 F6";
                    default -> "E1 41 06 56 1F 00 DC 00 00 33 F6";
                };
            }
            if (mode == Mode.LOST_ADC) {
                if (commands.size() == 7) return true;
                if (commands.size() == 9) hex = "F1 41 03 37 38 30 D4 F6";
                if (commands.size() == 11) {
                    // The old ADC arrives while the new request for that same field is pending.
                    reply(message.replyTo, 14, ids.get(6), "F1 4A 04 37 35 35 30 10 F6");
                }
            }
            if (mode == Mode.BAD_HEX && commands.size() == 8) hex = "F1 49 03 31 33 30 D1 ZZ";
            // A valid checksum still cannot make resistance 101 a valid reading.
            if (mode == Mode.OUT_OF_RANGE && commands.size() == 8) hex = "F1 49 03 31 30 31 CF F6";
            if (mode == Mode.DOUBLE_TIMEOUT && commands.size() >= 8) hex = "TIME_OUT";
            if (mode == Mode.REORDERED && commands.size() == 5) return true;
            if (mode == Mode.LOST_FIELD && commands.size() == 8) {
                // A delayed duplicate with a valid checksum and the previous round's request ID.
                reply(message.replyTo, 14, ids.get(3), hex);
                return true;
            }
            if (mode == Mode.TIME_OUT) hex = "TIME_OUT";
            if (mode == Mode.WRONG_CHECKSUM && command.equals(ADC)) hex = "F1 4A 04 36 35 35 30 00 F6";
            if (mode == Mode.MISMATCH && command.equals(POWER)) hex = "F1 49 03 31 33 30 D1 F6";
            reply(message.replyTo, 14, id, hex);
            if (mode == Mode.REORDERED && commands.size() == 8) {
                reply(message.replyTo, 14, ids.get(4), "F1 41 03 37 38 30 D4 F6");
            }
            return true;
        }

        private static void reply(Messenger to, int code, String id, String hex) {
            Message response = Message.obtain(null, code);
            response.getData().putString("requestId", id);
            response.getData().putString("responseHexString", hex);
            try { to.send(response); } catch (RemoteException ignored) { }
        }
    }

    @Test public void restrictedSettingsKeepOriginalBikeAndDedicatedUsbDiscoveryAvailable() {
        String platform = Machine.readPlatform(key -> { throw new SecurityException(key); });
        assertEquals(Support.ORIGINAL, SensorDataLink.select("PLTN-RB1VO-2", Machine.NONE, () -> platform));
        assertEquals(Support.ORIGINAL, SensorDataLink.select("PLTN-RB1VQ", Machine.NONE, () -> platform));
        for (int pid : new int[]{0xa004, 0xa005, 0xa00b}) {
            Machine usb = Machine.usb(0x317e, pid);
            assertEquals(usb, Machine.controller(platform, usb));
            assertEquals(Support.NONE, SensorDataLink.select("G700", usb, () -> platform));
        }
    }

    @Test public void onlySharedTabletsNeedThePlatformSetting() {
        for (String model : new String[]{"PLTN-RB1VO-2", "PLTN-RB1VO", "PLTN-RB1VQ", "RB1VQ"}) {
            assertEquals(model, Support.ORIGINAL, SensorDataLink.select(model, null, () -> {
                throw new AssertionError("Dedicated Bike does not require platform lookup");
            }));
        }
        for (String model : new String[]{"PLTN-TTR01", "Pixel 9", "RB1VO-test", "", null}) {
            assertEquals(model, Support.NONE, SensorDataLink.select(model, Machine.NONE, () -> "v1"));
            assertEquals(model, Support.NONE, SensorDataLink.select(model, Machine.NONE, () -> null));
        }
    }

    @Test public void g700WithTitanSkipsBothInternalReadersBeforePlatformLookup() {
        Machine titan = Machine.usb(0x317e, 0xa005);
        assertEquals(Machine.PLUS, titan);
        for (String model : new String[]{"G700", "PLTN-ATR01"}) {
            assertEquals(Support.NONE, SensorDataLink.select(model, titan, () -> {
                throw new AssertionError("Titan USB already identifies the Bike+");
            }));
        }
    }

    @Test public void sharedTabletProbesOnlyWhenNoPlatformOrControllerIdentifiesTheMachine() {
        for (String model : new String[]{"g700", "G700-cross", "PLTN-ATR01", "pltn-atr99"}) {
            assertEquals(model, Support.ORIGINAL, SensorDataLink.select(model, Machine.NONE, () -> " V1 "));
            for (String platform : new String[]{"titan", " TITAN ", "prism", "prism-l", "caesar", "aurora", "other"}) {
                assertEquals(platform, Support.NONE, SensorDataLink.select(model, Machine.NONE, () -> platform));
            }
            for (String platform : new String[]{null, "", "  "}) {
                assertEquals(model, Support.PROBE, SensorDataLink.select(model, Machine.NONE, () -> platform));
                assertEquals(model, Support.NONE, SensorDataLink.select(model, null, () -> platform));
            }
        }
    }

    @Test public void readsFourFixedFieldsOncePerRoundAndRejectsUnrelatedReplies() throws Exception {
        Fake context = new Fake(Mode.GOOD);
        try (SensorDataLink link = new SensorDataLink(context)) {
            link.connect();
            V1Status s = link.poll();
            assertEquals(86, s.rpm);
            assertEquals(219.5, s.watts(), 0);
            assertEquals(31, s.resistance);
            assertEquals(556, s.adc);
            assertEquals(35, s.bytes().length);
            assertEquals(s.watts(), link.poll().watts(), 0);
            assertEquals(Arrays.asList(CADENCE, POWER, ADC, LEVEL, CADENCE, POWER, ADC, LEVEL), context.commands);
            assertEquals(8, new HashSet<>(context.ids).size());
        }
        assertEquals(1, context.releases);
    }

    @Test public void combinedSensorsNeverReceiveTheThreeExtraQueries() throws Exception {
        Fake context = new Fake(Mode.COMBINED);
        try (SensorDataLink link = new SensorDataLink(context)) {
            link.connect();
            for (int i = 0; i < 2; i++) {
                V1Status sample = link.poll();
                assertEquals(86, sample.rpm);
                assertEquals(220.0, sample.watts(), 0);
                assertEquals(31, sample.resistance);
                assertEquals(-1, sample.adc);
            }
            assertEquals(Arrays.asList(CADENCE, CADENCE), context.commands);
        }
    }

    @Test public void queuedRepliesCanArriveInAnyOrderButCannotCrossRounds() throws Exception {
        for (Mode mode : new Mode[]{Mode.REORDERED, Mode.LOST_FIELD}) {
            Fake context = new Fake(mode);
            try (SensorDataLink link = new SensorDataLink(context)) {
                link.connect();
                assertEquals(86, link.poll().rpm);
                if (mode == Mode.REORDERED) assertEquals(87, link.poll().rpm);
                else {
                    IOException timeout = assertThrows(java.net.SocketTimeoutException.class, link::poll);
                    assertTrue(link.canRetry(timeout));
                    context.connection.onBindingDied(context.name);
                    assertFalse(link.canRetry(timeout));
                }
                assertEquals(8, context.commands.size());
            }
        }
    }

    @Test public void cancelledAndDisconnectedSessionsDoNotSendFurtherReads() throws Exception {
        Fake context = new Fake(Mode.GOOD);
        try (SensorDataLink link = new SensorDataLink(context)) {
            link.connect();
            link.poll();
            context.connection.onServiceDisconnected(context.name);
            assertThrows(IOException.class, link::poll);
            link.cancel();
            assertThrows(IOException.class, link::poll);
            assertEquals(4, context.commands.size());
        }
        assertEquals(1, context.releases);
    }

    @Test public void malformedRepliesTimeoutAndBinderLossStopBeforeACompleteReading() throws Exception {
        for (Mode mode : new Mode[]{Mode.TIME_OUT, Mode.SILENT, Mode.WRONG_CHECKSUM, Mode.MISMATCH, Mode.DIED}) {
            Fake context = new Fake(mode);
            try (SensorDataLink link = new SensorDataLink(context)) {
                link.connect();
                IOException error = assertThrows(IOException.class, link::poll);
                assertFalse(link.canRetry(error));
                assertTrue(context.commands.size() < 4);
            }
            assertEquals(1, context.bindings);
            assertEquals(1, context.releases);
        }
    }

    @Test public void rejectedOrIncorrectProviderNeverTriggersAnotherBinding() {
        for (Mode mode : new Mode[]{Mode.REJECT, Mode.DENIED, Mode.WRONG_BINDER}) {
            Fake context = new Fake(mode);
            try (SensorDataLink link = new SensorDataLink(context)) {
                assertThrows(IOException.class, link::connect);
            }
            assertEquals(1, context.bindings);
            assertEquals(1, context.releases);
            assertTrue(context.commands.isEmpty());
        }
    }

    @Test public void invalidHexIsNotAReading() {
        for (String response : new String[]{null, "TIME_OUT", "", "F1 41 03 36 38 30 D3 z6",
                "F1 41 03 36 38 30 D3 0F6", "F1 41 03 36 38 30 D3 F6 00 00 00 00"}) {
            assertThrows(IOException.class, () -> SensorDataLink.frame(response));
        }
    }

    @Test public void sourceIsExplicitAndExpires() {
        ServiceApi api = new ServiceApi(null, null);
        try {
            api.original(Samples.original(), SystemClock.elapsedRealtime(), AfferFree.SENSOR_DATA);
            assertEquals("sensor_data", api.getLatest().getString(AfferFree.SOURCE));
            assertEquals(654, api.getLatest().getInt(AfferFree.ADC));
            api.original(Samples.original(), SystemClock.elapsedRealtime() - 750, AfferFree.SENSOR_DATA);
            assertNotNull(api.getLatest());
            api.original(Samples.original(), SystemClock.elapsedRealtime() - 1001, AfferFree.SENSOR_DATA);
            assertNull(api.getLatest());
            assertEquals("SensorData readings timed out", api.getConnectionError());
            api.original(Samples.original(), SystemClock.elapsedRealtime() - 1500, AfferFree.METRICS_SERVICE);
            assertEquals("metrics_service", api.getLatest().getString(AfferFree.SOURCE));
            api.original(Samples.original(), SystemClock.elapsedRealtime() - 2501, AfferFree.METRICS_SERVICE);
            assertNull(api.getLatest());
            assertEquals("MetricsService readings timed out", api.getConnectionError());
            api.original(Samples.original(), SystemClock.elapsedRealtime() - 750);
            assertNull(api.getLatest());
            assertEquals("USB readings timed out", api.getConnectionError());
        } finally {
            api.close();
        }
    }
}
