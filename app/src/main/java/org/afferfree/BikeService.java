package org.afferfree;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.ContentObserver;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserManager;
import android.provider.Settings;

import org.afferfree.SensorDataLink.Support;
import org.afferfree.client.AfferFree;
import org.afferfree.client.IAfferFree;
import org.afferfree.protocol.BikeSession;
import org.afferfree.protocol.BikeStatus;
import org.afferfree.protocol.Control;
import org.afferfree.protocol.Diagnostics;
import org.afferfree.protocol.FlatironSession;
import org.afferfree.protocol.Prism;
import org.afferfree.protocol.TreadStatus;
import org.afferfree.protocol.Titan;
import org.afferfree.protocol.TreadSession;
import org.afferfree.protocol.V1;
import org.afferfree.protocol.V1Session;
import org.afferfree.protocol.V1Status;

import java.io.IOException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/** One equipment connection shared by all Binder clients and the dashboard. */
public final class BikeService extends Service implements BikeBinder.Controller, TreadBinder.Controller {
    private static final String CHANNEL = "bike";
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean platformChanged;
    private int platformObservers;
    private boolean platformDiagnostics;
    private volatile boolean readOnlyTread;
    private volatile FlatironSession flatiron;
    private volatile FlatironSession.Status flatData;
    private final ContentObserver platformObserver = new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) {
            platformChanged = true;
            AuroraReader active = aurora;
            if (active != null) active.cancel();
            MetricsLink workout = metrics;
            if (machine == Machine.AURORA && workout != null) workout.cancel();
        }
    };
    private final UsbTrace trace = new UsbTrace();
    private final Runnable reportUsb = new Runnable() {
        @Override public void run() {
            if (stopped) return;
            trace.summary();
            main.postDelayed(this, 1000);
        }
    };
    private boolean started, online;
    private String notificationText;
    private final ScheduledExecutorService io = Executors.newSingleThreadScheduledExecutor();
    private ScheduledFuture<?> wake;
    private final BikeBinder binder = new BikeBinder(this);
    private final V1Binder original = new V1Binder(this::calibration);
    private final TreadBinder treadmill = new TreadBinder(this);
    private final ServiceApi api = new ServiceApi(this, this);
    private final ServiceApi usbApi = new ServiceApi(this, this, this::usbMessage);
    private UsbManager manager;
    private volatile SensorDataLink sensorData;
    private volatile MetricsLink metrics;
    private boolean tryMetrics;
    private boolean tryTreadMetrics;
    private volatile TreadMetrics treadMetricsData;
    // One attempt per internal serial session, even when SensorData reconnects.
    private volatile PassiveBikeBinding stock;
    private volatile Support sensorMode = Support.NONE;
    private volatile BikeSession session;
    private volatile V1Session serialBike;
    private volatile TreadSession serialTread;
    private volatile AuroraReader aurora;
    private AuroraUsb auroraUsb;
    private volatile AuroraUsb.Session direct;
    private volatile long dashboardLeft = -1;
    private boolean stockAfterUsb;
    private volatile AuroraReader.Sample auroraData;
    private volatile Titan platform;
    private volatile Prism prism;
    private volatile Machine machine = Machine.NONE;
    private volatile BikeStatus last;
    private volatile V1Status bikeData;
    private volatile TreadParcel treadData;
    private volatile long received = -1000;
    private volatile String message = "Looking for a USB controller";
    private volatile boolean stopped;
    private int requestedId = -1;
    private int retryMs = 1000;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, BikeService.class));
    }

    @Override public void onCreate() {
        super.onCreate();
        manager = getSystemService(UsbManager.class);
        auroraUsb = new AuroraUsb(this);
        for (String key : new String[]{Machine.PLATFORM, Machine.VARIANT}) {
            try {
                getContentResolver().registerContentObserver(Settings.Global.getUriFor(key), false, platformObserver);
                platformObservers++;
            } catch (SecurityException ignored) {
                // Keep observing any readable key and recheck during discovery and reconnect.
            }
        }
        getSystemService(NotificationManager.class).createNotificationChannel(
                new NotificationChannel(CHANNEL, "Equipment connection", NotificationManager.IMPORTANCE_LOW));
        if (BuildConfig.DEBUG) {
            trace.event("service=" + BuildConfig.VERSION_NAME);
            main.postDelayed(reportUsb, 1000);
        }
        schedule(0);
    }

    private synchronized void schedule(int delay) {
        if (!stopped) wake = io.schedule(this::tick, delay, TimeUnit.MILLISECONDS);
    }

    void dashboard(boolean shown) {
        dashboardLeft = shown ? -1 : SystemClock.elapsedRealtime();
        if (auroraUsb != null && auroraUsb.foreground(shown)) {
            // Bring forward only a pending retry. A running read still owns its next tick.
            io.execute(() -> {
                if (!stopped && machine == Machine.AURORA && direct == null
                        && (aurora != null || metrics != null || tryTreadMetrics || stockAfterUsb)
                        && auroraUsb.canReplaceFallback(manager)) {
                    if (aurora != null || metrics != null) disconnect();
                    tryTreadMetrics = stockAfterUsb = false;
                }
                synchronized (this) {
                    if (wake != null && wake.cancel(false)) schedule(0);
                }
            });
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (!started) {
            started = true;
            foreground(fresh());
        }
        return START_STICKY;
    }

    private void foreground(boolean connected) {
        if (stopped || !started) return;
        String text = connected || internalBike() || machine.diagnosticsOnly() ? message : getString(R.string.waiting);
        if (online == connected && text.equals(notificationText)) return;
        notificationText = text;
        online = connected;
        PendingIntent dashboard = PendingIntent.getActivity(this, 0, new Intent(this, Dashboard.class),
                PendingIntent.FLAG_IMMUTABLE);
        Notification status = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.title))
                .setContentText(text)
                .setContentIntent(dashboard).setOnlyAlertOnce(true).setOngoing(true).build();
        if (Build.VERSION.SDK_INT >= 29) {
            int type = Build.VERSION.SDK_INT >= 34 && (!connected || internalBike() || machine == Machine.AURORA)
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                    : ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            try {
                startForeground(1, status, type);
            } catch (SecurityException e) {
                if (Build.VERSION.SDK_INT < 34 || !connected || internalBike() || machine == Machine.AURORA) throw e;
                foreground(false);
            }
        } else {
            startForeground(1, status);
        }
    }

    @Override public IBinder onBind(Intent intent) {
        String action = intent.getAction();
        if (AfferFree.ACTION_EQUIPMENT.equals(action)) return api;
        if (AfferFree.ACTION_USB.equals(action) || IAfferFree.DESCRIPTOR.equals(action)) return usbApi;
        if (action == null || BikeBinder.API.equals(action)) return binder;
        if (V1Binder.API.equals(action)) return original;
        if (TreadBinder.API.equals(action)) return treadmill;
        return null;
    }

    /** Runs on the serial owner before USB selection, including after a grant or a platform change. */
    boolean selectDiagnostics(Machine selected) {
        if (!selected.diagnosticsOnly()) return false;
        if (machine != selected) {
            releaseStock();
            disconnect();
            sensorMode = Support.NONE;
            tryMetrics = false;
            tryTreadMetrics = false;
            requestedId = -1;
            retryMs = 1000;
            message = selected.label + " detected · Waiting for verified readings";
            machine = selected;
            main.post(() -> foreground(false));
        }
        return true;
    }

    private void tick() {
        if (stopped) return;
        int delay = 1000;
        boolean awaitingSensor = false;
        try {
            if (platformChanged) {
                platformChanged = false;
                auroraUsb.end();
                stockAfterUsb = false;
                platformDiagnostics = false;
                releaseStock();
                disconnect();
                sensorMode = Support.NONE;
                tryMetrics = false;
                tryTreadMetrics = false;
            }
            long left = dashboardLeft;
            if (machine == Machine.AURORA && left >= 0 && SystemClock.elapsedRealtime() - left > 15000
                    && !api.listening()) {
                auroraUsb.end();
                if (direct != null) disconnect();
            }
            if (direct != null) {
                AuroraReader.Sample sample = direct.next();
                if (platformObservers < 2 && !AuroraReader.identified(this)) {
                    platformChanged = true;
                    disconnect();
                } else {
                    publishAurora(sample);
                }
                delay = 0;
                return;
            }
            if (machine == Machine.AURORA && metrics != null) {
                MetricsLink.Sample update = metrics.next();
                if (platformObservers < 2 && !AuroraReader.identified(this)) {
                    platformChanged = true;
                    disconnect();
                } else if (update != null) {
                    publishTreadMetrics(update.tread);
                }
                delay = 0;
                return;
            }
            if (aurora != null) {
                AuroraReader.Sample reading;
                try {
                    reading = aurora.next();
                } catch (InterruptedException cancelled) {
                    throw new IOException("Tread+ reader interrupted", cancelled);
                }
                if (platformObservers < 2 && !AuroraReader.identified(this)) {
                    platformChanged = true;
                    disconnect();
                } else if (!stopped && !platformChanged) {
                    publishAurora(reading);
                }
                delay = 0;
                return;
            }
            if (platformDiagnostics && platformObservers == 2) return;
            if (session == null && serialBike == null && serialTread == null && flatiron == null) {
                boolean discovering = sensorData == null && metrics == null;
                String name = null;
                if (discovering) {
                    name = Machine.readPlatform(key -> Settings.Global.getString(getContentResolver(), key));
                    platformDiagnostics = selectDiagnostics(Machine.platform(name));
                    if (Machine.confirmedAurora(name)) {
                        platformDiagnostics = false;
                        if (getSystemService(UserManager.class).isUserUnlocked()) {
                            if (AuroraUsb.occupied()) {
                                message = "Tread+ USB in use by another reader";
                                return;
                            }
                            if (!tryTreadMetrics && !stockAfterUsb) {
                                direct = auroraUsb.open();
                                if (stopped || platformChanged || direct != null) {
                                    delay = 0;
                                    return;
                                }
                            }
                            stockAfterUsb = false;
                            if (tryTreadMetrics) {
                                tryTreadMetrics = false;
                                if (!MetricsLink.available(this)) throw new IOException("MetricsService unavailable");
                                message = "Waiting for live Tread+ readings from MetricsService";
                                metrics = MetricsLink.treadPlus(this);
                                if (!stopped && !platformChanged) metrics.connect();
                            } else {
                                aurora = AuroraReader.open(this);
                            }
                            delay = 0;
                        }
                        return;
                    }
                    if (platformDiagnostics) return;
                }
                UsbDevice device = manager == null ? null : UsbPort.find(manager);
                if (device != null) {
                    // A newly selected adapter takes priority over all tablet readers.
                    releaseStock();
                    if (!discovering) {
                        disconnect();
                        return; // Read the platform again before a newly granted adapter can open.
                    }
                }
                if (sensorData == null && metrics == null) {
                    // A failed reconnect after a missed round also leaves us without readings.
                    awaitingSensor = stock != null;
                    if (!open(device, name)) return;
                }
            }
            if (stopped) return;
            // A missing platform allows a read-only probe, never an Affernet bind or stop.
            if (sensorData != null && sensorMode == Support.ORIGINAL && stock == null) {
                stock = new PassiveBikeBinding(getApplicationContext());
                if (!stopped && stock.bind()) {
                    // Let the stock service complete its initial probe before the first serial request.
                    delay = PassiveBikeBinding.PROBE_MS;
                    return;
                }
                if (stopped) return;
            }
            trace.stage(metrics != null ? "metrics" : sensorData != null ? "sensor-data" : "poll");
            if (session != null) {
                BikeStatus status = session.poll();
                if (stopped) return;
                last = status;
                connected();
                api.plus(status, received);
                usbApi.plus(status, received);
                binder.publish(status);
                delay = Titan.INTERVAL_MS;
            } else if (flatiron != null) {
                FlatironSession.Status status = flatiron.poll();
                if (stopped) return;
                flatData = status;
                connected();
                api.flatiron(status, received);
                usbApi.flatiron(status, received);
                binder.publish(status);
                delay = FlatironSession.INTERVAL_MS;
            } else if (metrics != null) {
                // Wait for an actual callback, waking at least once a second to check USB.
                MetricsLink.Sample sample = metrics.next();
                if (sample != null && !stopped) {
                    // A complete Bike reading cancels the pending stop, even if this stream later stalls.
                    if (received < 0 && stock != null) stock.close();
                    publishBike(sample.status, sample.received);
                }
                delay = 0;
            } else if (serialBike != null || sensorData != null) {
                awaitingSensor = sensorData != null;
                V1Status status = sensorData == null ? serialBike.poll() : sensorData.poll();
                if (stopped) return;
                if (stock != null) stock.receivedReading();
                awaitingSensor = false;
                publishBike(status, SystemClock.elapsedRealtime());
                delay = V1.INTERVAL_MS;
            } else if (serialTread != null) {
                TreadStatus sample = serialTread.poll();
                TreadParcel status = TreadParcel.direct(sample, System.currentTimeMillis());
                if (stopped) return;
                treadData = status;
                connected();
                api.treadmill(sample, received);
                usbApi.treadmill(sample, received);
                treadmill.publish(status::write);
                delay = Prism.INTERVAL_MS;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            disconnect();
        } catch (IOException | RuntimeException e) {
            if (awaitingSensor && metrics == null && !stopped) {
                if (stock != null) stock.missedReading();
                if (sensorData != null && sensorData.canRetry(e)) {
                    // Retry on the next tick without closing the binding or notifying clients of a loss.
                    delay = V1.INTERVAL_MS;
                    return;
                }
            } else if (metrics == null) {
                releaseStock();
            }
            // Space out attempts to claim a busy USB interface or serial service.
            tryMetrics = internalBike() && metrics == null && (stock == null || !stock.awaitingRetry());
            // Close the stock subscription before attempting the fallback. Back off only
            // after both readers have failed, then retry in the original order.
            tryTreadMetrics = machine == Machine.AURORA && aurora != null && !platformChanged;
            stockAfterUsb = direct != null && !platformChanged;
            if (tryTreadMetrics || stockAfterUsb) {
                delay = 0;
            } else if (stock != null && stock.stopPending()) {
                // Don't accumulate backoff on either side of this one-time, five-second probe.
                delay = 1000;
            } else if (machine == Machine.PLUS || machine == Machine.FLATIRON || machine == Machine.AURORA || internalBike()) {
                delay = retryMs;
                retryMs = Math.min(machine == Machine.AURORA ? 30000 : 8000, retryMs * 2);
            }
            trace.failure(e, delay);
            message = e.getMessage() == null ? "Equipment connection lost" : e.getMessage();
            disconnect();
        } finally {
            schedule(delay);
        }
    }

    private boolean open(UsbDevice device, String name) throws IOException {
        trace.stage("discovery");
        boolean fallback = tryMetrics;
        tryMetrics = false;
        Machine usb = device != null ? Machine.usb(device.getVendorId(), device.getProductId())
                : manager != null ? Machine.NONE : null;
        Machine expected = Machine.controller(name, usb);
        if (selectDiagnostics(expected)) return false;
        if (usb == Machine.BIKE && AuroraUsb.reserved(this, device, name)) {
            selectDiagnostics(Machine.UNSUPPORTED);
            return false;
        }
        // A generic FTDI grant is not proof of the V1 protocol. Require the matching product.
        if (device != null && expected != usb) {
            selectDiagnostics(Machine.UNSUPPORTED);
            return false;
        }
        if (machine.diagnosticsOnly()) {
            machine = Machine.NONE;
            message = getString(R.string.waiting);
            main.post(() -> foreground(false));
        }
        sensorMode = expected == Machine.NONE || expected == Machine.BIKE
                ? SensorDataLink.select(Build.MODEL, usb, () -> name) : Support.NONE;
        if (sensorMode != Support.ORIGINAL) releaseStock();
        if (internalBike()) {
            machine = sensorMode == Support.ORIGINAL ? Machine.BIKE : Machine.NONE;
            requestedId = -1;
            if (!getSystemService(UserManager.class).isUserUnlocked()) {
                releaseStock();
                trace.stage("locked");
                message = "Unlock the tablet to use Bike SensorData";
                main.post(() -> foreground(false));
                return false;
            }
            MetricsLink workout = null;
            if (fallback) {
                try {
                    if (MetricsLink.available(this)) workout = new MetricsLink(getApplicationContext());
                } catch (SecurityException denied) {
                    // A blocked package lookup also makes workout readings unavailable.
                }
            }
            return openBikeReader(workout);
        }
        if (device == null) {
            trace.stage("no-device");
            retryMs = 1000;
            machine = expected == Machine.FLATIRON ? Machine.FLATIRON : Machine.NONE;
            requestedId = -1;
            message = machine == Machine.FLATIRON ? "Waiting for FlatIron USB" : getString(R.string.waiting);
            return false;
        }
        readOnlyTread = usb == Machine.TREAD && readOnlyPrism(device.getProductId(), name);
        machine = usb;
        if (!manager.hasPermission(device)) {
            trace.stage("permission-required");
            retryMs = 1000;
            message = machine.label + " USB permission required";
            if (requestedId != device.getDeviceId() && getSystemService(UserManager.class).isUserUnlocked()) {
                requestedId = device.getDeviceId();
                Intent result = new Intent("org.afferfree.USB_RESULT").setPackage(getPackageName());
                manager.requestPermission(device, PendingIntent.getBroadcast(this, 0, result,
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            }
            return false;
        }
        requestedId = -1;
        message = "Connecting to " + machine.label + " over USB";
        UsbPort port = UsbPort.open(manager, device, trace);
        switch (machine) {
            case FLATIRON -> flatiron = new FlatironSession(port);
            case BIKE -> serialBike = new V1Session(port);
            case TREAD -> {
                serialTread = new TreadSession(port, device.getProductId());
                trace.stage("identify");
                prism = serialTread.connect();
                trace.event("platform accepted");
            }
            case PLUS -> {
                session = new BikeSession(port);
                trace.stage("identify");
                platform = session.connect();
                trace.event("platform accepted");
                trace.stage("sync-time");
                session.send(Control.SYNC_TIME, null);
            }
            default -> throw new IOException("Unsupported equipment");
        }
        return true;
    }

    /** Called on the I/O thread after rechecking USB, platform and user unlock for each handoff. */
    boolean openBikeReader(MetricsLink fallback) throws IOException {
        if (stopped || platformChanged) return false;
        if (fallback != null) {
            // Keep Affernet running while checking for Peloton's workout readings.
            trace.stage("metrics-bind");
            message = "Waiting for Bike MetricsService";
            metrics = fallback;
            if (stopped) return false;
            metrics.connect();
            return true;
        }
        // Only a live binding with two misses and no usable workout readings can request a stop.
        if (stock != null && stock.stopAfterMetricsFailure()) {
            retryMs = 1000;
            return false; // Give the serial port a second before retrying SensorData.
        }
        trace.openingSensorData();
        if (!SensorDataLink.available(this, sensorMode)) throw new IOException("Bike SensorData unavailable");
        message = "Connecting to Bike SensorData";
        // The I/O executor can finish unbinding just after the service is destroyed.
        sensorData = new SensorDataLink(getApplicationContext());
        if (stopped) return false;
        sensorData.connect();
        return true;
    }

    private void publishBike(V1Status status, long timestamp) {
        if (machine == Machine.NONE) machine = Machine.BIKE;
        bikeData = status;
        connected(timestamp);
        api.original(status, received, bikeSource());
        if (!internalBike()) usbApi.original(status, received);
        original.publish(new V1Parcel(status)::write);
    }

    // Only the general equipment API carries Tread+ readings. Never populate the
    // direct USB or legacy Prism interfaces with them.
    void publishAurora(AuroraReader.Sample sample) {
        if (machine != Machine.AURORA || stopped || platformChanged) return;
        auroraData = sample;
        connected(sample.receivedMs());
        api.aurora(sample);
    }

    void publishTreadMetrics(TreadMetrics sample) {
        if (machine != Machine.AURORA || stopped || platformChanged) return;
        treadMetricsData = sample;
        connected(sample.receivedMs());
        api.treadMetrics(sample);
    }

    TreadMetrics treadMetrics() { return fresh() && !platformChanged ? treadMetricsData : null; }

    AuroraReader.Sample aurora() { return fresh() && !platformChanged ? auroraData : null; }

    private void connected() { connected(SystemClock.elapsedRealtime()); }

    private void connected(long timestamp) {
        retryMs = 1000;
        trace.sample();
        boolean first = received < 0;
        received = timestamp;
        if (first) {
            message = auroraData != null && auroraData.usb() != null ? "Tread+ via USB"
                    : treadMetricsData != null ? "Tread+ via MetricsService · read only"
                    : machine == Machine.AURORA ? (AuroraAdjustments.supported()
                    ? "Tread+ via stock service" : "Tread+ via stock service · read only")
                    : metrics != null ? "Bike connected via MetricsService"
                    : internalBike() ? "Bike connected via SensorData" : machine.label + " connected";
            main.post(() -> foreground(fresh()));
        }
    }

    private boolean fresh() {
        long limit = AfferFree.maxAgeMs(bikeSource());
        return !stopped && received >= 0 && SystemClock.elapsedRealtime() - received <= limit;
    }

    Machine machine() { return machine; }
    private boolean internalBike() { return sensorMode != Support.NONE; }
    String bikeSource() {
        AuroraReader.Sample current = auroraData;
        if (machine == Machine.AURORA && current != null) return current.source();
        if (machine == Machine.AURORA) return treadMetricsData != null ? AfferFree.METRICS_SERVICE : AfferFree.AURORA_STOCK;
        if (metrics != null) return AfferFree.METRICS_SERVICE;
        return internalBike() ? AfferFree.SENSOR_DATA : AfferFree.USB;
    }
    private String usbMessage() {
        if (auroraData != null || treadMetricsData != null) return "Tread+ is available through the equipment service only";
        return internalBike() ? getString(R.string.waiting) : message;
    }
    V1Status bike() { return fresh() ? bikeData : null; }
    @Override public FlatironSession.Status flatiron() { return fresh() ? flatData : null; }
    // A dedicated USB ID permits telemetry even when Android withholds the platform.
    static boolean readOnlyPrism(int product, String platform) {
        return product != Prism.PRODUCT || platform == null || !"prism".equalsIgnoreCase(platform.trim());
    }

    boolean readOnlyTread() { return readOnlyTread; }
    @Override public TreadParcel tread() { return fresh() ? treadData : null; }
    @Override public BikeStatus snapshot() { return fresh() ? last : null; }
    @Override public Titan platform() { return platform; }
    @Override public String message() {
        String usb = machine == Machine.AURORA && auroraUsb != null ? auroraUsb.result() : null;
        if (direct != null && usb != null) return "Tread+ via USB · " + usb;
        if (usb != null && usb.equals(message)) return message;
        return usb != null && !fresh() ? usb + " · " + message : message;
    }

    private int[] calibration() {
        if (stopped || bike() == null) return null;
        V1Session device = serialBike;
        try {
            return device == null ? null : device.calibration();
        } catch (IOException e) {
            return null;
        }
    }

    @Override public boolean supports(int feature) {
        Prism active = prism;
        if (active == null) return false;
        TreadSession direct = serialTread;
        TreadParcel latest = treadData;
        if (feature == Prism.SLEEP_LOCK && (latest == null || latest.value(TreadParcel.STATUS) < 0)) return false;
        return active.supportsLegacy(feature, direct != null && direct.isVariant(),
                Build.VERSION.SDK_INT >= 31 ? Build.ODM_SKU : null);
    }

    @Override public void adjust(Prism.Control command, int tenths) {
        TreadSession direct = serialTread;
        if (machine == Machine.AURORA) {
            throw new IllegalStateException("Tread+ read only on this interface");
        }
        if (readOnlyTread) throw new IllegalStateException("Prism variant is read-only");
        if (stopped || machine != Machine.TREAD || direct == null) {
            throw new IllegalStateException("Tread offline");
        }
        try {
            direct.adjust(command, tenths);
        } catch (IOException e) {
            if (direct == serialTread) received = -1000;
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    @Override public void request(int code) {
        BikeSession active = session;
        if (active == null || snapshot() == null) throw new IllegalStateException("Bike+ offline");
        io.execute(() -> {
            if (stopped || active != session) return;
            trace.stage("diagnostics");
            try {
                switch (code) {
                    case 42 -> binder.diagnosticData(5, active.diagnostics());
                    case 47 -> binder.boardSerial(Diagnostics.boardSerial(active.query(Diagnostics.MAIN_BOARD)));
                    case 49 -> binder.diagnosticData(7, Diagnostics.logPayload(active.query(Diagnostics.LOG)));
                }
            } catch (IOException | IllegalArgumentException e) {
                trace.failure(e, Titan.INTERVAL_MS);
                message = e.getMessage();
                disconnect();
            }
        });
    }

    @Override public void send(Control command, Integer value) {
        BikeSession active = session;
        if (active == null || snapshot() == null) throw new IllegalStateException("Bike+ offline");
        try {
            active.send(command, value);
        } catch (IOException e) {
            if (active == session) received = -1000;
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    private void clearReadings() {
        received = -1000;
        api.offline();
        usbApi.offline();
        if (!stopped) {
            if (last != null || flatData != null) binder.offline();
            if (bikeData != null) original.error(100);
            if (treadData != null) treadmill.error(22);
            main.post(() -> foreground(false));
        }
        last = null;
        flatData = null;
        bikeData = null;
        treadData = null;
        auroraData = null;
        treadMetricsData = null;
    }

    private void releaseStock() {
        if (stock != null) stock.close();
        stock = null;
    }

    private void disconnect() {
        AuroraUsb.Session usb = direct;
        direct = null;
        BikeSession titan = session;
        V1Session bike = serialBike;
        TreadSession tread = serialTread;
        AuroraReader live = aurora;
        aurora = null;
        FlatironSession flat = flatiron;
        SensorDataLink sensor = sensorData;
        MetricsLink workout = metrics;
        session = null;
        serialBike = null;
        serialTread = null;
        flatiron = null;
        sensorData = null;
        metrics = null;
        if (sensorMode == Support.PROBE) machine = Machine.NONE;
        platform = null;
        prism = null;
        clearReadings();
        if (usb != null) usb.close();
        if (live != null) live.close();
        if (sensor != null) sensor.close();
        if (workout != null) workout.close();
        try {
            if (titan != null) titan.close();
            if (bike != null) bike.close();
            if (tread != null) tread.close();
            if (flat != null) flat.close();
        } catch (IOException ignored) {
            // The single active transport may already be detached.
        }
    }

    @Override public void onDestroy() {
        stopped = true;
        if (auroraUsb != null) auroraUsb.foreground(false);
        synchronized (this) {
            if (wake != null) wake.cancel(false);
        }
        AuroraReader live = aurora;
        if (live != null) live.cancel();
        if (platformObservers > 0) getContentResolver().unregisterContentObserver(platformObserver);
        PassiveBikeBinding passive = stock;
        if (passive != null) passive.cancel();
        SensorDataLink sensor = sensorData;
        if (sensor != null) sensor.cancel();
        MetricsLink workout = metrics;
        if (workout != null) workout.cancel();
        main.removeCallbacks(reportUsb);
        io.execute(() -> {
            releaseStock();
            disconnect();
            binder.close();
            original.close();
            treadmill.close();
            api.close();
            usbApi.close();
        });
        io.shutdown();
        super.onDestroy();
    }
}
