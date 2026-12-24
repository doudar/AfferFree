package org.afferfree;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.SystemClock;

import org.afferfree.client.AfferFree;
import org.afferfree.protocol.V1Status;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** One read-only subscription to Bike or Tread+ readings published by Workout Services. */
final class MetricsLink implements ServiceConnection, AutoCloseable {
    static final String PACKAGE = "com.onepeloton.workoutservices.app";
    private static final String SERVICE = "com.onepeloton.workoutservices.metrics.IMetricsServiceInterface";
    private static final String CALLBACK = "com.onepeloton.workoutservices.metrics.IMetricsServiceCallback";
    private static final int REGISTER = 3, UNREGISTER = 4;
    // A stuck Binder call cannot be interrupted. Limit the whole process to one call and one queued job.
    private static final ThreadPoolExecutor IPC = new ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1));

    static final class Sample {
        final V1Status status;
        final long received;
        final TreadMetrics tread;
        Sample(V1Status status, TreadMetrics tread, long received) {
            this.status = status;
            this.tread = tread;
            this.received = received;
        }
    }

    private final Context context;
    private final CompletableFuture<Void> connected = new CompletableFuture<>();
    private final CompletableFuture<Void> registered = new CompletableFuture<>();
    private final Listener listener = new Listener(this);
    private boolean bound;
    private IBinder remote;
    private IOException failure;
    private Sample pending;
    private long lastReceived = -1, deadline;

    private final TreadMetrics.Stream treadStream;

    MetricsLink(Context context) { this(context, null); }

    private MetricsLink(Context context, TreadMetrics.Stream stream) {
        this.context = context;
        treadStream = stream;
    }

    static MetricsLink treadPlus(Context context) { return new MetricsLink(context, new TreadMetrics.Stream()); }

    private static Intent intent() { return new Intent(SERVICE).setPackage(PACKAGE); }

    static boolean available(Context context) {
        PackageManager pm = context.getPackageManager();
        ResolveInfo match = pm.resolveService(intent(), 0);
        if (match == null || match.serviceInfo == null) return false;
        var info = match.serviceInfo;
        return PACKAGE.equals(info.packageName) && info.enabled && info.exported
                && (info.permission == null || pm.checkPermission(info.permission, context.getPackageName())
                == PackageManager.PERMISSION_GRANTED);
    }

    void connect() throws IOException {
        synchronized (this) {
            if (failure != null) throw failure;
            if (bound) throw new IOException("MetricsService already bound");
            bound = true;
        }
        try {
            if (!context.bindService(intent(), this, Context.BIND_AUTO_CREATE)) {
                throw new IOException("Cannot bind MetricsService");
            }
            await(connected, 3000);
            register(remote, listener, registered);
            await(registered, 1500);
            synchronized (this) {
                if (failure != null) throw failure;
                if (lastReceived < 0) deadline = SystemClock.elapsedRealtime() + 5000;
            }
        } catch (SecurityException | RejectedExecutionException e) {
            close();
            throw new IOException(e instanceof SecurityException ? "MetricsService access denied" : "MetricsService busy", e);
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    @Override public synchronized void onServiceConnected(ComponentName name, IBinder binder) {
        if (connected.isDone()) return;
        if (binder == null || !PACKAGE.equals(name.getPackageName())) {
            fail(new IOException("Unexpected metrics service"));
            return;
        }
        remote = binder;
        connected.complete(null);
    }
    @Override public void onNullBinding(ComponentName name) { fail(new IOException("MetricsService unavailable")); }
    @Override public void onServiceDisconnected(ComponentName name) { fail(new IOException("MetricsService disconnected")); }
    @Override public void onBindingDied(ComponentName name) { fail(new IOException("MetricsService binding lost")); }

    // Never retain the Context on a blocked worker. If cancellation wins the race with registration,
    // that same worker must remove the late subscription before it can take another job.
    private static void register(IBinder service, Listener listener, CompletableFuture<Void> result) {
        IPC.execute(() -> {
            boolean attempted = false;
            try {
                if (result.isDone()) return;
                if (!SERVICE.equals(service.getInterfaceDescriptor())) throw new IOException("Unexpected MetricsService interface");
                if (result.isDone()) return;
                attempted = true;
                transact(service, listener, REGISTER);
                if (result.complete(null)) return;
            } catch (Exception e) {
                result.completeExceptionally(e);
            }
            if (attempted) unregister(service, listener);
        });
    }

    private static void transact(IBinder service, Listener listener, int code) throws RemoteException, IOException {
        Parcel request = Parcel.obtain(), response = Parcel.obtain();
        try {
            request.writeInterfaceToken(SERVICE);
            request.writeStrongBinder(listener);
            if (!service.transact(code, request, response, 0)) throw new IOException("MetricsService subscription rejected");
            response.readException();
        } finally {
            response.recycle();
            request.recycle();
        }
    }

    private static void unregister(IBinder service, Listener listener) {
        try {
            transact(service, listener, UNREGISTER);
        } catch (IOException | RemoteException | RuntimeException ignored) {
            // The remote process may already have died. This listener is detached locally.
        }
    }

    private static void await(Future<?> future, int millis) throws IOException {
        try {
            future.get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new SocketTimeoutException("MetricsService connection timed out");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("MetricsService interrupted", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            throw new IOException(cause instanceof SecurityException ? "MetricsService access denied" :
                    "MetricsService subscription failed", cause);
        }
    }

    private static final class Listener extends Binder {
        volatile MetricsLink target;
        Listener(MetricsLink link) {
            target = link;
            attachInterface(null, CALLBACK);
        }

        @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
            if (code != FIRST_CALL_TRANSACTION) return super.onTransact(code, data, reply, flags);
            data.enforceInterface(CALLBACK);
            MetricsLink link = target;
            if (link != null) {
                long received = SystemClock.elapsedRealtime();
                try {
                    if (data.readInt() != 0) link.accept(data.readBundle(MetricsLink.class.getClassLoader()), received);
                } catch (IOException changed) {
                    link.fail(changed);
                } catch (RuntimeException ignored) {
                    // Malformed or unknown payloads must not refresh the reading deadline.
                }
            }
            if (reply != null) reply.writeNoException();
            return true;
        }
    }

    @SuppressWarnings("deprecation")
    private static Object field(Object object, String name) {
        if (object instanceof Bundle bundle) return bundle.get(name);
        if (object instanceof Map<?, ?> values) return values.get(name);
        return null;
    }

    private static double value(Object bike, String metric) {
        Object current = field(field(bike, metric), "current");
        return current instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    private static V1Status decode(Bundle event) {
        Object kind = field(event, "metrics_callback_type_name");
        if (kind != null && !"METRICS".equals(kind)) return null;
        Object bike = field(event, "metrics_bike_map");
        double watts = value(bike, "power"), rpm = value(bike, "cadence"), level = value(bike, "resistance");
        // Check before rounding so NaN, negative fractions and integer overflow cannot look valid.
        if (!(watts >= 0 && watts <= 2000 && rpm >= 0 && rpm <= 199 && level >= 0 && level <= 100)) return null;
        return new V1Status((int) Math.round(rpm), (int) Math.round(watts * 100), (int) Math.round(level), -1, "", null);
    }

    private synchronized void accept(Bundle event, long received) throws IOException {
        if (failure != null || received < lastReceived || (deadline != 0 && received >= deadline)) return;
        V1Status bike = treadStream == null ? decode(event) : null;
        TreadMetrics tread = treadStream == null ? null : treadStream.receive(event, received);
        if (bike == null && tread == null) return;
        lastReceived = received;
        deadline = received + (tread == null ? 6000 : AfferFree.METRICS_MAX_AGE_MS);
        pending = new Sample(bike, tread, received);
        notifyAll();
    }

    /** One consumer, one most recent complete update. Yield to USB discovery at least every second. */
    synchronized Sample next() throws IOException {
        long until = SystemClock.elapsedRealtime() + 1000;
        while (true) {
            if (failure != null) throw failure;
            long now = SystemClock.elapsedRealtime();
            if (now >= deadline) {
                String reason = lastReceived >= 0 ? "MetricsService stalled" :
                        treadStream != null && treadStream.last() != null ? "MetricsService sent only a snapshot" :
                        "No MetricsService readings";
                fail(new SocketTimeoutException(reason));
                throw failure;
            }
            if (pending != null) {
                Sample sample = pending;
                pending = null;
                if (now - sample.received <= AfferFree.METRICS_MAX_AGE_MS) return sample;
            }
            long remaining = Math.min(until, deadline) - now;
            if (remaining <= 0) return null;
            try {
                wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("MetricsService interrupted", e);
            }
        }
    }

    private synchronized void fail(IOException error) {
        if (failure != null) return;
        failure = error;
        listener.target = null;
        pending = null;
        connected.completeExceptionally(error);
        registered.completeExceptionally(error);
        notifyAll();
    }

    void cancel() { fail(new IOException("MetricsService closed")); }

    @Override public void close() {
        cancel();
        if (!bound) return;
        bound = false;
        IBinder service = remote;
        remote = null;
        if (service != null && !registered.isCompletedExceptionally()) {
            Listener detached = listener;
            try {
                await(IPC.submit(() -> unregister(service, detached)), 1500);
            } catch (IOException | RejectedExecutionException ignored) {
                // Unbind even if the remote service stopped responding.
            }
        }
        try {
            context.unbindService(this);
        } catch (IllegalArgumentException ignored) {
            // A rejected bind may already have been released by Android.
        }
    }
}
