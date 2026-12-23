package org.afferfree;

import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import java.util.function.Consumer;

/** Listener transactions shared by IV1Interface and ITreadInterface. */
abstract class SensorBinder extends Binder {
    private final String api;
    private final int register, rate;
    private final Callbacks listeners;
    private long lastReport;
    private volatile int interval;

    SensorBinder(String api, String callback, int register, int rate) {
        this.api = api;
        this.register = register;
        this.rate = rate;
        listeners = new Callbacks(callback);
        attachInterface(null, api);
    }

    @Override protected final boolean onTransact(int code, Parcel in, Parcel out, int flags)
            throws RemoteException {
        if (code < FIRST_CALL_TRANSACTION || code > LAST_CALL_TRANSACTION) {
            return super.onTransact(code, in, out, flags);
        }
        in.enforceInterface(api);
        if (code == register || code == register + 1) {
            if (out == null) return false;
            IBinder target = in.readStrongBinder();
            // 2.4.444 provides just the callback. Later callers add one or two strings.
            if (code == register && register == 48 && in.dataAvail() > 0) in.readString();
            if (in.dataAvail() > 0) in.readString();
            listeners.update(target, code == register);
            out.writeNoException();
            return true;
        }
        if (code == rate) {
            if (out == null || in.dataAvail() != 4) return false;
            int ms = in.readInt();
            if (ms >= 0) interval = ms;
            out.writeNoException();
            out.writeInt(ms < 0 ? -1 : 0);
            return true;
        }
        return transactSensor(code, in, out);
    }

    abstract boolean transactSensor(int code, Parcel in, Parcel out) throws RemoteException;

    void publish(Consumer<Parcel> data) {
        long now = SystemClock.elapsedRealtime();
        if (lastReport == 0 || now - lastReport >= interval) {
            lastReport = now;
            listeners.broadcast(1, data);
        }
    }

    void error(long code) {
        lastReport = 0;
        listeners.broadcast(2, p -> p.writeLong(code));
    }

    void close() { listeners.close(); }
}
