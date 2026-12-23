package org.afferfree;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Titan;

/** Wire-compatible IBikeInterface operations for Titan. Unknown transactions return false. */
final class BikeBinder extends Binder {
    static final String API = "com.onepeloton.affernetservice.IBikeInterface";
    static final String CALLBACK = "com.onepeloton.affernetservice.IBikeCallback";

    interface Controller {
        BikeStatus snapshot();
        default FlatironSession.Status flatiron() { return null; }
        Titan platform();
        void send(Control command, Integer value);
        void request(int transaction);
        String message();
    }

    final Controller bike;
    private final Callbacks listeners = new Callbacks(CALLBACK);
    private volatile int reportMs;
    private long lastReport;
    private long calibrationStart;
    private int calibrationError;
    private volatile int previousError = -1;

    BikeBinder(Controller bike) {
        this.bike = bike;
        attachInterface(null, API);
    }

    private static Control control(int code) {
        return switch (code) {
            case 7 -> Control.RESISTANCE;
            case 19 -> throw new IllegalStateException(Control.POSITION_UNSUPPORTED);
            case 21 -> Control.CALIBRATE;
            case 41 -> Control.HOME;
            case 50 -> Control.STALL;
            case 51 -> Control.POWER;
            case 52 -> Control.POWER_OFF;
            case 53 -> Control.RAMP_UP;
            case 54 -> Control.RAMP_DOWN;
            case 55 -> Control.MAX_RESISTANCE;
            case 56 -> Control.MIN_RPM;
            case 57 -> Control.IMMERSIVE;
            case 58 -> Control.BASELINE;
            case 59 -> Control.CLEAR_ERRORS;
            case 60 -> Control.SET_ERROR;
            default -> null;
        };
    }

    @Override protected boolean onTransact(int code, Parcel in, Parcel out, int flags) throws RemoteException {
        if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) {
            return super.onTransact(code, in, out, flags);
        }
        in.enforceInterface(API);
        // The stock proxy sends setResistance one-way. Some clients use a synchronous call.
        if (out == null && code != 7) return false;
        Control control = control(code);
        if (control != null) {
            boolean returnsBoolean = (code >= 53 && code <= 58) || code == 60;
            if (in.dataAvail() != (control.takesValue() ? 4 : 0)) {
                throw new IllegalArgumentException("Invalid command arguments");
            }
            boolean accepted = true;
            try {
                bike.send(control, control.takesValue() ? in.readInt() : null);
            } catch (IllegalArgumentException e) {
                if (!returnsBoolean) throw e;
                accepted = false;
            }
            if (out == null) return true;
            out.writeNoException();
            if (returnsBoolean) out.writeInt(accepted ? 1 : 0);
            return true;
        }
        if (code == 42 || code == 47 || code == 49) {
            bike.request(code);
            out.writeNoException();
            return true;
        }

        if (code == 15 || code == 16) {
            IBinder client = in.readStrongBinder();
            if (in.dataAvail() > 0) in.readString(); // client name since 2.4.490
            listeners.update(client, code == 15);
            out.writeNoException();
            return true;
        }
        if (code == 27) {
            int ms = in.readInt();
            if (ms >= 0) reportMs = ms;
            out.writeNoException();
            out.writeInt(ms < 0 ? -1 : 0);
            return true;
        }
        if (code == 25) {
            previousError = -1;
            out.writeNoException();
            return true;
        }
        if (code == 61) {
            int bit = in.readInt();
            Titan platform = bike.platform();
            out.writeNoException();
            out.writeInt(bit <= 4 && platform != null && platform.supports(bit) ? 1 : 0);
            return true;
        }
        BikeStatus s = bike.snapshot();
        if (code == 14) {
            out.writeNoException();
            FlatironSession.Status flat = s == null ? bike.flatiron() : null;
            if (flat == null) BikeParcel.write(out, s);
            else V1Parcel.writeFlatiron(out, flat);
            return true;
        }
        if (!(code >= 1 && code <= 13 || code == 23 || code == 24 || code == 26
                || code >= 29 && code <= 39)) return false;
        if (s == null) throw new IllegalStateException("Bike+ offline");
        int slot = s.errorIndex - 1;
        boolean validSlot = slot >= 0 && slot < 5;
        out.writeNoException();
        switch (code) {
            case 1 -> out.writeLong(s.rpm);
            case 2 -> out.writeLong(s.powerRaw);
            case 3 -> out.writeLong(s.position);
            case 4 -> out.writeLong(s.load);
            case 5 -> out.writeInt(s.resistance);
            case 6 -> out.writeInt(s.target);
            case 8 -> out.writeString(s.firmware);
            case 9 -> out.writeByteArray(s.bytes());
            case 10 -> out.writeString(s.packetTime());
            case 11 -> out.writeInt(s.start);
            case 12 -> out.writeInt(s.end);
            case 13 -> out.writeInt(s.calibration);
            case 23 -> out.writeInt(s.system == 2 || s.system == 6 ? 1 : 0);
            case 24 -> out.writeLong(Math.max(previousError, 0));
            case 26 -> out.writeInt(s.calibration == 0 ? 0 : 1);
            case 29 -> out.writeInt(s.angle);
            case 30 -> out.writeInt(s.system);
            case 31 -> out.writeInt(s.errorIndex);
            case 32 -> out.writeInt(s.system >= 4 && s.system <= 7 && validSlot ? s.errorCode(slot) : -1);
            case 33 -> out.writeString(validSlot ? s.errorTime(slot) : "");
            case 34 -> out.writeIntArray(s.errorMap());
            case 35 -> out.writeString(s.pSerial());
            case 36 -> out.writeString(s.qSerial());
            case 37 -> out.writeString(s.frameSerial());
            case 38 -> out.writeString(s.loadSerial());
            case 39 -> out.writeFloat(s.loadOffset());
        }
        return true;
    }

    void offline() {
        lastReport = 0;
        previousError = -1;
        calibrationStart = 0;
        listeners.broadcast(2, p -> p.writeLong(15));
    }

    void publish(FlatironSession.Status s) {
        long now = SystemClock.elapsedRealtime();
        if (lastReport == 0 || now - lastReport >= reportMs) {
            lastReport = now;
            listeners.broadcast(1, p -> V1Parcel.writeFlatiron(p, s));
        }
    }

    void publish(BikeStatus s) {
        long now = SystemClock.elapsedRealtime();
        if (lastReport == 0 || now - lastReport >= reportMs) {
            lastReport = now;
            listeners.broadcast(1, p -> BikeParcel.write(p, s));
        }
        int error = s.system >= 4 && s.system <= 7 && s.errorIndex >= 1 && s.errorIndex <= 5
                ? s.errorCode(s.errorIndex - 1) : -1;
        if (error >= 0 && error != previousError) listeners.broadcast(2, p -> p.writeLong(error));
        previousError = error;
        if (s.calibration != 0 || calibrationStart != 0) calibration(s, now);
    }

    private void calibration(BikeStatus s, long now) {
        if (calibrationStart == 0) {
            calibrationStart = now;
            calibrationError = 0;
        }
        for (int code : s.errorMap()) {
            if (code != 0 && code != 1 && code != 8 && code != 10) calibrationError = code;
        }
        for (int code : s.extendedErrors()) if (code != 0) calibrationError = code;
        boolean done = s.calibration == 0;
        int duration = s.calibration == 1 ? 3500 : 20000;
        int percent = done ? (calibrationError == 0 ? 100 : 0)
                : (int) Math.min(99, (now - calibrationStart) * 100 / duration + 1);
        if (done) calibrationStart = 0;
        listeners.broadcast(3, p -> {
            p.writeInt(percent);
            p.writeInt(done && calibrationError == 0 ? 1 : 0);
            p.writeLong(done ? calibrationError : 0);
        });
    }

    void boardSerial(String value) { listeners.broadcast(6, p -> p.writeString(value)); }

    void diagnosticData(int code, byte[] bytes) {
        listeners.broadcast(code, p -> {
            p.writeInt(1);
            p.writeInt(bytes.length);
            p.writeByteArray(bytes);
        });
    }

    void close() { listeners.close(); }
}
