package org.afferfree;

import android.os.Bundle;
import android.os.RemoteCallbackList;
import android.os.RemoteException;

import org.afferfree.client.IAfferFree;
import org.afferfree.client.IMetricsListener;
import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.TreadStatus;
import org.afferfree.protocol.V1Status;

import java.util.function.Supplier;

import static org.afferfree.client.AfferFree.*;

/** One IPC contract across all models. Only the service I/O thread publishes samples. */
final class ServiceApi extends IAfferFree.Stub {
    private final BikeBinder.Controller bike;
    private final TreadBinder.Controller tread;
    private final Supplier<String> status;
    private final RemoteCallbackList<IMetricsListener> listeners = new RemoteCallbackList<>();
    private volatile Bundle last;
    private long sequence;

    boolean listening() { return listeners.getRegisteredCallbackCount() > 0; }

    ServiceApi(BikeBinder.Controller bike, TreadBinder.Controller tread) {
        this(bike, tread, () -> bike.message());
    }

    ServiceApi(BikeBinder.Controller bike, TreadBinder.Controller tread, Supplier<String> status) {
        this.bike = bike;
        this.tread = tread;
        this.status = status;
    }

    @Override public Bundle getLatest() {
        Bundle sample = last;
        return isFresh(sample) ? new Bundle(sample) : null;
    }

    @Override public String getConnectionError() {
        Bundle sample = last;
        if (isFresh(sample)) return null;
        if (sample == null) return status.get();
        if (AURORA_STOCK.equals(sample.getString(SOURCE))) return "Tread+ readings timed out";
        if (METRICS_SERVICE.equals(sample.getString(SOURCE))) return "MetricsService readings timed out";
        return SENSOR_DATA.equals(sample.getString(SOURCE)) ? "SensorData readings timed out" : "USB readings timed out";
    }

    @Override public void subscribe(IMetricsListener listener) {
        if (listener == null) throw new IllegalArgumentException("Missing listener");
        listeners.register(listener);
    }

    @Override public void unsubscribe(IMetricsListener listener) {
        if (listener != null) listeners.unregister(listener);
    }

    private Bundle sample(String machine, String source, long received) {
        Bundle b = new Bundle();
        b.putString(MACHINE, machine);
        b.putString(SOURCE, source);
        b.putLong(RECEIVED_MS, received);
        b.putLong(SEQUENCE, ++sequence);
        return b;
    }

    void original(V1Status s, long received) {
        original(s, received, USB);
    }

    void original(V1Status s, long received, String source) {
        Bundle b = sample(BIKE, source, received);
        b.putInt(RPM, s.rpm);
        b.putDouble(WATTS, s.watts());
        b.putInt(RESISTANCE, s.resistance);
        if (s.adc >= 0) b.putInt(ADC, s.adc);
        publish(b);
    }

    void flatiron(FlatironSession.Status s, long received) {
        Bundle b = sample(FLATIRON, USB, received);
        b.putInt(RPM, s.rpm);
        b.putDouble(WATTS, s.watts);
        b.putInt(RESISTANCE, s.resistance);
        b.putInt(BRAKE_POSITION, s.brakePosition);
        b.putInt(SYSTEM_STATE, s.systemState);
        publish(b);
    }

    void plus(BikeStatus s, long received) {
        Bundle b = sample(BIKE_PLUS, USB, received);
        b.putInt(RPM, s.rpm);
        b.putDouble(WATTS, s.watts());
        b.putInt(RESISTANCE, s.resistance);
        b.putInt(TARGET_RESISTANCE, s.target);
        b.putInt(MOTOR_POSITION, s.position);
        if (s.targetWatts != null) b.putInt(TARGET_WATTS, s.targetWatts);
        if (s.motorDriverId >= 0) {
            b.putInt(MOTOR_DRIVER_ID, s.motorDriverId);
            b.putInt(LOAD_CELL_ID, s.loadCellId);
            b.putInt(POWER_MODE, s.powerMode);
            if (s.targetWatts != null && Float.isFinite(s.powerTargetResistance)) {
                b.putFloat(POWER_TARGET_RESISTANCE, s.powerTargetResistance);
            }
        }
        publish(b);
    }

    void aurora(AuroraReader.Sample sample) {
        Bundle b = new Bundle();
        sample.writeTo(b);
        b.putLong(SEQUENCE, ++sequence);
        publish(b);
    }

    void treadMetrics(TreadMetrics sample) {
        Bundle b = new Bundle();
        sample.writeTo(b);
        b.putLong(SEQUENCE, ++sequence);
        publish(b);
    }

    void treadmill(TreadStatus s, long received) {
        Bundle b = sample(TREAD, USB, received);
        b.putDouble(SPEED_MPH, s.speed / 10.0);
        b.putDouble(GRADE_PERCENT, s.incline / 10.0);
        b.putDouble(TARGET_SPEED_MPH, s.targetSpeed / 10.0);
        b.putDouble(TARGET_GRADE_PERCENT, s.targetIncline / 10.0);
        b.putDouble(MAX_SPEED_MPH, s.maxSpeed / 10.0);
        b.putDouble(MAX_GRADE_PERCENT, s.maxIncline / 10.0);
        b.putInt(MOTOR_RPM, s.rpm);
        b.putInt(SAFETY_KEY, s.key);
        if (s.sleepLock() >= 0) b.putBoolean(TREAD_LOCKED, s.sleepLock() != 0);
        if (s.hasHealth) b.putInt(TREAD_HEALTH, s.health);
        if (s.eventCount >= 0) {
            b.putInt(TREAD_EVENT_COUNT, s.eventCount);
            b.putInt(TREAD_LOG_FLAGS, s.logFlags);
            b.putBoolean(TREAD_LOG_AVAILABLE, s.logAvailable());
            b.putBoolean(TREAD_STOP_EVENT, s.stopEvent());
            b.putInt(WATCHDOG_MAX_IDLE, s.watchdogMaxIdle);
            b.putInt(WATCHDOG_RESETS, s.watchdogResets);
        }
        b.putInt(PERSON_PRESENT, s.person);
        publish(b);
    }

    private void publish(Bundle sample) {
        last = sample;
        int count = listeners.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    IMetricsListener listener = listeners.getBroadcastItem(i);
                    if (sample == null) listener.onDisconnected();
                    else listener.onMetrics(new Bundle(sample));
                } catch (RemoteException | RuntimeException ignored) {
                    // A lost listener must not suppress other deliveries.
                }
            }
        } finally {
            listeners.finishBroadcast();
        }
    }

    void offline() {
        if (last != null) publish(null);
    }

    void close() {
        offline();
        listeners.kill();
    }

    @Override public void setResistance(int percent) { bike.send(Control.RESISTANCE, percent); }
    @Override public void setTargetPower(int watts) { bike.send(Control.POWER, watts); }
    @Override public void stopTargetPower() { bike.send(Control.POWER_OFF, null); }
    @Override public void setMotorPosition(int position) {
        throw new IllegalStateException(Control.POSITION_UNSUPPORTED);
    }
    @Override public void homeMotor() { bike.send(Control.HOME, null); }
    @Override public void calibrateBike() { bike.send(Control.CALIBRATE, null); }
    @Override public void setSpeed(int tenthsMph) { tread.adjust(Prism.Control.SPEED, tenthsMph); }
    @Override public void setIncline(int tenthsPercent) { tread.adjust(Prism.Control.INCLINE, tenthsPercent); }
    @Override public void stopBelt() { tread.adjust(Prism.Control.SPEED, 0); }
}
