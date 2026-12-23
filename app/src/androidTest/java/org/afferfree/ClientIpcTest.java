package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.Process;
import android.os.SystemClock;

import androidx.test.platform.app.InstrumentationRegistry;

import org.afferfree.client.AfferFree;
import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.V1Status;
import org.junit.Assume;
import org.junit.Test;

import java.util.Arrays;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** Requires the client test APK. A separate UID uses the same generated API as a real consumer. */
public class ClientIpcTest implements ServiceConnection, BikeBinder.Controller, TreadBinder.Controller {
    private final BlockingQueue<IBinder> connection = new ArrayBlockingQueue<>(1);
    private final BlockingQueue<Message> results = new ArrayBlockingQueue<>(12);
    private final BlockingQueue<String> writes = new ArrayBlockingQueue<>(12);
    private final ServiceApi simulated = new ServiceApi(this, this);
    private volatile Machine active = Machine.NONE;

    @Override public void onServiceConnected(ComponentName name, IBinder service) { connection.offer(service); }
    @Override public void onServiceDisconnected(ComponentName name) { }

    @Override public void send(Control command, Integer value) {
        if (active != Machine.PLUS) throw new IllegalStateException("Bike+ offline");
        writes.add(Arrays.toString(command.encode(value)));
    }

    @Override public void adjust(Prism.Control control, int target) {
        if (active != Machine.TREAD) throw new IllegalStateException("Tread offline");
        writes.add(Arrays.toString(control.encode(target)));
    }

    @Override public TreadParcel tread() { return null; }
    @Override public boolean supports(int feature) { return false; }
    @Override public Titan platform() { return null; }
    @Override public BikeStatus snapshot() { return null; }
    @Override public void request(int transaction) {}
    @Override public String message() { return ""; }

    private Bundle result(int code) throws InterruptedException {
        Message m = results.poll(8, TimeUnit.SECONDS);
        assertNotNull("No response from the external Android client", m);
        assertEquals(code, m.what);
        assertNotEquals(Process.myUid(), m.arg1);
        assertNotEquals(Process.myPid(), m.arg2);
        return m.getData();
    }

    @Test public void separateAppCanDiscoverSubscribeAndSendCommands() throws Exception {
        Assume.assumeTrue("true".equals(InstrumentationRegistry.getArguments().getString("ipc")));
        Context app = InstrumentationRegistry.getInstrumentation().getTargetContext();
        Messenger callback = new Messenger(new Handler(Looper.getMainLooper(), m -> {
            results.add(Message.obtain(m));
            return true;
        }));
        Intent probe = new Intent().setClassName("org.afferfree.client.test",
                "org.afferfree.client.test.ClientProbe");
        assertTrue("Install the client test APK first", app.bindService(probe, this, Context.BIND_AUTO_CREATE));
        try {
            IBinder remote = connection.poll(8, TimeUnit.SECONDS);
            assertNotNull(remote);
            Messenger caller = new Messenger(remote);
            Message discover = Message.obtain(null, 1);
            discover.replyTo = callback;
            caller.send(discover);
            Bundle offline = result(1);
            assertTrue(offline.getString("connectionError", "").contains("USB"));
            Message subscribe = Message.obtain(null, 2);
            subscribe.getData().putBinder("simulated", simulated);
            subscribe.replyTo = callback;
            caller.send(subscribe);
            assertTrue(result(2).isEmpty());

            active = Machine.BIKE;
            simulated.original(Samples.original(), SystemClock.elapsedRealtime());
            Bundle bike = result(3);
            assertEquals(AfferFree.USB, bike.getString(AfferFree.SOURCE));
            assertEquals(AfferFree.BIKE, bike.getString(AfferFree.MACHINE));
            assertEquals(218.5, bike.getDouble(AfferFree.WATTS), 0);
            assertEquals(83, bike.getInt(AfferFree.RPM));
            assertEquals(42, bike.getInt(AfferFree.RESISTANCE));
            assertTrue(writes.isEmpty());

            simulated.original(Samples.original(), SystemClock.elapsedRealtime(), AfferFree.SENSOR_DATA);
            Bundle sensor = result(3);
            assertEquals(AfferFree.SENSOR_DATA, sensor.getString(AfferFree.SOURCE));
            assertEquals(AfferFree.BIKE, sensor.getString(AfferFree.MACHINE));
            assertEquals(654, sensor.getInt(AfferFree.ADC));
            assertTrue(sensor.getLong(AfferFree.SEQUENCE) > bike.getLong(AfferFree.SEQUENCE));
            assertTrue(writes.isEmpty());

            V1Status workout = new V1Status(81, 18625, 43, -1, "", null);
            long received = SystemClock.elapsedRealtime() - 1200;
            simulated.original(workout, received, AfferFree.METRICS_SERVICE);
            Bundle metrics = result(3);
            assertEquals("metrics_service", metrics.getString(AfferFree.SOURCE));
            assertEquals(AfferFree.BIKE, metrics.getString(AfferFree.MACHINE));
            assertEquals(186.25, metrics.getDouble(AfferFree.WATTS), 0);
            assertEquals(received, metrics.getLong(AfferFree.RECEIVED_MS));
            assertFalse(metrics.containsKey(AfferFree.ADC));
            assertFalse(metrics.containsKey(AfferFree.TARGET_RESISTANCE));
            assertTrue(writes.isEmpty());
            simulated.offline();
            result(4);
            assertNull(simulated.getLatest());

            // A Titan taking over from read-only metrics must supply both resistance
            // values. Grupetto uses the target as feedback for its ANT+ trainer.
            active = Machine.usb(0x317e, 0xa005);
            simulated.plus(Samples.plus(), SystemClock.elapsedRealtime());
            Bundle plus = result(3);
            assertEquals(AfferFree.USB, plus.getString(AfferFree.SOURCE));
            assertEquals(AfferFree.BIKE_PLUS, plus.getString(AfferFree.MACHINE));
            assertEquals(43, plus.getInt(AfferFree.RESISTANCE));
            assertEquals(46, plus.getInt(AfferFree.TARGET_RESISTANCE));
            assertTrue(plus.getLong(AfferFree.SEQUENCE) > metrics.getLong(AfferFree.SEQUENCE));
            assertEquals(220.25, plus.getDouble(AfferFree.WATTS), 0);
            assertEquals(2301, plus.getInt(AfferFree.MOTOR_POSITION));
            assertThrows(IllegalStateException.class, () -> simulated.setMotorPosition(1000));
            assertEquals(Arrays.toString(Control.RESISTANCE.encode(42)), writes.remove());
            assertEquals(Arrays.toString(Control.POWER.encode(230)), writes.remove());
            assertEquals(Arrays.toString(Control.POWER_OFF.encode(null)), writes.remove());
            active = Machine.NONE;
            simulated.offline();
            result(4);
            assertNull(simulated.getLatest());
            assertThrows(IllegalStateException.class, () -> simulated.setResistance(42));
            assertTrue(writes.isEmpty());

            active = Machine.TREAD;
            simulated.treadmill(Samples.treadmill(1, 0, 0),
                    SystemClock.elapsedRealtime());
            Bundle tread = result(3);
            assertEquals(AfferFree.USB, tread.getString(AfferFree.SOURCE));
            assertEquals(AfferFree.TREAD, tread.getString(AfferFree.MACHINE));
            assertEquals(0, tread.getInt(AfferFree.TREAD_HEALTH, -1));
            assertFalse(tread.getBoolean(AfferFree.TREAD_LOCKED, true));
            assertEquals(6.1, tread.getDouble(AfferFree.SPEED_MPH), 0);
            assertEquals(3.5, tread.getDouble(AfferFree.GRADE_PERCENT), 0);
            assertFalse(tread.containsKey(AfferFree.WATTS));
            assertEquals(Arrays.toString(Prism.Control.SPEED.encode(60)), writes.remove());
            assertEquals(Arrays.toString(Prism.Control.INCLINE.encode(35)), writes.remove());
            assertEquals(Arrays.toString(Prism.Control.SPEED.encode(0)), writes.remove());
            assertTrue(writes.isEmpty());
            simulated.offline();
            result(4);
            assertNull(simulated.getLatest());
        } finally {
            simulated.close();
            app.unbindService(this);
        }
    }
}
